package io.floci.aws.services.apigateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.CloudFrontEdgeDomain;
import io.floci.aws.core.common.ImportConditions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ModelTemplateGenerator;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.acm.AcmCertificateReferenceProvider.CertificateReference;
import io.floci.aws.services.apigateway.model.Account;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.ApiKey;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.apigateway.model.BasePathMapping;
import io.floci.aws.services.apigateway.model.ClientCertificate;
import io.floci.aws.services.apigateway.model.CustomDomain;
import io.floci.aws.services.apigateway.model.Deployment;
import io.floci.aws.services.apigateway.model.DeploymentExportSnapshot;
import io.floci.aws.services.apigateway.model.DocumentationPart;
import io.floci.aws.services.apigateway.model.DocumentationVersion;
import io.floci.aws.services.apigateway.model.EndpointConfiguration;
import io.floci.aws.services.apigateway.model.EndpointType;
import io.floci.aws.services.apigateway.model.GatewayResponse;
import io.floci.aws.services.apigateway.model.GatewayResponseType;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.IntegrationResponse;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodResponse;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.Model;
import io.floci.aws.services.apigateway.model.RequestValidator;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.apigateway.model.UsagePlan;
import io.floci.aws.services.apigateway.model.UsagePlanKey;
import io.floci.aws.services.apigateway.model.VpcLink;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker.ClientIdentity;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.aws.services.iam.StoredPolicyPrincipals;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.swagger.parser.OpenAPIParser;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import io.swagger.v3.parser.util.DeserializationUtils;
import io.swagger.v3.parser.util.OpenAPIDeserializer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class ApiGatewayService implements ResourceProvider, Resettable, AccountPurgeable, PassedRoleLookup,
        ImportConditions {

    /** The only partition where API Gateway offers edge-optimized APIs and custom domain names. */
    private static final Set<String> EDGE_OPTIMIZED_PARTITIONS = Set.of("aws");

    /**
     * The regional hosted zone a custom domain reports in a region the General Reference does not
     * list ({@link AwsRegionFacts#apiGatewayRegionalHostedZoneId}). The id is invented and is no
     * AWS zone: a Route 53 alias to it resolves to nothing on AWS.
     */
    private static final String UNSOURCED_REGIONAL_HOSTED_ZONE_ID = "Z2FDTNDATAQYL2"; // partition-literal: placeholder kept where no per-region source exists

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    /** Documented default page size for the paged list calls. */
    private static final int DEFAULT_PAGE_SIZE = 25;
    /**
     * Documented maximum results per page. A larger {@code limit} is accepted, as real API Gateway
     * accepts one, but the page returned is still capped here.
     */
    private static final int MAX_PAGE_SIZE = 500;


    private static final Logger LOG = Logger.getLogger(ApiGatewayService.class);

    private final AccountAwareStorageBackend<RestApi> apiStore;
    private final StorageBackend<String, ApiGatewayResource> resourceStore;
    private final AccountAwareStorageBackend<Deployment> deploymentStore;
    private final StorageBackend<String, Map<String, String>> deploymentModelStore;
    private final ApiGatewayStageDocumentationStore stageStore;
    private final ApiGatewayDocumentationCursor documentationCursor = new ApiGatewayDocumentationCursor();
    private final StorageBackend<String, Authorizer> authorizerStore;
    private final StorageBackend<String, ApiKey> apiKeyStore;
    private final StorageBackend<String, UsagePlan> usagePlanStore;
    private final StorageBackend<String, UsagePlanKey> usagePlanKeyStore;
    private final StorageBackend<String, RequestValidator> requestValidatorStore;
    private final StorageBackend<String, GatewayResponse> gatewayResponseStore;
    private final StorageBackend<String, Model> modelStore;
    private final AccountAwareStorageBackend<DocumentationPart> documentationPartStore;
    private final ApiGatewayClientCertificateService clientCertificates;
    private final StorageBackend<String, VpcLink> vpcLinkStore;
    private final StorageBackend<String, Account> accountStore;
    private final AccountAwareStorageBackend<CustomDomain> domainStore;
    private final AccountAwareStorageBackend<BasePathMapping> basePathMappingStore;
    /**
     * Guards every change to a custom domain or a base path mapping. The stores hand out live
     * objects, so a patch or a tag write is a read-modify-write; two of them on one domain at the
     * same time would drop one another's changes or corrupt the tag map. One lock for both kinds
     * also keeps a mapping from being created under a domain that is being deleted at that moment.
     */
    private final Object domainNameLock = new Object();
    private final Object vpcLinkTagLock = new Object();
    /**
     * Guards a usage plan patch, its delete, the CloudFormation limits replacement, the rollback
     * restore and the {@code readUsagePlan} read. A patch writes back what it read, so two at once
     * would restore one another's stale values, and a delete between its read and its write would
     * be undone.
     */
    private final Object usagePlanLock = new Object();
    /** Calls admitted per UTC day, keyed region::usagePlanId::keyId::yyyy-MM-dd. */
    private final AccountAwareStorageBackend<Long> usageStore;
    /** The usage plan throttles' token buckets, keyed account::region::usagePlanId::keyId; in memory only. */
    private final Map<String, TokenBucket> throttleBuckets = new HashMap<>();
    /** Guards the usage counts and the token buckets: metering a call is a read-modify-write of both. */
    private final Object usageLock = new Object();
    /** The stages' cached integration responses; in memory only, as a cache cluster keeps nothing across restarts. */
    private final StageResponseCache responseCache = new StageResponseCache();
    private final Clock clock;
    private final TlsCertificateManager certificateManager;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    /** The v2 APIs an API mapping can point at; a custom domain is shared by both APIs. */
    private final ApiGatewayV2Service apiGatewayV2Service;
    private StoredPolicyPrincipals policyPrincipals = StoredPolicyPrincipals.NONE;

    // Constants
    private static final String EPC_KEY = "endpointConfiguration";
    private static final String EPC_TYPES_KEY = "types";
    private static final String EPC_VPC_IDS_KEY = "vpcEndpointIds";
    private static final String EPC_TYPES_PATH = "/endpointConfiguration/types/";
    private static final String EPC_EXTENSION = "x-amazon-apigateway-endpoint-configuration";
    private static final String POLICY_EXTENSION = "x-amazon-apigateway-policy";
    private static final String EPC_VPC_IDS_PATH = "/endpointConfiguration/vpcEndpointIds";
    private static final String MIN_COMPRESSION_PATH = "/minimumCompressionSize";
    private static final String DISABLE_EXECUTE_API_PATH = "/disableExecuteApiEndpoint";
    private static final String SECURITY_POLICY_PATH = "/securityPolicy";
    private static final String ENDPOINT_ACCESS_MODE_PATH = "/endpointAccessMode";
    private static final String BINARY_MEDIA_TYPES_PATH = "/binaryMediaTypes/";
    /** What an update of a REST API replaces and neither adds nor removes. */
    private static final Set<String> REST_API_REPLACED_PATHS = Set.of("/name", "/policy", "/apiKeySource",
            MIN_COMPRESSION_PATH, DISABLE_EXECUTE_API_PATH, SECURITY_POLICY_PATH, ENDPOINT_ACCESS_MODE_PATH);
    /** The largest {@code minimumCompressionSize} AWS accepts: 10 MiB. */
    private static final int MAX_MINIMUM_COMPRESSION_SIZE = 10_485_760;
    /** A stage's cache cluster size, in GB, when one is enabled without a size. */
    private static final String DEFAULT_CACHE_CLUSTER_SIZE = "0.5";
    private static final String TLS_1_2 = "TLS_1_2";
    /** The only routing mode of a REST API custom domain Floci emulates: its base path mappings route. */
    private static final String BASE_PATH_MAPPING_ONLY = "BASE_PATH_MAPPING_ONLY";
    /** Every routing mode AWS names for a REST API custom domain. */
    private static final Set<String> DOMAIN_ROUTING_MODES =
            Set.of(BASE_PATH_MAPPING_ONLY, "ROUTING_RULE_THEN_BASE_PATH_MAPPING", "ROUTING_RULE_ONLY");
    private static final Set<String> ENDPOINT_ACCESS_MODES = Set.of("BASIC", "STRICT");
    /** The address types AWS names for a REST API custom domain: IPv4 only, or IPv4 and IPv6. */
    private static final Set<String> DOMAIN_IP_ADDRESS_TYPES = Set.of("ipv4", "dualstack");
    private static final String DOMAIN_IP_ADDRESS_TYPE_PATH = "/endpointConfiguration/ipAddressType";
    /** The domain patch paths that take a value, beside the certificate, security policy and type ones. */
    private static final Set<String> DOMAIN_VALUED_PATHS = Set.of("/routingMode", "/endpointAccessMode",
            DOMAIN_IP_ADDRESS_TYPE_PATH, "/ownershipVerificationCertificateArn", "/mutualTlsAuthentication/truststoreUri",
            "/mutualTlsAuthentication/truststoreVersion");
    /** The domain patch paths a {@code remove} operation takes. */
    private static final Set<String> DOMAIN_REMOVABLE_PATHS = Set.of("/ownershipVerificationCertificateArn",
            "/mutualTlsAuthentication", "/mutualTlsAuthentication/truststoreUri",
            "/mutualTlsAuthentication/truststoreVersion");
    /** The API type a mapping to a REST API is stored with, beside a v2 API's protocol type. */
    private static final String REST_API_TYPE = "REST";
    /** What AWS answers for a v2 API mapping call on an edge-optimized domain. */
    private static final String V2_EDGE_DOMAIN_MESSAGE = "Only REGIONAL domain names can be managed through the "
            + "API Gateway V2 API. For EDGE domain names, please use the API Gateway V1 API. Also note that only REST "
            + "APIs can be attached to EDGE domain names.";
    /** What AWS answers for a v1 base path mapping call whose target is an HTTP or WebSocket API. */
    private static final String V1_MAPPING_OF_V2_API_MESSAGE = "Mixing of REST APIs and HTTP APIs on the same "
            + "domain name can only be accomplished through API Gateway's V2 DomainName interface. Currently, "
            + "WebSocket APIs can only be attached to a domain name with other WebSocket APIs. This must also occur "
            + "through API Gateway's V2 DomainName interface.";
    /** What AWS answers for a mapping, v1 or v2, to a stage its API does not have. */
    private static final String INVALID_STAGE_IDENTIFIER = "Invalid stage identifier specified";
    /** The patch paths UpdateBasePathMapping takes, as AWS lists them when it refuses another. */
    private static final String BASE_PATH_MAPPING_PATCH_PATHS = "[/basePath, /restapiId, /stage]";
    /** What AWS answers for a v2 domain created or updated with the EDGE endpoint type. */
    private static final String V2_EDGE_ENDPOINT_TYPE_MESSAGE =
            "EDGE endpoint type is not supported for APIGatewayV2 domainName";
    /** The characters AWS allows in an API mapping key, its level separator included, and the most it takes. */
    private static final Pattern API_MAPPING_KEY = Pattern.compile("[A-Za-z0-9$\\-_.+!*'(),/]+");
    static final Pattern VPC_LINK_STAGE_VARIABLE =
            Pattern.compile("\\$\\{stageVariables\\.([A-Za-z0-9_]+)\\}");
    private static final int MAX_API_MAPPING_KEY_LENGTH = 300;
    private static final String MAPPING_KEY_SLASHES_MESSAGE =
            "API mapping key should not start with a '/' or have consecutive '/'s.";

    ApiGatewayService(StorageFactory storageFactory, EmulatorConfig config,
                      TlsCertificateManager certificateManager) {
        this(storageFactory, config, certificateManager,
                new RegionResolver(config.defaultRegion(), config.defaultAccountId()));
    }

    ApiGatewayService(StorageFactory storageFactory, EmulatorConfig config,
                      TlsCertificateManager certificateManager, RegionResolver regionResolver) {
        this(storageFactory, config, certificateManager, regionResolver,
                new ApiGatewayV2Service(storageFactory, config, regionResolver),
                new ApiGatewayClientCertificateService(storageFactory, null, Clock.systemUTC()), Clock.systemUTC());
    }

    public ApiGatewayService(StorageFactory storageFactory, EmulatorConfig config,
                             TlsCertificateManager certificateManager, RegionResolver regionResolver,
                             ApiGatewayV2Service apiGatewayV2Service) {
        this(storageFactory, config, certificateManager, regionResolver, apiGatewayV2Service,
                new ApiGatewayClientCertificateService(storageFactory, null, Clock.systemUTC()), Clock.systemUTC());
    }

    @Inject
    public ApiGatewayService(StorageFactory storageFactory, EmulatorConfig config,
                             TlsCertificateManager certificateManager, RegionResolver regionResolver,
                             ApiGatewayV2Service apiGatewayV2Service,
                             ApiGatewayClientCertificateService clientCertificates, Clock clock) {
        this.certificateManager = certificateManager;
        this.config = config;
        this.regionResolver = regionResolver;
        this.apiGatewayV2Service = apiGatewayV2Service;
        this.clientCertificates = clientCertificates;
        this.clock = clock;
        this.apiStore = storageFactory.create("apigateway", "apigateway-apis.json",
                new TypeReference<>() {
                });
        this.resourceStore = storageFactory.create("apigateway", "apigateway-resources.json",
                new TypeReference<>() {
                });
        this.deploymentStore = storageFactory.create("apigateway", "apigateway-deployments.json",
                new TypeReference<>() {
                });
        this.deploymentModelStore = storageFactory.create("apigateway", "apigateway-deployment-models.json",
                new TypeReference<>() {
                });
        this.stageStore = new ApiGatewayStageDocumentationStore(storageFactory);
        this.authorizerStore = storageFactory.create("apigateway", "apigateway-authorizers.json",
                new TypeReference<>() {
                });
        this.apiKeyStore = storageFactory.create("apigateway", "apigateway-apikeys.json",
                new TypeReference<>() {
                });
        this.usagePlanStore = storageFactory.create("apigateway", "apigateway-usageplans.json",
                new TypeReference<>() {
                });
        this.usagePlanKeyStore = storageFactory.create("apigateway", "apigateway-usageplankeys.json",
                new TypeReference<>() {
                });
        this.requestValidatorStore = storageFactory.create("apigateway", "apigateway-validators.json",
                new TypeReference<>() {
                });
        this.gatewayResponseStore = storageFactory.create("apigateway", "apigateway-gatewayresponses.json",
                new TypeReference<>() {
                });
        this.modelStore = storageFactory.create("apigateway", "apigateway-models.json",
                new TypeReference<>() {
                });
        this.documentationPartStore = storageFactory.create("apigateway", "apigateway-documentation-parts.json",
                new TypeReference<>() {
                });
        this.vpcLinkStore = storageFactory.create("apigateway", "apigateway-vpclinks.json",
                new TypeReference<>() {
                });
        this.accountStore = storageFactory.create("apigateway", "apigateway-account.json",
            new TypeReference<>() {
            });
        this.domainStore = storageFactory.create("apigateway", "apigateway-domains.json",
                new TypeReference<>() {
                });
        this.basePathMappingStore = storageFactory.create("apigateway", "apigateway-mappings.json",
                new TypeReference<>() {
                });
        // Every metered call writes a count, so under persistent mode the store is journaled.
        this.usageStore = storageFactory.create("apigateway", "apigateway-usage.json",
                new TypeReference<Map<String, Long>>() {}, WriteProfile.APPEND_HEAVY);
    }

    @Inject
    void policyPrincipals(StoredPolicyPrincipals policyPrincipals) {
        this.policyPrincipals = policyPrincipals;
    }

    // ──────────────────────────── Account ────────────────────────────

    public Account getAccount(String region) {
        String key = accountKey(region);
        // GET must be read-only: return default account without persisting.
        return accountStore.get(key).orElse(new Account());
    }

    public Account updateAccount(String region, List<Map<String, String>> patchOperations) {
        Account existing = getAccount(region);

        // Work on a defensive copy so updates are atomic: validate/apply all
        // operations first and only persist after success.
        Account copy = new Account();
        copy.setApiKeyVersion(existing.getApiKeyVersion());
        copy.setCloudwatchRoleArn(existing.getCloudwatchRoleArn());
        copy.setFeatures(existing.getFeatures() == null ? null : List.copyOf(existing.getFeatures()));
        // ThrottleSettings are immutable for our purposes here — reuse existing instance.
        copy.setThrottleSettings(existing.getThrottleSettings());

        if (patchOperations != null) {
            for (Map<String, String> op : patchOperations) {
                String opType = op.get("op");
                String path = op.getOrDefault("path", "");
                String value = op.get("value");

                if (!"replace".equals(opType) && !"add".equals(opType) && !"remove".equals(opType)) {
                    throw new AwsException("BadRequestException",
                            "Unsupported patch operation: " + opType, 400);
                }

                if (path.equals("/cloudwatchRoleArn")) {
                    if ("remove".equals(opType)) {
                        copy.setCloudwatchRoleArn(null);
                    } else {
                        copy.setCloudwatchRoleArn(value);
                    }
                } else {
                    if (path.startsWith("/throttleSettings")) {
                        throw new AwsException("BadRequestException",
                                "/throttleSettings value cannot be changed this way", 400);
                    }
                    throw ApiGatewayErrors.invalidPatchPath(path, opType, "[/cloudwatchRoleArn]");
                }
            }
        }

        accountStore.put(accountKey(region), copy);
        return copy;
    }

    // ──────────────────────────── REST API CRUD ────────────────────────────

    public synchronized RestApi createRestApi(String region, Map<String, Object> request) {
        String name = (String) request.get("name");
        String description = (String) request.get("description");

        Map<String, String> tags = requestTags(request);

        String customId = ReservedTags.extractOverrideApiId(tags);
        String apiId = customId != null ? customId : shortId(10);
        if (apiStore.get(apiKey(region, apiId)).isPresent()) {
            throw new AwsException("ConflictException",
                    "REST API with id '" + apiId + "' already exists", 409);
        }

        RestApi api = new RestApi();
        api.setId(apiId);
        api.setName(name);
        api.setDescription(description);
        api.setCreatedDate(System.currentTimeMillis() / 1000L);
        api.setTags(ReservedTags.stripApiGatewayReservedTags(tags));

        if (request.get("binaryMediaTypes") instanceof List<?> binaryTypes) {
            api.setBinaryMediaTypes(binaryTypes.stream()
                    .filter(String.class::isInstance).map(String.class::cast).toList());
        }
        if (request.get("policy") instanceof String policy && !policy.isEmpty()) {
            api.setPolicy(resourcePolicy(policy));
        }
        if (request.get("apiKeySource") != null) {
            api.setApiKeySource(apiKeySource(request.get("apiKeySource")));
        }
        if (request.get("minimumCompressionSize") != null) {
            api.setMinimumCompressionSize(minimumCompressionSize(request.get("minimumCompressionSize")));
        }
        if (request.get("version") instanceof String version) {
            api.setVersion(version);
        }
        if (request.get("disableExecuteApiEndpoint") != null) {
            api.setDisableExecuteApiEndpoint(booleanValue("disableExecuteApiEndpoint",
                    String.valueOf(request.get("disableExecuteApiEndpoint"))));
        }
        if (request.get("securityPolicy") != null) {
            api.setSecurityPolicy(securityPolicy(request.get("securityPolicy")));
        }
        if (request.get("endpointAccessMode") != null) {
            api.setEndpointAccessMode(requireEndpointAccessMode(String.valueOf(request.get("endpointAccessMode"))));
        }

        EndpointConfiguration endpointConfiguration = new EndpointConfiguration();
        if (request.get(EPC_KEY) instanceof Map<?, ?> epMap) {
            epMap.forEach((k, v) -> {
                if (k instanceof String ks && v instanceof List<?> list) {
                    if (EPC_TYPES_KEY.equals(ks)) {
                        List<String> names = list.stream()
                                .filter(String.class::isInstance)
                                .map(String.class::cast)
                                .toList();
                        if (!names.stream().allMatch(typeName -> ENDPOINT_TYPE_ENUM.contains(typeName.toUpperCase()))) {
                            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notAllInEnum(
                                    names, "createRestApiInput.endpointConfiguration.types", ENDPOINT_TYPE_ENUM));
                        }
                        List<EndpointType> types = names.stream().map(ApiGatewayService::endpointType).toList();
                        endpointConfiguration.setTypes(types);
                    } else if (EPC_VPC_IDS_KEY.equals(ks)) {
                        List<String> vpcIds = list.stream()
                                .filter(String.class::isInstance)
                                .map(String.class::cast)
                                .toList();
                        endpointConfiguration.setVpcEndpointIds(vpcIds);
                    }
                }
            });
        }

        // Set default type if omitted
        if (endpointConfiguration.getTypes().isEmpty()) {
            endpointConfiguration.setTypes(List.of(EndpointType.REGIONAL));
        }

        // Enforce exactly one type
        if (endpointConfiguration.getTypes().size() != 1) {
            throw new AwsException("BadRequestException",
                    "Endpoint configuration types must contain exactly one value.", 400);
        }
        requireEndpointTypeAvailable(endpointConfiguration.getTypes().getFirst().name(), region);

        api.setEndpointConfiguration(endpointConfigurationOf(endpointConfiguration.getTypes().getFirst(),
                endpointConfiguration.getVpcEndpointIds()));

        // Create root resource "/"
        ApiGatewayResource root = new ApiGatewayResource();
        root.setId(shortId(8));
        root.setPath("/");
        api.setRootResourceId(root.getId());

        apiStore.put(apiKey(region, api.getId()), api);
        keepPolicyPrincipals(region, api);
        resourceStore.put(resourceKey(region, api.getId(), root.getId()), root);

        LOG.infov("Created REST API: {0} ({1}) in {2}", name, api.getId(), region);
        return api;
    }

    /** A boolean member as {@code true} or {@code false} in any case; the JSON value or a patch operation's text. */
    private static boolean booleanValue(String member, String value) {
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
            return Boolean.parseBoolean(value);
        }
        throw new AwsException("BadRequestException", "Invalid value for " + member + ": expected true or false.", 400);
    }

    /**
     * Refuses a list inside a list. No element of a policy takes one and an evaluation passes over it, so a
     * statement that denies the callers in it would deny nobody.
     */
    private static String resourcePolicy(String policy) {
        JsonNode document;
        try {
            document = JSON.readTree(policy);
        } catch (JacksonException e) {
            LOG.debugv(e, "REST API policy is no JSON document");
            return policy;
        }
        if (holdsNestedList(document)) {
            throw new AwsException("BadRequestException", "Invalid policy document. Please check the policy syntax "
                    + "and ensure that Principals are valid.", 400);
        }
        return policy;
    }

    private static boolean holdsNestedList(JsonNode node) {
        return node.valueStream().anyMatch(value -> node.isArray() && value.isArray() || holdsNestedList(value));
    }

    /** A {@code securityPolicy} naming a policy: a non-blank string, kept as sent. */
    private static String securityPolicy(Object value) {
        if (value instanceof String policy && !policy.isBlank()) {
            return policy;
        }
        throw new AwsException("BadRequestException", "Invalid value for security policy: " + value, 400);
    }

    /** A valid {@code apiKeySource}: {@code HEADER} or {@code AUTHORIZER}, as AWS spells them. */
    private static String apiKeySource(Object value) {
        if (RestApi.API_KEY_SOURCE_HEADER.equals(value) || RestApi.API_KEY_SOURCE_AUTHORIZER.equals(value)) {
            return (String) value;
        }
        throw new AwsException("BadRequestException", "API key source must be HEADER or AUTHORIZER.", 400);
    }

    /** The EndpointType enum, in the order API Gateway lists it. */
    private static final List<String> ENDPOINT_TYPE_ENUM = List.of("PRIVATE", "EDGE", "REGIONAL");

    /**
     * A valid {@code minimumCompressionSize}: a whole number of bytes from 0 to 10485760. The value
     * is a JSON number on create and a string in a patch operation, so both are read.
     */
    private static Integer minimumCompressionSize(Object value) {
        Long size = null;
        if (value instanceof Integer || value instanceof Long || value instanceof Short) {
            size = ((Number) value).longValue();
        } else if (value instanceof String text) {
            try {
                size = Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                // Not a whole number of bytes: refused below.
            }
        }
        if (size == null || size < 0 || size > MAX_MINIMUM_COMPRESSION_SIZE) {
            throw new AwsException("BadRequestException",
                    "Invalid minimum compression size, must be between 0 and 10485760", 400);
        }
        return size.intValue();
    }

    /** The endpoint type {@code value} names, in any case. */
    private static EndpointType endpointType(String value) {
        try {
            return EndpointType.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new AwsException("BadRequestException",
                    "Endpoint configuration type must be REGIONAL, EDGE, or PRIVATE.", 400);
        }
    }

    /** An endpoint configuration of {@code type}: only PRIVATE APIs can associate VPC endpoints. */
    private static EndpointConfiguration endpointConfigurationOf(EndpointType type, List<String> vpcEndpointIds) {
        EndpointConfiguration endpointConfiguration = new EndpointConfiguration();
        endpointConfiguration.setTypes(new ArrayList<>(List.of(type)));
        if (EndpointType.PRIVATE.equals(type)) {
            endpointConfiguration.setVpcEndpointIds(new ArrayList<>(vpcEndpointIds));
        }
        return endpointConfiguration;
    }

    public RestApi getRestApi(String region, String apiId) {
        return apiStore.get(apiKey(region, apiId))
                .orElseThrow(() -> ApiGatewayErrors.restApiNotFound(regionResolver.getAccountId(), apiId));
    }

    /** Keeps whom the policy just stored with the API names by their unique IDs. */
    private void keepPolicyPrincipals(String region, RestApi api) {
        policyPrincipals.keep(null, policyKey(region, api.getId()), api.getPolicy());
    }

    /** The resource policy of an API of the request's account as it is shown and evaluated, null for none. */
    public String policyOf(String region, RestApi api) {
        return policyPrincipals.shown(null, policyKey(region, api.getId()), api.getPolicy());
    }

    private static String policyKey(String region, String apiId) {
        return "apigateway:" + region + ":" + apiId;
    }

    /**
     * The resource policy of the REST API {@code accountId} owns in {@code region}, as it is shown; empty for an API
     * with none, or no such API. Read in the owner's account whoever the request's caller is, since the policy is
     * what decides on a caller of another account.
     */
    public Optional<String> findRestApiPolicy(String accountId, String region, String apiId) {
        return apiStore.getForAccount(accountId, apiKey(region, apiId))
                .map(api -> policyPrincipals.shown(accountId, policyKey(region, apiId), api.getPolicy()))
                .filter(policy -> !policy.isBlank());
    }

    public boolean hasRestApi(String apiId) {
        return apiStore.keys().stream().anyMatch(key -> key.endsWith("::" + apiId));
    }

    public boolean hasRestApi(String region, String apiId) {
        return apiStore.get(apiKey(region, apiId)).isPresent();
    }

    public record ApiOwner(String accountId, String region) {}

    /** Resolve resource ownership for data-plane URLs without changing management isolation. */
    public Optional<ApiOwner> findRestApiOwner(String apiId) {
        return findRestApiOwner(apiId, null, null);
    }

    public Optional<ApiOwner> findRestApiOwner(String apiId, String callerAccount, String callerRegion) {
        List<AccountAwareStorageBackend.AccountEntry<RestApi>> matches =
                apiStore.scanAllAccountEntries(key -> key.endsWith("::" + apiId));
        if (matches.size() > 1 && callerAccount != null
                && matches.stream().anyMatch(entry -> callerAccount.equals(entry.accountId())
                        && (callerRegion + "::" + apiId).equals(entry.key()))) {
            return Optional.of(new ApiOwner(callerAccount, callerRegion));
        }
        if (matches.size() > 1) {
            throw new AwsException("ConflictException",
                    "REST API id '" + apiId + "' is ambiguous across accounts", 409);
        }
        return matches.stream().findFirst().map(entry -> {
            int delimiter = entry.key().indexOf("::");
            if (delimiter <= 0) {
                throw new IllegalStateException("Invalid REST API storage key: " + entry.key());
            }
            return new ApiOwner(entry.accountId(), entry.key().substring(0, delimiter));
        });
    }


    public String resolveRestApiRegion(String preferredRegion, String apiId) {
        if (apiStore.get(apiKey(preferredRegion, apiId)).isPresent()) {
            return preferredRegion;
        }

        return apiStore.keys().stream()
                .filter(k -> k.endsWith("::" + apiId))
                .map(k -> k.substring(0, k.indexOf("::")))
                .findFirst()
                .orElse(preferredRegion);
    }

    public List<RestApi> getRestApis(String region) {
        String prefix = region + "::";
        return apiStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<RestApi> getRestApiPage(String region, Integer limit, String position) {
        return pageById(getRestApis(region), RestApi::getId, limit, position);
    }

    public synchronized void deleteRestApi(String region, String apiId) {
        getRestApi(region, apiId);
        synchronized (domainNameLock) {
            requireUnmapped(region, apiId, null);
            apiStore.delete(apiKey(region, apiId));
            policyPrincipals.keep(null, policyKey(region, apiId), null);
        }
        // Simple cascade: delete resources for this API
        String prefix = region + "::" + apiId + "::";
        resourceStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(resourceStore::delete);
        deploymentStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(deploymentStore::delete);
        deploymentModelStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(deploymentModelStore::delete);
        stageStore.deleteApi(region, apiId);
        responseCache.dropApi(regionResolver.getAccountId(), region, apiId);
        modelStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(modelStore::delete);
        Set<String> documentationPartKeys = new HashSet<>(documentationPartStore.keys());
        documentationPartKeys.removeIf(key -> !key.startsWith(prefix));
        documentationPartStore.deleteAllAtomically(documentationPartKeys);
        requestValidatorStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(requestValidatorStore::delete);
        authorizerStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(authorizerStore::delete);
        gatewayResponseStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(gatewayResponseStore::delete);
        LOG.infov("Deleted REST API: {0} in {1}", apiId, region);
    }

    // ──────────────────────────── Resource CRUD ────────────────────────────

    public List<ApiGatewayResource> getResources(String region, String apiId) {
        getRestApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return resourceStore.scan(k -> k.startsWith(prefix));
    }

    /** A method and the resource it is on, for the refusal to delete what it refers to. */
    private record MethodUse(String path, String resourceId, MethodConfig method) {}

    private Optional<MethodUse> firstUse(String region, String apiId, Predicate<MethodConfig> uses) {
        return getResources(region, apiId).stream()
                .sorted(Comparator.comparing(ApiGatewayResource::getPath))
                .flatMap(resource -> resource.getResourceMethods().values().stream().filter(uses)
                        .map(method -> new MethodUse(resource.getPath(), resource.getId(), method)))
                .findFirst();
    }

    public PaginatedResult<ApiGatewayResource> getResourcePage(String region, String apiId, Integer limit,
                                                               String position) {
        return pageById(getResources(region, apiId), ApiGatewayResource::getId, limit, position);
    }

    /** The root resource id, with a resource-store fallback for data persisted before it was stored on the API. */
    public Optional<String> findRootResourceId(String region, String apiId) {
        Optional<RestApi> api = apiStore.get(apiKey(region, apiId));
        if (api.isEmpty()) {
            return Optional.empty();
        }
        if (api.get().getRootResourceId() != null) {
            return Optional.of(api.get().getRootResourceId());
        }

        String prefix = region + "::" + apiId + "::";
        return resourceStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(r -> "/".equals(r.getPath()))
                .map(ApiGatewayResource::getId)
                .findFirst();
    }

    public ApiGatewayResource getResource(String region, String apiId, String resourceId) {
        return resourceStore.get(resourceKey(region, apiId, resourceId))
                .orElseThrow(() -> ApiGatewayErrors.notFound("Resource"));
    }

    public synchronized ApiGatewayResource createResource(String region, String apiId, String parentId, Map<String, Object> request) {
        getRestApi(region, apiId);
        ApiGatewayResource parent = getResource(region, apiId, parentId);
        String pathPart = (String) request.get("pathPart");
        assertNoSiblingPathCollision(region, apiId, parentId, pathPart, null);

        ApiGatewayResource resource = new ApiGatewayResource();
        resource.setId(shortId(8));
        resource.setParentId(parentId);
        resource.setPathPart(pathPart);
        String childPath = parent.getPath().equals("/") ? "/" + pathPart : parent.getPath() + "/" + pathPart;
        resource.setPath(childPath);

        resourceStore.put(resourceKey(region, apiId, resource.getId()), resource);
        LOG.infov("Created resource {0} path={1} in API {2}", resource.getId(), childPath, apiId);
        return resource;
    }

    public synchronized void deleteResource(String region, String apiId, String resourceId) {
        ApiGatewayResource resource = getResource(region, apiId, resourceId);
        // The root resource is created with the API and cannot be removed on its own; it
        // goes away only when the API does. Allowing it to be deleted would leave the API
        // with no resource at "/", and so with no rootResourceId to report or to parent a
        // new resource on, a state that has no way back short of recreating the API.
        if ("/".equals(resource.getPath())) {
            throw new AwsException("BadRequestException",
                    "Root resource cannot be deleted", 400);
        }
        Map<String, List<String>> childrenByParent = new HashMap<>();
        for (ApiGatewayResource candidate : getResources(region, apiId)) {
            if (candidate.getParentId() != null) {
                childrenByParent.computeIfAbsent(candidate.getParentId(), parent -> new ArrayList<>())
                        .add(candidate.getId());
            }
        }
        Set<String> doomed = new HashSet<>();
        doomed.add(resourceId);
        List<String> pending = new ArrayList<>(List.of(resourceId));
        for (int i = 0; i < pending.size(); i++) {
            for (String child : childrenByParent.getOrDefault(pending.get(i), List.of())) {
                if (doomed.add(child)) {
                    pending.add(child);
                }
            }
        }
        pending.forEach(id -> resourceStore.delete(resourceKey(region, apiId, id)));
    }

    // ──────────────────────────── Method CRUD ────────────────────────────

    /**
     * The character set API Gateway allows in a method request parameter name, and in the name an
     * integration maps a value into. Measured against real AWS (us-west-2): {@code PutMethod} and an
     * OpenAPI import both reject anything outside it with {@link #PARAMETER_NAME_ERROR}, quoting this
     * exact expression, as PutIntegration and UpdateIntegration do (us-east-1). {@code $ : . _ -} are allowed,
     * so {@code filter.a} imports; brackets are not, so a JSON:API style {@code filter[a]} does not.
     *
     * <p>This limitation is undocumented, and the runtime behaves differently: a request carrying
     * {@code ?filter[a]=1} reaches a Lambda proxy integration with the brackets intact. Only the
     * declared parameter name is restricted.
     */
    private static final Pattern REQUEST_PARAMETER_NAME = Pattern.compile("^[a-zA-Z0-9:._$-]+$");

    private static final String INVALID_CACHE_KEY_PARAMETER = "Invalid cache key parameter specified";
    private static final String REQUEST_PARAMETERS_PATH = "/requestParameters/";
    private static final String CACHE_KEY_PARAMETERS_PATH = "/cacheKeyParameters/";

    private static final String PARAMETER_NAME_RULE =
            "Parameter name should match the following regular expression: ^[a-zA-Z0-9:._$-]+$";

    private static final String PARAMETER_NAME_ERROR = invalidMappingExpression(PARAMETER_NAME_RULE);

    static final List<String> REQUEST_PARAMETER_PREFIXES = List.of(
            "method.request.querystring.", "method.request.header.", "method.request.path.");

    /** Where an integration may map a value: a named integration request header, query string or path parameter. */
    private static final List<String> INTEGRATION_REQUEST_TARGET_PREFIXES = List.of(
            "integration.request.header.", "integration.request.querystring.", "integration.request.path.");

    /**
     * Rethrows a parameter-name rejection using the envelope an import reports it under. Direct
     * {@code PutMethod} surfaces the bare message; {@code ImportRestApi}/{@code PutRestApi} name the
     * method and path first, both measured against real AWS.
     */
    private static AwsException importParameterNameFailure(String httpMethod, String path, AwsException cause) {
        return new AwsException("BadRequestException",
                "Errors found during import:\tUnable to put method '" + httpMethod
                        + "' on resource at path '" + path + "': " + cause.getMessage(),
                400);
    }

    /** The multi-value sources an integration may map, each with the prefix of the parameter it reads. */
    private static final Map<String, String> MULTI_VALUE_SOURCES = Map.of(
            "method.request.multivaluequerystring.", "method.request.querystring.",
            "method.request.multivalueheader.", "method.request.header.");

    /**
     * Returns why an integration of {@code method} may not map {@code requestParameters} or key its
     * cache on {@code cacheKeyParameters}, or null when it may, as AWS's PutIntegration,
     * UpdateIntegration and import answer, measured. UpdateIntegration checks the mappings and keys its
     * patch leaves. Each mapping's target must be a named integration request header, query string or
     * path parameter, named within {@link #REQUEST_PARAMETER_NAME}. A method request source must name a parameter
     * the method declares, with its case, in its single- or multi-value form, so the greedy template
     * spelling {@code method.request.path.proxy+} of the declared {@code method.request.path.proxy} is
     * refused too. The body and a JSONPath into it (AWS stores whatever follows
     * {@code method.request.body}), context and stage variables, and a quoted static value need no
     * declaration. A cache key must be a declared parameter, named as the method names it, or an
     * integration request parameter the integration maps. The mappings are checked before the keys.
     *
     * <p>AWS answers one mapping's errors. When several mappings are wrong, which one it answers does
     * not follow the order of the request (measured), so Floci answers the first in the request.
     */
    private static String integrationMappingError(MethodConfig method, Map<?, ?> requestParameters,
                                                  List<?> cacheKeyParameters) {
        Set<String> declared = method.getRequestParameters().keySet();
        if (requestParameters != null) {
            for (Map.Entry<?, ?> mapping : requestParameters.entrySet()) {
                String error = mappingError(String.valueOf(mapping.getKey()), String.valueOf(mapping.getValue()),
                        declared);
                if (error != null) {
                    return invalidMappingExpression(error);
                }
            }
        }
        if (cacheKeyParameters != null) {
            for (Object key : cacheKeyParameters) {
                if (!declared.contains(String.valueOf(key))
                        && (requestParameters == null || !requestParameters.containsKey(key))) {
                    return INVALID_CACHE_KEY_PARAMETER;
                }
            }
        }
        return null;
    }

    /**
     * Why AWS refuses to map {@code source} into {@code target}, or null, as measured: a target outside
     * the integration request, or a source that is no mapping expression, is the only error; a target
     * name outside {@link #REQUEST_PARAMETER_NAME} is answered together with an undeclared source.
     */
    private static String mappingError(String target, String source, Set<String> declared) {
        String name = mappedName(target);
        if (name == null) {
            return "Invalid mapping expression specified: " + target;
        }
        String nameError = REQUEST_PARAMETER_NAME.matcher(name).matches() ? null : PARAMETER_NAME_RULE;
        if (isStaticValue(source) || source.startsWith("method.request.body")
                || namesAfter(source, "context.") || namesAfter(source, "stageVariables.")) {
            return nameError;
        }
        String parameter = singleValueForm(source);
        for (String prefix : REQUEST_PARAMETER_PREFIXES) {
            if (namesAfter(parameter, prefix)) {
                if (declared.contains(parameter)) {
                    return nameError;
                }
                String undeclared = "Invalid mapping expression parameter specified: " + source;
                return nameError == null ? undeclared : nameError + ", " + undeclared;
            }
        }
        return "Invalid mapping expression specified: " + source;
    }

    /** The name an integration request {@code target} maps into, or null when it maps into nothing. */
    private static String mappedName(String target) {
        for (String prefix : INTEGRATION_REQUEST_TARGET_PREFIXES) {
            if (namesAfter(target, prefix)) {
                return target.substring(prefix.length());
            }
        }
        return null;
    }

    /** The declared parameter a multi-value source reads, or the source itself. */
    private static String singleValueForm(String source) {
        for (Map.Entry<String, String> multiValue : MULTI_VALUE_SOURCES.entrySet()) {
            if (source.startsWith(multiValue.getKey())) {
                return multiValue.getValue() + source.substring(multiValue.getKey().length());
            }
        }
        return source;
    }

    /** Whether {@code source} is a quoted static value, such as {@code 'application/json'}. */
    private static boolean isStaticValue(String source) {
        return source.length() >= 2 && source.startsWith("'") && source.endsWith("'");
    }

    /** Whether {@code source} starts with {@code prefix} and names something after it. */
    private static boolean namesAfter(String source, String prefix) {
        return source.startsWith(prefix) && source.length() > prefix.length();
    }

    /**
     * Validates the names in a method's {@code requestParameters} map, which are of the form
     * {@code method.request.<location>.<name>}. A name may itself contain dots ({@code filter.a}),
     * so everything after the location prefix is the name. AWS (us-east-1) refuses any other key, a
     * {@code multivaluequerystring} or {@code multivalueheader} declaration and an empty name among
     * them, as an invalid mapping expression naming the key.
     *
     * @throws AwsException if a key is not a declarable parameter, or its name falls outside
     *                      {@link #REQUEST_PARAMETER_NAME}
     */
    private static void validateRequestParameterNames(Map<String, ?> requestParameters) {
        if (requestParameters == null) return;
        for (String key : requestParameters.keySet()) {
            if (key == null) continue;
            String prefix = REQUEST_PARAMETER_PREFIXES.stream().filter(key::startsWith).findFirst().orElse(null);
            if (prefix == null || key.length() == prefix.length()) {
                throw new AwsException("BadRequestException",
                        invalidMappingExpression("Invalid mapping expression specified: " + key), 400);
            }
            if (!REQUEST_PARAMETER_NAME.matcher(key.substring(prefix.length())).matches()) {
                throw new AwsException("BadRequestException", PARAMETER_NAME_ERROR, 400);
            }
        }
    }

    /** API Gateway's message for a mapping or parameter expression it refuses, wrapping its errors. */
    private static String invalidMappingExpression(String error) {
        return "Invalid mapping expression specified: Validation Result: warnings : [], errors : [" + error + "]";
    }

    /** AWS PutMethod: a verb already on the resource is a ConflictException, not an overwrite. */
    public MethodConfig putMethod(String region, String apiId, String resourceId, String httpMethod, Map<String, Object> request) {
        return putMethod(region, apiId, resourceId, httpMethod, request, false, false);
    }

    /** Internal callers (OpenAPI import, CloudFormation update) re-define methods and rely on {@code replace}. */
    public MethodConfig putMethodReplacing(String region, String apiId, String resourceId, String httpMethod, Map<String, Object> request) {
        return putMethod(region, apiId, resourceId, httpMethod, request, true, false);
    }

    /** Puts the method a stack goes back to, also one that an earlier version took and that is refused now. */
    public MethodConfig putFormerMethod(String region, String apiId, String resourceId, String httpMethod,
                                        Map<String, Object> request) {
        return putMethod(region, apiId, resourceId, httpMethod, request, true, true);
    }

    /**
     * The authorization types a REST method can have here; a method without one is NONE. The values are exact.
     * AWS lists JWT as well, but Floci has no JWT authorizer for a REST API, so a method that asks for one is refused.
     */
    private static final Set<String> METHOD_AUTHORIZATION_TYPES =
            Set.of("NONE", "AWS_IAM", "CUSTOM", "COGNITO_USER_POOLS");

    public static boolean methodAuthorizationTypeAllowed(String authorizationType) {
        return authorizationType == null || METHOD_AUTHORIZATION_TYPES.contains(authorizationType);
    }

    private static void requireMethodAuthorizationType(String authorizationType) {
        if (!methodAuthorizationTypeAllowed(authorizationType)) {
            throw new AwsException("BadRequestException", "Invalid authorization type: " + authorizationType
                    + ". Valid values are NONE, AWS_IAM, CUSTOM or COGNITO_USER_POOLS", 400);
        }
    }

    private synchronized MethodConfig putMethod(String region, String apiId, String resourceId, String httpMethod,
                                                Map<String, Object> request, boolean replace, boolean former) {
        ApiGatewayResource resource = getResource(region, apiId, resourceId);
        if (!replace && resource.getResourceMethods().containsKey(httpMethod.toUpperCase())) {
            throw new AwsException("ConflictException", "Method already exists for this resource", 409);
        }
        Object operationName = request.get("operationName");
        if (operationName != null && !(operationName instanceof String)) {
            throw new AwsException("BadRequestException", "Invalid operationName: must be a string", 400);
        }
        MethodConfig method = new MethodConfig();
        method.setOperationName((String) operationName);
        method.setHttpMethod(httpMethod.toUpperCase());
        method.setAuthorizationType((String) request.getOrDefault("authorizationType", "NONE"));
        requireMethodAuthorizationType(method.getAuthorizationType());
        method.setAuthorizerId((String) request.get("authorizerId"));
        Object authorizationScopes = request.get("authorizationScopes");
        if (authorizationScopes instanceof List<?> scopes) {
            method.setAuthorizationScopes(scopes.stream().map(String::valueOf).toList());
        }
        method.setRequestValidatorId((String) request.get("requestValidatorId"));
        if (!former) {
            requireMethodValidator(region, apiId, method.getRequestValidatorId(),
                    resource.getResourceMethods().get(method.getHttpMethod()));
        }
        method.setApiKeyRequired(Boolean.TRUE.equals(request.get("apiKeyRequired")));

        @SuppressWarnings("unchecked")
        Map<String, Boolean> reqParams = (Map<String, Boolean>) request.get("requestParameters");
        validateRequestParameterNames(reqParams);
        if (reqParams != null) method.setRequestParameters(reqParams);

        @SuppressWarnings("unchecked")
        Map<String, String> reqModels = (Map<String, String>) request.get("requestModels");
        if (reqModels != null) method.setRequestModels(reqModels);

        resource.getResourceMethods().put(httpMethod.toUpperCase(), method);
        resourceStore.put(resourceKey(region, apiId, resourceId), resource);
        return method;
    }

    /**
     * Refuses a request validator the API doesn't have: no request of the method would be validated. A stack names
     * the validator in each update of its method, so one that {@code held} has already is left.
     */
    private void requireMethodValidator(String region, String apiId, String validatorId, MethodConfig held) {
        if (validatorId != null && (held == null || !validatorId.equals(held.getRequestValidatorId()))
                && requestValidatorStore.get(requestValidatorKey(region, apiId, validatorId)).isEmpty()) {
            throw new AwsException("BadRequestException", "Invalid Request Validator identifier specified", 400);
        }
    }

    public MethodConfig getMethod(String region, String apiId, String resourceId, String httpMethod) {
        ApiGatewayResource resource = getResource(region, apiId, resourceId);
        MethodConfig method = resource.getResourceMethods().get(httpMethod.toUpperCase());
        if (method == null) {
            throw ApiGatewayErrors.notFound("Method");
        }
        return method;
    }

    /** Restores the complete method held before an internal CloudFormation update. */
    public synchronized void restoreMethod(String region, String apiId, String resourceId, String httpMethod,
                                           MethodConfig method) {
        ApiGatewayResource resource = getResource(region, apiId, resourceId);
        resource.getResourceMethods().put(httpMethod.toUpperCase(), method);
        resourceStore.put(resourceKey(region, apiId, resourceId), resource);
    }

    public synchronized void deleteMethod(String region, String apiId, String resourceId, String httpMethod) {
        ApiGatewayResource resource = getResource(region, apiId, resourceId);
        resource.getResourceMethods().remove(httpMethod.toUpperCase());
        resourceStore.put(resourceKey(region, apiId, resourceId), resource);
    }

    public synchronized MethodResponse putMethodResponse(String region, String apiId, String resourceId,
                                            String httpMethod, String statusCode,
                                            Map<String, Object> request) {
        MethodConfig method = getMethod(region, apiId, resourceId, httpMethod);
        @SuppressWarnings("unchecked")
        Map<String, Boolean> responseParameters = (Map<String, Boolean>) request.get("responseParameters");
        MethodResponse mr = new MethodResponse(statusCode,
                responseParameters != null ? responseParameters : new HashMap<>());
        method.getMethodResponses().put(statusCode, mr);
        resourceStore.put(resourceKey(region, apiId, resourceId), getResource(region, apiId, resourceId));
        return mr;
    }

    public MethodResponse getMethodResponse(String region, String apiId, String resourceId,
                                            String httpMethod, String statusCode) {
        MethodConfig method = getMethod(region, apiId, resourceId, httpMethod);
        MethodResponse mr = method.getMethodResponses().get(statusCode);
        if (mr == null) {
            throw ApiGatewayErrors.invalidResponseStatusCode();
        }
        return mr;
    }

    public synchronized MethodResponse updateMethodResponse(String region, String apiId, String resourceId,
                                               String httpMethod, String statusCode,
                                               List<Map<String, String>> patchOperations) {
        MethodResponse response = getMethodResponse(region, apiId, resourceId, httpMethod, statusCode);
        Map<String, Boolean> parameters = new HashMap<>(
                response.responseParameters() != null ? response.responseParameters() : Map.of());
        if (patchOperations != null) {
            for (Map<String, String> patch : patchOperations) {
                String path = patch.get("path");
                if (path == null || !path.startsWith("/responseParameters/method.response.header.")
                        || path.length() == "/responseParameters/method.response.header.".length()) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
                String name = unescapeJsonPointer(path.substring("/responseParameters/".length()));
                String op = patch.get("op");
                if ("remove".equals(op)) {
                    parameters.remove(name);
                } else if ("add".equals(op) || "replace".equals(op)) {
                    String value = patch.get("value");
                    if (!"true".equals(value) && !"false".equals(value)) {
                        throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                    }
                    parameters.put(name, Boolean.parseBoolean(value));
                } else {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
            }
        }
        MethodResponse updated = new MethodResponse(statusCode, parameters);
        getMethod(region, apiId, resourceId, httpMethod).getMethodResponses().put(statusCode, updated);
        resourceStore.put(resourceKey(region, apiId, resourceId), getResource(region, apiId, resourceId));
        return updated;
    }

    public synchronized void deleteMethodResponse(String region, String apiId, String resourceId,
                                     String httpMethod, String statusCode) {
        MethodConfig method = getMethod(region, apiId, resourceId, httpMethod);
        if (method.getMethodResponses().remove(statusCode) == null) {
            throw ApiGatewayErrors.invalidResponseStatusCode();
        }
        resourceStore.put(resourceKey(region, apiId, resourceId), getResource(region, apiId, resourceId));
    }

    // ──────────────────────────── Integrations ────────────────────────────

    public synchronized Integration putIntegration(String region, String apiId, String resourceId, String httpMethod, Map<String, Object> request) {
        ApiGatewayResource resource = getResource(region, apiId, resourceId);
        MethodConfig method = getMethod(region, apiId, resourceId, httpMethod);
        String mappingError = integrationMappingError(method,
                request.get("requestParameters") instanceof Map<?, ?> parameters ? parameters : null,
                request.get("cacheKeyParameters") instanceof List<?> keys ? keys : null);
        if (mappingError != null) {
            throw new AwsException("BadRequestException", mappingError, 400);
        }
        if ("*".equals(request.get("credentials"))) {
            throw new AwsException("BadRequestException", "Invalid ARN specified in the request", 400);
        }

        Integration integration = new Integration();
        integration.setType((String) request.get("type"));
        integration.setHttpMethod((String) request.get("httpMethod"));
        integration.setUri((String) request.get("uri"));

        if (request.get("passthroughBehavior") != null) {
            integration.setPassthroughBehavior((String) request.get("passthroughBehavior"));
        }

        integration.setContentHandling((String) request.get("contentHandling"));
        integration.setCredentials((String) request.get("credentials"));
        integration.setCacheNamespace(request.get("cacheNamespace") != null
                ? (String) request.get("cacheNamespace") : resourceId);
        integration.setResponseTransferMode(transferMode(request.get("responseTransferMode")));
        validateTransferMode(integration.getResponseTransferMode(), integration.getType());
        if (request.get("connectionType") != null) {
            integration.setConnectionType((String) request.get("connectionType"));
        }
        integration.setConnectionId((String) request.get("connectionId"));

        if (request.get("timeoutInMillis") instanceof Number timeout) {
            integration.setTimeoutInMillis(parseIntegrationTimeout(timeout));
        }

        if (request.get("cacheKeyParameters") instanceof List<?> cacheKeys) {
            integration.setCacheKeyParameters(cacheKeys.stream()
                    .filter(String.class::isInstance).map(String.class::cast).toList());
        }

        if (request.get("tlsConfig") instanceof Map<?, ?> tls) {
            integration.setTlsConfig(new Integration.TlsConfig(
                    Boolean.TRUE.equals(tls.get("insecureSkipVerification"))));
        }

        @SuppressWarnings("unchecked")
        Map<String, String> reqParams = (Map<String, String>) request.get("requestParameters");
        if (reqParams != null) integration.setRequestParameters(reqParams);

        @SuppressWarnings("unchecked")
        Map<String, String> reqTemplates = (Map<String, String>) request.get("requestTemplates");
        if (reqTemplates != null) integration.setRequestTemplates(reqTemplates);

        method.setMethodIntegration(integration);
        resourceStore.put(resourceKey(region, apiId, resourceId), resource);
        return integration;
    }

    public Integration getIntegration(String region, String apiId, String resourceId, String httpMethod) {
        // Only the Get operations name the integration for a missing method; the writers use methodIntegration.
        MethodConfig method = getResource(region, apiId, resourceId).getResourceMethods().get(httpMethod.toUpperCase());
        if (method == null || method.getMethodIntegration() == null) {
            throw ApiGatewayErrors.notFound("Integration");
        }
        return method.getMethodIntegration();
    }

    /** The integration of a method that must exist: a missing method is named before a missing integration. */
    private Integration methodIntegration(String region, String apiId, String resourceId, String httpMethod) {
        getMethod(region, apiId, resourceId, httpMethod);
        return getIntegration(region, apiId, resourceId, httpMethod);
    }

    public synchronized void deleteIntegration(String region, String apiId, String resourceId, String httpMethod) {
        ApiGatewayResource resource = getResource(region, apiId, resourceId);
        MethodConfig method = resource.getResourceMethods().get(httpMethod.toUpperCase());
        if (method == null) {
            throw ApiGatewayErrors.notFound("Method");
        }
        // A method with no integration is a no-op success, as on AWS.
        method.setMethodIntegration(null);
        resourceStore.put(resourceKey(region, apiId, resourceId), resource);
    }

    // ──────────────────────────── Integration Responses ────────────────────────────

    public synchronized IntegrationResponse putIntegrationResponse(String region, String apiId, String resourceId,
                                                                   String httpMethod, String statusCode,
                                                                   Map<String, Object> request) {
        Integration integration = methodIntegration(region, apiId, resourceId, httpMethod);
        @SuppressWarnings("unchecked")
        Map<String, String> respParams = (Map<String, String>) request.get("responseParameters");
        @SuppressWarnings("unchecked")
        Map<String, String> respTemplates = (Map<String, String>) request.get("responseTemplates");
        String selectionPattern = (String) request.getOrDefault("selectionPattern", "");

        IntegrationResponse ir = new IntegrationResponse(statusCode, selectionPattern,
                respParams != null ? respParams : new HashMap<>(),
                respTemplates != null ? respTemplates : new HashMap<>(),
                (String) request.get("contentHandling"));

        integration.getIntegrationResponses().put(statusCode, ir);
        resourceStore.put(resourceKey(region, apiId, resourceId),
                getResource(region, apiId, resourceId));
        return ir;
    }

    public IntegrationResponse getIntegrationResponse(String region, String apiId, String resourceId,
                                                      String httpMethod, String statusCode) {
        Integration integration = getIntegration(region, apiId, resourceId, httpMethod);
        IntegrationResponse ir = integration.getIntegrationResponses().get(statusCode);
        if (ir == null) {
            throw ApiGatewayErrors.invalidResponseStatusCode();
        }
        return ir;
    }

    public synchronized void deleteIntegrationResponse(String region, String apiId, String resourceId,
                                                       String httpMethod, String statusCode) {
        Integration integration = methodIntegration(region, apiId, resourceId, httpMethod);
        if (integration.getIntegrationResponses().remove(statusCode) == null) {
            throw ApiGatewayErrors.invalidResponseStatusCode();
        }
        resourceStore.put(resourceKey(region, apiId, resourceId), getResource(region, apiId, resourceId));
    }

    public synchronized IntegrationResponse updateIntegrationResponse(String region, String apiId, String resourceId, String httpMethod, String statusCode, List<Map<String, String>> patchOperations) {
        getMethod(region, apiId, resourceId, httpMethod);
        IntegrationResponse response = getIntegrationResponse(region, apiId, resourceId, httpMethod, statusCode);
        String selectionPattern = response.selectionPattern();
        if (patchOperations != null) {
            for (Map<String, String> patch : patchOperations) {
                String op = patch.get("op");
                String path = patch.get("path");
                String value = patch.get("value");
                if (value == null || !("add".equals(op) || "replace".equals(op)) || !"/selectionPattern".equals(path)) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
                selectionPattern = value;
            }
        }
        IntegrationResponse newResponse = new IntegrationResponse(response.statusCode(), selectionPattern, response.responseParameters(), response.responseTemplates(), response.contentHandling());
        getIntegration(region, apiId, resourceId, httpMethod).getIntegrationResponses().put(statusCode, newResponse);
        resourceStore.put(resourceKey(region, apiId, resourceId), getResource(region, apiId, resourceId));
        return newResponse;
    }

    // ──────────────────────────── Deployments ────────────────────────────

    public synchronized Deployment createDeployment(String region, String apiId, Map<String, Object> request) {
        getRestApi(region, apiId);
        String description = (String) request.getOrDefault("description", "");
        String stageName = (String) request.get("stageName");
        boolean deploysStage = stageName != null && !stageName.isBlank();
        Map<String, String> stageVariables = deploysStage ? stageVariables(request) : null;
        Stage.CanarySettings canary = deploysStage && request.get("canarySettings") instanceof Map<?, ?> given
                ? canarySettings(given) : null;
        if (canary != null && stageStore.get(stageKey(region, apiId, stageName)).isEmpty()) {
            throw new AwsException("BadRequestException", "Stage " + stageName
                    + " does not exist: a canary release deployment needs an existing stage", 400);
        }
        String snapshot;
        Map<String, String> schemas;
        try {
            snapshot = JSON.writeValueAsString(new DeploymentExportSnapshot(getRestApi(region, apiId),
                    getResources(region, apiId), getModels(region, apiId), getAuthorizers(region, apiId),
                    getRequestValidators(region, apiId), getGatewayResponses(region, apiId).stream()
                            .filter(response -> !response.isDefaultResponse()).toList()));
            schemas = modelSchemas(JSON.readValue(snapshot, DeploymentExportSnapshot.class).models());
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot capture REST API deployment", e);
        }
        Deployment deployment = new Deployment(shortId(10), description, System.currentTimeMillis() / 1000L, snapshot);
        deploymentModelStore.put(deploymentKey(region, apiId, deployment.id()), schemas);
        deploymentStore.put(deploymentKey(region, apiId, deployment.id()), deployment);
        LOG.infov("Created deployment {0} for API {1}", deployment.id(), apiId);

        if (deploysStage) {
            deployStage(region, apiId, stageName, deployment.id(), stageVariables, request, canary);
        }
        return deployment;
    }

    /**
     * Points {@code stageName} at {@code deploymentId}, creating the stage if it doesn't exist.
     *
     * <p>The API does not document collision behavior. Repointing preserves existing stage
     * settings and supports repeated deployments. The request's {@code cacheClusterEnabled},
     * {@code cacheClusterSize} and {@code tracingEnabled} apply to the stage, and a redeploy that
     * leaves one out keeps the stage's, as AWS does (measured): {@code cacheClusterEnabled: false}
     * turns an existing cache cluster off, keeping its size.
     *
     * <p>A deployment with {@code canarySettings} is a canary release deployment: it goes onto a stage
     * that exists as the stage's canary, and the stage keeps the deployment it had, as AWS's page for
     * creating one says.
     */
    private synchronized void deployStage(String region, String apiId, String stageName, String deploymentId,
                                          Map<String, String> variables, Map<String, Object> request,
                                          Stage.CanarySettings canary) {
        getRestApi(region, apiId);
        String key = stageKey(region, apiId, stageName);
        long now = System.currentTimeMillis() / 1000L;
        Stage stage = stageStore.get(key).orElse(null);
        if (stage == null) {
            stage = new Stage();
            stage.setStageName(stageName);
            stage.setCreatedDate(now);
            stage.setDescription((String) request.get("stageDescription"));
        }
        if (canary == null) {
            stage.setDeploymentId(deploymentId);
        } else {
            stage.setCanarySettings(new Stage.CanarySettings(canary.percentTraffic(), deploymentId,
                    canary.stageVariableOverrides(), canary.useStageCache()));
        }
        stage.setLastUpdatedDate(now);

        if (variables != null) {
            stage.setVariables(variables);
        }
        CacheCluster cacheCluster = CacheCluster.of(stage);
        applyCacheClusterAndTracing(stage, request);

        stageStore.put(key, stage);
        dropResponsesOfAReplacedCache(region, apiId, stage, cacheCluster);
        LOG.infov("Deployed stage {0} of API {1} to deployment {2}", stageName, apiId, deploymentId);
    }

    /**
     * Applies a CreateStage or CreateDeployment request's {@code cacheClusterEnabled},
     * {@code cacheClusterSize} and {@code tracingEnabled} to {@code stage}, each one the request
     * carries, keeping the stage's own where it carries none. A size applies when the cache cluster
     * ends up enabled, and an enabled cluster given none keeps its own or gets 0.5 GB.
     */
    private static void applyCacheClusterAndTracing(Stage stage, Map<String, Object> request) {
        if (request.get("cacheClusterEnabled") instanceof Boolean cacheClusterEnabled) {
            stage.setCacheClusterEnabled(cacheClusterEnabled);
        }
        if (stage.isCacheClusterEnabled()) {
            stage.setCacheClusterSize(request.get("cacheClusterSize") instanceof String size ? size
                    : Objects.requireNonNullElse(stage.getCacheClusterSize(), DEFAULT_CACHE_CLUSTER_SIZE));
        }
        if (request.get("tracingEnabled") instanceof Boolean tracingEnabled) {
            stage.setTracingEnabled(tracingEnabled);
        }
    }

    public List<Deployment> getDeployments(String region, String apiId) {
        getRestApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return deploymentStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<Deployment> getDeploymentsPage(String region, String apiId,
                                                        String limit, String position) {
        List<Deployment> deployments = getDeployments(region, apiId);
        String scope = regionResolver.getAccountId() + "::" + region + "::" + apiId + "::";
        return pageById(deployments, deployment -> scope + deployment.id(),
                Pagination.parseMaxResults(limit, "limit", "BadRequestException"), position);
    }

    public Deployment getDeployment(String region, String apiId, String deploymentId) {
        return deploymentStore.get(deploymentKey(region, apiId, deploymentId))
                .orElseThrow(() -> ApiGatewayErrors.notFound("Deployment"));
    }

    /** A deployment that a stage or its canary release serves stays, as on AWS. */
    public synchronized void deleteDeployment(String region, String apiId, String deploymentId) {
        getDeployment(region, apiId, deploymentId);
        for (Stage stage : getStages(region, apiId)) {
            Stage.CanarySettings canary = stage.getCanarySettings();
            if (deploymentId.equals(stage.getDeploymentId())
                    || canary != null && deploymentId.equals(canary.deploymentId())) {
                throw new AwsException("BadRequestException",
                        "Active stages pointing to this deployment must be moved or deleted", 400);
            }
        }
        deploymentStore.delete(deploymentKey(region, apiId, deploymentId));
        deploymentModelStore.delete(deploymentKey(region, apiId, deploymentId));
    }

    Map<String, String> getDeploymentModelSchemas(String region, String apiId, String deploymentId) {
        if (deploymentId != null) {
            Optional<Map<String, String>> schemas = deploymentModelStore.get(deploymentKey(region, apiId, deploymentId));
            if (schemas.isPresent()) {
                return schemas.get();
            }
        }
        // Deployments persisted before model snapshots were introduced retain their existing behavior.
        return currentModelSchemas(region, apiId);
    }

    private Map<String, String> currentModelSchemas(String region, String apiId) {
        return modelSchemas(getModels(region, apiId));
    }

    private Map<String, String> modelSchemas(List<Model> models) {
        Map<String, String> schemas = new HashMap<>();
        for (Model model : models) {
            if (model.getSchema() != null) {
                schemas.put(model.getName(), model.getSchema());
            }
        }
        return Map.copyOf(schemas);
    }

    public Deployment updateDeployment(String region, String apiId, String deploymentId, List<Map<String, String>> patchOperations) {
        Deployment existing = getDeployment(region, apiId, deploymentId);
        if (patchOperations != null) {
            String newDescription = existing.description();
            for (Map<String, String> op : patchOperations) {
                String operation = op.get("op");
                if (!"add".equals(operation) && !"replace".equals(operation)) {
                    throw new AwsException("BadRequestException", "Unsupported operation", 400);
                }
                String path = op.get("path");
                String value = op.get("value");
                if (path == null || value == null) {
                    throw new AwsException("BadRequestException", "Missing path or value", 400);
                }
                if (!"/description".equals(path)) {
                    throw new AwsException("BadRequestException", "Unsupported operation or path", 400);
                }
                newDescription = value;
            }
            Deployment updated = new Deployment(existing.id(), newDescription, existing.createdDate(), existing.exportSnapshot());
            deploymentStore.put(deploymentKey(region, apiId, deploymentId), updated);
            return updated;
        }
        return existing;
    }

    /**
     * Gives a deployment {@code description}, or none when it is null, which a patch cannot express: its replace takes
     * a value. For a CloudFormation update and its rollback.
     */
    public void updateDeploymentDescription(String region, String apiId, String deploymentId, String description) {
        Deployment existing = getDeployment(region, apiId, deploymentId);
        deploymentStore.put(deploymentKey(region, apiId, deploymentId),
                new Deployment(existing.id(), description, existing.createdDate(), existing.exportSnapshot()));
    }

    public synchronized ObjectNode exportRestApi(String region, String apiId, String stageName, String exportType,
                                    String extensions) {
        Stage stage = getStage(region, apiId, stageName);
        if (!"oas30".equals(exportType) && !"swagger".equals(exportType)) {
            throw new AwsException("BadRequestException", "Invalid export type: " + exportType, 400);
        }
        Set<String> selected = extensions == null || extensions.isBlank()
                ? Set.of() : new HashSet<>(List.of(extensions.split(",")));
        if (!EXPORT_EXTENSIONS.containsAll(selected)) {
            throw new AwsException("BadRequestException", "Unsupported export extensions: " + extensions, 400);
        }
        Deployment deployment = documentationDeployment(region, apiId, stage.getDeploymentId());
        if (deployment.exportSnapshot() == null) {
            throw new AwsException("BadRequestException",
                    "This deployment predates export snapshots. Redeploy the API before exporting it.", 400);
        }
        try {
            DeploymentExportSnapshot snapshot = JSON.readValue(deployment.exportSnapshot(), DeploymentExportSnapshot.class);
            snapshot.api().setPolicy(policyOf(region, snapshot.api()));
            boolean all = selected.contains("apigateway");
            ObjectNode document = RestApiOpenApiExporter.export(snapshot, "swagger".equals(exportType),
                    all || selected.contains("integrations"), all || selected.contains("authorizers"), all);
            String host = AwsEndpoints.executeApiHost(apiId, region);
            if ("swagger".equals(exportType)) {
                document.put("host", host);
                document.put("basePath", "/" + stageName);
                document.putArray("schemes").add("https");
            } else {
                document.putArray("servers").addObject().put("url", "https://" + host + "/" + stageName);
            }
            // The parts are included by default, unlike the other extensions.
            if (stage.getDocumentationVersion() != null
                    && (selected.isEmpty() || all || selected.contains("documentation"))) {
                RestApiDocumentationExporter.apply(document,
                        getDocumentationVersion(region, apiId, stage.getDocumentationVersion()),
                        "swagger".equals(exportType));
            }
            return document;
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot read REST API deployment snapshot", e);
        }
    }

    // ──────────────────────────── Stages ────────────────────────────

    private static final String STAGE_METHOD_PATH = "/methodSettings/";
    private static final String STAGE_CANARY_PATH = "/canarySettings/";
    private static final String STAGE_CANARY_OVERRIDES_PATH = STAGE_CANARY_PATH + "stageVariableOverrides/";
    private static final Set<String> STAGE_CANARY_MEMBERS = Set.of(STAGE_CANARY_PATH + "percentTraffic",
            STAGE_CANARY_PATH + "deploymentId", STAGE_CANARY_PATH + "useStageCache",
            STAGE_CANARY_PATH + "stageVariableOverrides");
    private static final String STAGE_VARIABLE_PATH = "/variables/";
    private static final String CLIENT_CERTIFICATE_PATH = "/clientCertificateId";
    private static final String DOCUMENTATION_VERSION_PATH = "/documentationVersion";
    private static final String DESCRIPTION_PATH = "/description";
    private static final Set<String> EXPORT_EXTENSIONS =
            Set.of("integrations", "authorizers", "documentation", "apigateway");
    private static final Pattern STAGE_VARIABLE_NAME = Pattern.compile("[A-Za-z0-9_]+");
    private static final Pattern STAGE_VARIABLE_VALUE = Pattern.compile("[A-Za-z0-9-._~:/?#&=,]+");
    private static final String INVALID_THROTTLING = "Invalid throttling setting";
    private static final int MAX_CACHE_TTL_SECONDS = 3600;
    private static final String INVALID_CACHE_TTL =
            "Invalid time-to-live setting, must be an integer no greater than " + MAX_CACHE_TTL_SECONDS;
    /** CreateStage's constraints, generated by {@code tools/aws/regen_apigateway_stage_shapes.py}. */
    private static final RequestConstraintCheck STAGE_CONSTRAINTS = RequestConstraintCheck.load(
            "aws/apigateway-stage-request-shapes.json", "API Gateway stage request shapes",
            RequestConstraintCheck.standardMessages("BadRequestException"));

    public Stage createStage(String region, String apiId, Map<String, Object> request) {
        return createStage(region, apiId, request, null);
    }

    /** CreateStage with a client certificate, which CloudFormation gives a new stage and the API only an existing one. */
    public synchronized Stage createStage(String region, String apiId, Map<String, Object> request,
                                          String clientCertificateId) {
        requireDocumentationApi(region, apiId);
        String documentationVersion = emptyToNull(request.get("documentationVersion"));
        if (documentationVersion != null) {
            requireDocumentationVersion(region, apiId, documentationVersion);
        }
        String stageName = (String) request.get("stageName");
        String deploymentId = (String) request.get("deploymentId");

        if (stageName == null || stageName.isBlank()) {
            throw new AwsException("BadRequestException", "Stage name must be non-empty", 400);
        }
        if (deploymentId == null || deploymentId.isBlank()) {
            throw new AwsException("BadRequestException", "deploymentId is required", 400);
        }
        if (stageStore.get(stageKey(region, apiId, stageName)).isPresent()) {
            throw new AwsException("ConflictException", "Stage already exists", 409);
        }

        Stage stage = new Stage();
        stage.setStageName(stageName);
        stage.setDeploymentId(deploymentId);
        stage.setDescription((String) request.get("description"));
        stage.setCreatedDate(System.currentTimeMillis() / 1000L);
        stage.setLastUpdatedDate(stage.getCreatedDate());

        Map<String, String> variables = stageVariables(request);
        if (variables != null) {
            stage.setVariables(variables);
        }

        applyCacheClusterAndTracing(stage, request);
        if (request.get("canarySettings") instanceof Map<?, ?> canary) {
            stage.setCanarySettings(canarySettings(canary));
        }
        stage.getTags().putAll(requestTags(request));
        if (request.get("accessLogSettings") instanceof Map<?, ?> logs) {
            stage.setAccessLogSettings(new Stage.AccessLogSettings(
                    logs.get("destinationArn") instanceof String arn ? arn : null,
                    logs.get("format") instanceof String format ? format : null));
        }
        if (request.get("methodSettings") instanceof Map<?, ?> methods) {
            methods.forEach((key, value) -> {
                if (key instanceof String name && value instanceof MethodSetting setting) {
                    stage.getMethodSettings().put(name, setting);
                }
            });
        }

        stage.setDocumentationVersion(documentationVersion);
        stage.setClientCertificateId(emptyToNull(clientCertificateId));
        storeStage(region, apiId, stage, null);
        LOG.infov("Created stage {0} for API {1}", stageName, apiId);
        return stage;
    }

    /** The {@code variables} of a request, each one checked, or null when the request has none. */
    private static Map<String, String> stageVariables(Map<String, Object> request) {
        if (request.get("variables") == null) {
            return null;
        }
        if (!(request.get("variables") instanceof Map<?, ?> given)) {
            throw new AwsException("BadRequestException", "variables must be a map of strings.", 400);
        }
        Map<String, String> variables = new LinkedHashMap<>();
        given.forEach((key, value) -> {
            String name = String.valueOf(key);
            String text = value instanceof String string ? string : null;
            requireValidStageVariable(name, text);
            variables.put(name, text);
        });
        return variables;
    }

    /**
     * Refuses a stage variable outside what the CreateStage reference allows: "Variable names can have alphanumeric
     * and underscore characters, and the values must match {@code [A-Za-z0-9-._~:/?#&=,]+}".
     */
    public static void requireValidStageVariable(String name, String value) {
        if (!STAGE_VARIABLE_NAME.matcher(name).matches()
                || value == null || !STAGE_VARIABLE_VALUE.matcher(value).matches()) {
            throw new AwsException("BadRequestException", "Invalid stage variable " + name
                    + ": names take letters, digits and underscores, and values must match "
                    + STAGE_VARIABLE_VALUE, 400);
        }
    }

    public synchronized Stage getStage(String region, String apiId, String stageName) {
        requireDocumentationApi(region, apiId);
        return stageStore.get(stageKey(region, apiId, stageName))
                .orElseThrow(() -> ApiGatewayErrors.notFound("stage"));
    }

    public synchronized List<Stage> getStages(String region, String apiId) {
        requireDocumentationApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return stageStore.scan(k -> k.startsWith(prefix));
    }

    /**
     * Applies an UpdateStage patch whole or not at all, as AWS does (measured, us-east-1, 2026-12-17): an operation AWS
     * refuses leaves the stage as it was, the operations before it included. The patch applies to a copy of the
     * stored stage, stored once every operation has applied.
     */
    public synchronized Stage updateStage(String region, String apiId, String stageName,
                             List<Map<String, String>> patchOperations) {
        Stage stage = JSON.convertValue(getStage(region, apiId, stageName), Stage.class);
        LOG.infov("Updating stage {0} with {1} operations", stageName, patchOperations != null ? patchOperations.size() : 0);
        CacheCluster cacheCluster = CacheCluster.of(stage);
        String certificateBefore = stage.getClientCertificateId();
        if (patchOperations != null) {
            requireValidCacheCluster(stage, patchOperations);
            for (Map<String, String> op : patchOperations) {
                String opType = op.get("op");
                String path = op.getOrDefault("path", "");
                String value = op.get("value");
                LOG.infov("Patch operation: op={0}, path={1}, value={2}", opType, path, value);

                if (CLIENT_CERTIFICATE_PATH.equals(path) || DOCUMENTATION_VERSION_PATH.equals(path)) {
                    requireReplace(opType, path);
                    String assigned = value == null || value.isEmpty() ? null : value;
                    if (assigned != null && DOCUMENTATION_VERSION_PATH.equals(path)) {
                        requireDocumentationVersion(region, apiId, assigned);
                    }
                    setStagePatchField(stage, path, assigned);
                    continue;
                }
                if ("remove" .equals(opType) && "/accessLogSettings" .equals(path)) {
                    stage.setAccessLogSettings(null);
                    continue;
                }
                if ("remove".equals(opType) && STAGE_LOG_PATHS.contains(path)) {
                    setStageLogField(stage, path, null);
                    continue;
                }
                if ("remove".equals(opType) && "/canarySettings".equals(path)) {
                    stage.setCanarySettings(null);
                    continue;
                }
                if ("remove".equals(opType) && path.startsWith(STAGE_CANARY_OVERRIDES_PATH)) {
                    removeCanaryOverride(stage, path.substring(STAGE_CANARY_OVERRIDES_PATH.length()));
                    continue;
                }
                if ("remove" .equals(opType) && path.startsWith(STAGE_VARIABLE_PATH)) {
                    stage.getVariables().remove(path.substring(STAGE_VARIABLE_PATH.length()));
                    continue;
                }
                if (!"replace" .equals(opType) && !"add" .equals(opType)) continue;

                if ("/description".equals(path) || "/deploymentId".equals(path)
                        || "/accessLogSettings/destinationArn".equals(path) || "/accessLogSettings/format".equals(path)) {
                    // The direct patch API reads an empty description as cleared.
                    setStagePatchField(stage, path, "/description".equals(path) && "".equals(value) ? null : value);
                } else if ("/tracingEnabled".equals(path)) {
                    stage.setTracingEnabled(Boolean.parseBoolean(value));
                } else if ("/cacheClusterEnabled".equals(path)) {
                    stage.setCacheClusterEnabled(Boolean.parseBoolean(value));
                } else if ("/cacheClusterSize".equals(path)) {
                    stage.setCacheClusterSize(value);
                } else if (isCanaryMember(path)) {
                    patchCanarySetting(stage, path.substring(STAGE_CANARY_PATH.length()), value);
                } else if (path.startsWith(STAGE_VARIABLE_PATH)) {
                    String varKey = path.substring(STAGE_VARIABLE_PATH.length());
                    requireValidStageVariable(varKey, value);
                    LOG.infov("Setting stage variable {0} = {1}", varKey, value);
                    stage.getVariables().put(varKey, value);
                } else {
                    applyMethodSettingPatch(stage, opType, path, value);
                }
            }
        }
        stage.setLastUpdatedDate(System.currentTimeMillis() / 1000L);
        storeStage(region, apiId, stage, certificateBefore);
        dropResponsesOfAReplacedCache(region, apiId, stage, cacheCluster);
        return stage;
    }

    /** Stores a stage, once a client certificate it did not have before proves usable. */
    private void storeStage(String region, String apiId, Stage stage, String certificateBefore) {
        String key = stageKey(region, apiId, stage.getStageName());
        String certificateId = stage.getClientCertificateId();
        if (certificateId == null || certificateId.equals(certificateBefore)) {
            stageStore.put(key, stage);
        } else {
            clientCertificates.assign(region, certificateId, () -> stageStore.put(key, stage));
        }
    }

    /** Refuses every patch operation but {@code replace}, with AWS's message. */
    private static void requireReplace(String op, String path) {
        if (!"replace".equals(op)) {
            throw new AwsException("BadRequestException", "Invalid " + op + " operation with path: " + path, 400);
        }
    }

    /** The certificate {@code stage} presents to its HTTP backends, or null when it has none. */
    ClientIdentity clientIdentity(String region, Stage stage) {
        return stage.getClientCertificateId() == null ? null
                : clientCertificates.identity(region, stage.getClientCertificateId());
    }

    /** A stage's cache cluster as far as its cached data goes: whether it is on, and its size. */
    private record CacheCluster(boolean enabled, String size) {
        static CacheCluster of(Stage stage) {
            return new CacheCluster(stage.isCacheClusterEnabled(), stage.getCacheClusterSize());
        }
    }

    /**
     * Drops the stage's cached responses when the cache cluster that held them is gone: turned off, or resized
     * while on, which AWS does by replacing the cluster ("All existing cached data is deleted").
     */
    private void dropResponsesOfAReplacedCache(String region, String apiId, Stage stage, CacheCluster before) {
        if (before.enabled() && !before.equals(CacheCluster.of(stage))) {
            responseCache.drop(responseCacheScope(region, apiId, stage.getStageName()));
        }
    }

    /** A stage and the response cache taken with it. */
    record StageWithResponseCache(Stage stage, Map<StageResponseCache.Key, StageResponseCache.CachedResponse> responseCache) { }

    /**
     * The stage and its current response cache, for the execute path. The cache is taken before the stage is read,
     * and every write that drops a stage's cache changes the stored stage first, so a request never pairs the stage
     * as it was with the cache that replaced it: a response it stores after a drop lands in the dropped cache, which
     * nothing reads again. An unknown stage is refused before a cache is made for it.
     */
    StageWithResponseCache stageWithResponseCache(String region, String apiId, String stageName) {
        getStage(region, apiId, stageName);
        Map<StageResponseCache.Key, StageResponseCache.CachedResponse> entries =
                responseCache.entries(responseCacheScope(region, apiId, stageName));
        return new StageWithResponseCache(getStage(region, apiId, stageName), entries);
    }

    private StageScope responseCacheScope(String region, String apiId, String stageName) {
        return new StageScope(regionResolver.getAccountId(), region, apiId, stageName);
    }

    /**
     * Refuses an UpdateStage patch that leaves the stage's cache on without a size AWS offers, with AWS's
     * message (measured, us-east-1, 2026-12-11). With the cache off, AWS stores whatever size it is
     * given; turning the cache on, or resizing it while it is on, checks the size, and UpdateStage gives
     * no default one.
     */
    private static void requireValidCacheCluster(Stage stage, List<Map<String, String>> patchOperations) {
        boolean enabled = stage.isCacheClusterEnabled();
        String size = stage.getCacheClusterSize();
        boolean patched = false;
        for (Map<String, String> op : patchOperations) {
            if (!"replace".equals(op.get("op")) && !"add".equals(op.get("op"))) {
                continue;
            }
            if ("/cacheClusterEnabled".equals(op.get("path"))) {
                enabled = Boolean.parseBoolean(op.get("value"));
                patched = true;
            } else if ("/cacheClusterSize".equals(op.get("path"))) {
                size = op.get("value");
                patched = true;
            }
        }
        if (patched && enabled && !isOfferedCacheSize(size)) {
            throw new AwsException("BadRequestException", "Invalid stage cache size: " + size, 400);
        }
    }

    /** Whether {@code size} is one of the cache sizes, in GB, CreateStage's {@code cacheClusterSize} models. */
    private static boolean isOfferedCacheSize(String size) {
        return size != null
                && STAGE_CONSTRAINTS.violations("CreateStage", "cacheClusterSize", StringNode.valueOf(size)).isEmpty();
    }

    /** Stack patch: capture only changed fields under the same monitor as direct stage edits. */
    public synchronized Map<String, String> updateStageForStack(String region, String apiId, String stageName,
                                                               Map<String, String> changes,
                                                               Map<String, ObjectNode> methodChanges) {
        Map<String, String> patch = new HashMap<>(changes);
        methodChanges.forEach((key, fields) -> patch.put(STAGE_METHOD_PATH + key, fields == null ? null : fields.toString()));
        return applyStackStagePatch(region, apiId, stageName, patch, true);
    }

    /** Restores the changed fields at the same API and stage name. Missing keys keep their live values. */
    public synchronized void restoreStage(String region, String apiId, String stageName, Map<String, String> changes) {
        applyStackStagePatch(region, apiId, stageName, changes, false);
    }

    /**
     * Applies the changed fields and answers each one's previous value. A {@code /variables/<name>} path
     * with no value removes the variable, {@code /canarySettings} carries the canary as JSON text, none
     * for no canary. {@code validate} is off for a restore, which puts back what the stage held.
     */
    private Map<String, String> applyStackStagePatch(String region, String apiId, String stageName,
                                                      Map<String, String> changes, boolean validate) {
        Stage stage = getStage(region, apiId, stageName);
        if (validate) {
            requireValidStackStagePatch(region, apiId, stage, changes);
        }
        CacheCluster cacheCluster = CacheCluster.of(stage);
        Map<String, String> prior = new HashMap<>();
        changes.forEach((path, value) -> {
            if (path.startsWith(STAGE_METHOD_PATH)) {
                collectMethodSettingUndo(stage, path, value, prior);
                return;
            }
            if (path.startsWith(STAGE_VARIABLE_PATH)) {
                String before = stage.getVariables().get(path.substring(STAGE_VARIABLE_PATH.length()));
                if (!Objects.equals(before, value)) {
                    prior.put(path, before);
                }
                return;
            }
            Stage.AccessLogSettings logs = stage.getAccessLogSettings();
            String old = switch (path) {
                case "/deploymentId" -> stage.getDeploymentId();
                case "/description" -> stage.getDescription();
                case "/tracingEnabled" -> String.valueOf(stage.isTracingEnabled());
                case CLIENT_CERTIFICATE_PATH -> stage.getClientCertificateId();
                case DOCUMENTATION_VERSION_PATH -> stage.getDocumentationVersion();
                case "/accessLogSettings/destinationArn" -> logs == null ? null : logs.destinationArn();
                case "/accessLogSettings/format" -> logs == null ? null : logs.format();
                case "/cacheClusterEnabled" -> String.valueOf(stage.isCacheClusterEnabled());
                case "/cacheClusterSize" -> stage.getCacheClusterSize();
                case "/canarySettings" -> canaryJson(stage.getCanarySettings());
                default -> throw new IllegalArgumentException("Unsupported stack stage patch path: " + path);
            };
            String wanted = "/canarySettings".equals(path) ? canaryJson(readCanary(value)) : value;
            if (!Objects.equals(old, wanted)) {
                prior.put(path, old);
            }
        });
        Stage.AccessLogSettings oldLogs = stage.getAccessLogSettings();
        boolean writesLogs = changes.containsKey("/accessLogSettings/destinationArn")
                || changes.containsKey("/accessLogSettings/format");
        if (prior.isEmpty() && !(writesLogs && emptyStageLogs(oldLogs))) {
            return prior;
        }
        String certificateBefore = stage.getClientCertificateId();
        long updated = stage.getLastUpdatedDate();
        try {
            prior.keySet().forEach(path -> setStagePatchField(stage, path, changes.get(path)));
            if (writesLogs && emptyStageLogs(stage.getAccessLogSettings())) {
                stage.setAccessLogSettings(null);
            }
            stage.setLastUpdatedDate(System.currentTimeMillis() / 1000L);
            // A restore puts back the certificate the stage held, also one gone since or stored before they were checked.
            storeStage(region, apiId, stage, validate ? certificateBefore : stage.getClientCertificateId());
        } catch (RuntimeException failure) {
            // In-memory reads can return the stored object. Do not leave it changed when put throws.
            prior.forEach((path, value) -> setStagePatchField(stage, path, value));
            stage.setAccessLogSettings(oldLogs);
            stage.setLastUpdatedDate(updated);
            throw failure;
        }
        dropResponsesOfAReplacedCache(region, apiId, stage, cacheCluster);
        return prior;
    }

    /**
     * Refuses a stack patch the stage would not take: a cache cluster left on without a size AWS offers, a
     * documentation version the API does not have, a canary share outside 0 to 100.
     */
    private void requireValidStackStagePatch(String region, String apiId, Stage stage, Map<String, String> changes) {
        List<Map<String, String>> cachePatch = new ArrayList<>();
        for (String path : List.of("/cacheClusterEnabled", "/cacheClusterSize")) {
            if (changes.containsKey(path)) {
                Map<String, String> op = new HashMap<>();
                op.put("op", "replace");
                op.put("path", path);
                op.put("value", changes.get(path));
                cachePatch.add(op);
            }
        }
        requireValidCacheCluster(stage, cachePatch);
        String documentationVersion = changes.get(DOCUMENTATION_VERSION_PATH);
        if (documentationVersion != null) {
            requireDocumentationVersion(region, apiId, documentationVersion);
        }
        if (changes.get("/canarySettings") != null) {
            requireValidCanary(readCanary(changes.get("/canarySettings")));
        }
    }

    /** A canary from CreateStage's {@code canarySettings}, each member it carries and no other. */
    private static Stage.CanarySettings canarySettings(Map<?, ?> request) {
        Map<String, String> overrides = new LinkedHashMap<>();
        if (request.get("stageVariableOverrides") instanceof Map<?, ?> given) {
            given.forEach((key, value) -> overrides.put(String.valueOf(key), String.valueOf(value)));
        }
        Stage.CanarySettings canary = new Stage.CanarySettings(
                request.get("percentTraffic") instanceof Number percent ? percent.doubleValue() : null,
                request.get("deploymentId") instanceof String id ? id : null,
                overrides.isEmpty() ? null : overrides,
                request.get("useStageCache") instanceof Boolean useStageCache ? useStageCache : null);
        requireValidCanary(canary);
        return canary;
    }

    private static void requireValidCanary(Stage.CanarySettings canary) {
        if (canary != null && canary.percentTraffic() != null
                && (canary.percentTraffic() < 0 || canary.percentTraffic() > 100)) {
            throw new AwsException("BadRequestException",
                    "Invalid canary percentTraffic: " + canary.percentTraffic() + ", must be between 0 and 100", 400);
        }
    }

    /** The canary as JSON text, null for none; the form {@code /canarySettings} travels in a stack patch. */
    private static String canaryJson(Stage.CanarySettings canary) {
        return canary == null ? null : JSON.valueToTree(canary).toString();
    }

    private static Stage.CanarySettings readCanary(String json) {
        if (json == null) {
            return null;
        }
        try {
            return JSON.readValue(json, Stage.CanarySettings.class);
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("Invalid stack canary settings", failure);
        }
    }

    private static boolean isCanaryMember(String path) {
        return STAGE_CANARY_MEMBERS.contains(path) || path.startsWith(STAGE_CANARY_OVERRIDES_PATH)
                && STAGE_VARIABLE_NAME.matcher(path.substring(STAGE_CANARY_OVERRIDES_PATH.length())).matches();
    }

    /**
     * One {@code /canarySettings/<member>} write of UpdateStage: {@code percentTraffic}, {@code deploymentId},
     * {@code useStageCache} or {@code stageVariableOverrides/<name>}. The first write on a stage with no
     * canary makes one.
     */
    private static void patchCanarySetting(Stage stage, String member, String value) {
        Stage.CanarySettings canary = Objects.requireNonNullElse(stage.getCanarySettings(),
                new Stage.CanarySettings(null, null, null, null));
        Double percent = canary.percentTraffic();
        String deploymentId = canary.deploymentId();
        Boolean useStageCache = canary.useStageCache();
        Map<String, String> overrides = new LinkedHashMap<>(
                canary.stageVariableOverrides() == null ? Map.of() : canary.stageVariableOverrides());
        if ("percentTraffic".equals(member)) {
            try {
                percent = Double.valueOf(value);
            } catch (NumberFormatException | NullPointerException failure) {
                throw new AwsException("BadRequestException", "Invalid canary percentTraffic: " + value, 400);
            }
        } else if ("deploymentId".equals(member)) {
            deploymentId = value;
        } else if ("useStageCache".equals(member)) {
            useStageCache = booleanValue("useStageCache", value);
        } else if (member.startsWith("stageVariableOverrides/")) {
            overrides.put(member.substring("stageVariableOverrides/".length()), value);
        } else {
            return;
        }
        Stage.CanarySettings patched = new Stage.CanarySettings(percent, deploymentId,
                overrides.isEmpty() ? null : overrides, useStageCache);
        requireValidCanary(patched);
        stage.setCanarySettings(patched);
    }

    private static void removeCanaryOverride(Stage stage, String name) {
        Stage.CanarySettings canary = stage.getCanarySettings();
        if (canary == null || canary.stageVariableOverrides() == null) {
            return;
        }
        Map<String, String> overrides = new LinkedHashMap<>(canary.stageVariableOverrides());
        overrides.remove(name);
        stage.setCanarySettings(new Stage.CanarySettings(canary.percentTraffic(), canary.deploymentId(),
                overrides.isEmpty() ? null : overrides, canary.useStageCache()));
    }

    private static void collectMethodSettingUndo(Stage stage, String path, String value, Map<String, String> prior) {
        MethodSetting before = stage.getMethodSettings().get(path.substring(STAGE_METHOD_PATH.length()));
        if (before == null) {
            if (value != null) {
                prior.put(path, null);
            }
        } else if (value == null) {
            prior.put(path, JSON.valueToTree(before).toString());
        } else {
            ObjectNode fields = readMethodFields(value);
            ObjectNode old = JSON.valueToTree(before);
            ObjectNode updated = JSON.valueToTree(mergeMethodFields(before, fields));
            ObjectNode undo = JSON.createObjectNode();
            fields.properties().forEach(field -> {
                String name = field.getKey();
                if (!Objects.equals(old.get(name), updated.get(name))) {
                    undo.set(name, old.get(name));
                }
            });
            if (!undo.isEmpty()) {
                prior.put(path, undo.toString());
            }
        }
    }

    private static boolean emptyStageLogs(Stage.AccessLogSettings logs) {
        return logs != null && logs.destinationArn() == null && logs.format() == null;
    }

    private static void setStagePatchField(Stage stage, String path, String value) {
        if ("/description".equals(path)) {
            stage.setDescription(value);
        } else if ("/deploymentId".equals(path)) {
            stage.setDeploymentId(value);
        } else if ("/tracingEnabled".equals(path)) {
            stage.setTracingEnabled(Boolean.parseBoolean(value));
        } else if (CLIENT_CERTIFICATE_PATH.equals(path)) {
            stage.setClientCertificateId(value);
        } else if (DOCUMENTATION_VERSION_PATH.equals(path)) {
            stage.setDocumentationVersion(value);
        } else if (path.startsWith(STAGE_VARIABLE_PATH)) {
            String name = path.substring(STAGE_VARIABLE_PATH.length());
            if (value == null) {
                stage.getVariables().remove(name);
            } else {
                stage.getVariables().put(name, value);
            }
        } else if ("/cacheClusterEnabled".equals(path)) {
            stage.setCacheClusterEnabled(Boolean.parseBoolean(value));
        } else if ("/cacheClusterSize".equals(path)) {
            stage.setCacheClusterSize(value);
        } else if ("/canarySettings".equals(path)) {
            stage.setCanarySettings(readCanary(value));
        } else if (path.startsWith(STAGE_METHOD_PATH)) {
            String key = path.substring(STAGE_METHOD_PATH.length());
            if (value == null) {
                stage.getMethodSettings().remove(key);
            } else {
                stage.getMethodSettings().put(key, mergeMethodFields(stage.getMethodSettings().get(key), readMethodFields(value)));
            }
        } else {
            setStageLogField(stage, path, value);
        }
    }

    private static ObjectNode readMethodFields(String value) {
        try {
            return JSON.readValue(value, ObjectNode.class);
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("Invalid stack method setting", failure);
        }
    }

    private static MethodSetting mergeMethodFields(MethodSetting before, ObjectNode fields) {
        ObjectNode result = before == null ? JSON.createObjectNode() : JSON.valueToTree(before);
        fields.properties().forEach(field -> {
            if (field.getValue().isNull()) {
                result.remove(field.getKey());
            } else {
                result.set(field.getKey(), field.getValue());
            }
        });
        return JSON.convertValue(result, MethodSetting.class);
    }

    /** What a stage's access logs are written with, each added, replaced and removed on its own. */
    private static final Set<String> STAGE_LOG_PATHS =
            Set.of("/accessLogSettings/destinationArn", "/accessLogSettings/format");

    private static void setStageLogField(Stage stage, String path, String value) {
        Stage.AccessLogSettings logs = stage.getAccessLogSettings();
        stage.setAccessLogSettings("/accessLogSettings/destinationArn".equals(path)
                ? new Stage.AccessLogSettings(value, logs == null ? null : logs.format())
                : new Stage.AccessLogSettings(logs == null ? null : logs.destinationArn(), value));
    }

    private static final List<String> METHOD_SETTING_KEYS = List.of(
            "metrics/enabled",
            "logging/loglevel",
            "logging/dataTrace",
            "throttling/burstLimit",
            "throttling/rateLimit",
            "caching/enabled",
            "caching/ttlInSeconds",
            "caching/dataEncrypted",
            "caching/requireAuthorizationForCacheControl",
            "caching/unauthorizedCacheControlHeaderStrategy"
    );

    /**
     * The paths AWS lists when it refuses an UpdateStage replace, spelled and spaced as AWS's evaluation suite
     * records them. AWS runs some neighbouring paths together without a comma, and the text must match it.
     */
    private static final String STAGE_PATCH_PATHS = "[/deploymentId, /description, /cacheClusterEnabled, "
            + "/cacheClusterSize, /clientCertificateId, /accessLogSettings, /accessLogSettings/destinationArn, "
            + "/accessLogSettings/format, /{resourcePath}/{httpMethod}/metrics/enabled, "
            + "/{resourcePath}/{httpMethod}/logging/dataTrace, /{resourcePath}/{httpMethod}/logging/loglevel, "
            + "/{resourcePath}/{httpMethod}/throttling/burstLimit/{resourcePath}/{httpMethod}/throttling/rateLimit"
            + "/{resourcePath}/{httpMethod}/caching/ttlInSeconds, /{resourcePath}/{httpMethod}/caching/enabled, "
            + "/{resourcePath}/{httpMethod}/caching/dataEncrypted, "
            + "/{resourcePath}/{httpMethod}/caching/requireAuthorizationForCacheControl, "
            + "/{resourcePath}/{httpMethod}/caching/unauthorizedCacheControlHeaderStrategy, "
            + "/*/*/metrics/enabled, /*/*/logging/dataTrace, /*/*/logging/loglevel, "
            + "/*/*/throttling/burstLimit /*/*/throttling/rateLimit /*/*/caching/ttlInSeconds, "
            + "/*/*/caching/enabled, /*/*/caching/dataEncrypted, "
            + "/*/*/caching/requireAuthorizationForCacheControl, "
            + "/*/*/caching/unauthorizedCacheControlHeaderStrategy, /variables/{variable_name}, /tracingEnabled]";

    /** AWS's answer to a replace of the whole access log settings, a space before the colon included. */
    private static final String ACCESS_LOG_WHOLE_PATH_MESSAGE = "Invalid accessLogSettings path. "
            + "Must be one of : [/accessLogSettings/destinationArn, /accessLogSettings/format]";

    /**
     * Applies a method-settings patch operation in the form
     * <code>/{resourcePath}/{httpMethod}/{settingKey}</code>, e.g.
     * <code>/*&#47;*&#47;metrics/enabled</code> or
     * <code>/pets/GET/throttling/burstLimit</code>. A replace of the whole access log settings is refused as AWS
     * refuses it, and so is any other path that is none of these, except three that stay accepted and ignored as
     * they always were: the whole {@code /variables} and {@code /methodSettings}, which AWS's table of patch
     * operations lists as supported and no recording shows refused, and the whole canary settings, whose handling
     * Floci leaves out.
     */
    private void applyMethodSettingPatch(Stage stage, String op, String path, String value) {
        for (String settingKey : METHOD_SETTING_KEYS) {
            String suffix = "/" + settingKey;
            if (!path.endsWith(suffix) || path.length() == suffix.length()) continue;

            String methodKey = path.substring(1, path.length() - suffix.length());
            int methodSeparator = methodKey.lastIndexOf('/');
            if (methodSeparator < 0 || methodSeparator == methodKey.length() - 1) {
                break;
            }

            MethodSetting setting = stage.getMethodSettings()
                    .computeIfAbsent(methodKey, k -> newMethodSetting(stage));
            applyMethodSettingValue(setting, settingKey, value);
            return;
        }
        if ("replace".equals(op) && "/accessLogSettings".equals(path)) {
            throw new AwsException("BadRequestException", ACCESS_LOG_WHOLE_PATH_MESSAGE, 400);
        }
        if ("/variables".equals(path) || "/methodSettings".equals(path) || "/canarySettings".equals(path)) {
            return;
        }
        requireReplace(op, path);
        throw new AwsException("BadRequestException",
                "Invalid method setting path: " + path + ". Must be one of: " + STAGE_PATCH_PATHS, 400);
    }

    /**
     * A new method setting on {@code stage}. API Gateway starts one created on a stage that has a
     * stage-wide setting as a copy of the stage-wide one at that moment, every field included; a later
     * change to the stage-wide setting does not reach it (measured, us-east-1, 2026-12-11). Without a
     * stage-wide setting it starts from the defaults.
     */
    private static MethodSetting newMethodSetting(Stage stage) {
        return mergeMethodFields(stage.getMethodSettings().get(MethodSetting.STAGE_WIDE_KEY), JSON.createObjectNode());
    }

    /**
     * Reverses RFC 6901 JSON Pointer escaping: {@code ~1} is a literal {@code /} and {@code ~0} a
     * literal {@code ~}. The order matters: {@code ~1} must be decoded first so that {@code ~01}
     * (an escaped literal "~1") is not turned into a slash.
     */
    static String unescapeJsonPointer(String segment) {
        return segment.replace("~1", "/").replace("~0", "~");
    }

    /** Escapes {@code segment} for a patch path or a method setting key; see {@link #unescapeJsonPointer}. */
    public static String escapeJsonPointer(String segment) {
        return segment.replace("~", "~0").replace("/", "~1");
    }

    private void applyMethodSettingValue(MethodSetting setting, String settingKey, String value) {
        if (value == null) return;
        switch (settingKey) {
            case "metrics/enabled" -> setting.setMetricsEnabled(Boolean.parseBoolean(value));
            case "logging/loglevel" -> setting.setLoggingLevel(value);
            case "logging/dataTrace" -> setting.setDataTraceEnabled(Boolean.parseBoolean(value));
            case "throttling/burstLimit" ->
                    setting.setThrottlingBurstLimit(parsedSetting(value, Integer::parseInt, INVALID_THROTTLING));
            case "throttling/rateLimit" ->
                    setting.setThrottlingRateLimit(parsedSetting(value, Double::parseDouble, INVALID_THROTTLING));
            case "caching/enabled" -> setting.setCachingEnabled(Boolean.parseBoolean(value));
            case "caching/ttlInSeconds" -> setting.setCacheTtlInSeconds(cacheTtl(value));
            case "caching/dataEncrypted" -> setting.setCacheDataEncrypted(Boolean.parseBoolean(value));
            case "caching/requireAuthorizationForCacheControl" ->
                    setting.setRequireAuthorizationForCacheControl(Boolean.parseBoolean(value));
            case "caching/unauthorizedCacheControlHeaderStrategy" ->
                    setting.setUnauthorizedCacheControlHeaderStrategy(value);
            default -> { /* unreachable: caller pre-filters by METHOD_SETTING_KEYS */ }
        }
    }

    /**
     * A method setting's number, or the BadRequestException AWS answers when it is not one, with AWS's
     * {@code message} (measured, us-east-1, 2026-12-17).
     */
    private static <T> T parsedSetting(String value, Function<String, T> parser, String message) {
        try {
            return parser.apply(value);
        } catch (NumberFormatException notANumber) {
            throw new AwsException("BadRequestException", message, 400);
        }
    }

    /**
     * A method setting's cache TTL. AWS refuses one above 3600 with the message it gives a TTL that is not an
     * integer, and stores 0 and negative values (measured, us-east-1, 2026-12-17).
     */
    private static int cacheTtl(String value) {
        int ttl = parsedSetting(value, Integer::parseInt, INVALID_CACHE_TTL);
        if (ttl > MAX_CACHE_TTL_SECONDS) {
            throw new AwsException("BadRequestException", INVALID_CACHE_TTL, 400);
        }
        return ttl;
    }

    /**
     * Empties the stage's response cache (FlushStageCache). Measured in us-east-1 on 2026-12-20: AWS accepts the
     * flush whether the stage's cache cluster is on or not, and an unknown API or stage is a {@code NotFoundException}.
     */
    public void flushStageCache(String region, String apiId, String stageName) {
        getStage(region, apiId, stageName);
        responseCache.drop(responseCacheScope(region, apiId, stageName));
    }

    public synchronized void deleteStage(String region, String apiId, String stageName) {
        getStage(region, apiId, stageName);
        synchronized (domainNameLock) {
            requireUnmapped(region, apiId, stageName);
            stageStore.delete(stageKey(region, apiId, stageName));
        }
        responseCache.drop(responseCacheScope(region, apiId, stageName));
    }

    /**
     * Refuses to delete a REST API, or one of its stages, that a base path or API mapping of a custom
     * domain still names, as AWS refuses it (measured, us-east-1): the message names one domain, the
     * first by name, however many map it. Nothing is deleted, the API's mappings included. A mapping
     * to an HTTP or WebSocket API that shares the id is not this API's; one stored without a type is.
     * The caller holds {@code domainNameLock} through the delete, and every mapping write checks its
     * target under it, so a mapping cannot be made to what is being deleted.
     *
     * @param stageName the stage being deleted, or null when the whole API is
     */
    private void requireUnmapped(String region, String apiId, String stageName) {
        getDomainNames(region).stream()
                .map(CustomDomain::getDomainName)
                .sorted()
                .filter(domain -> basePathMappingsByStoredPath(region, domain).values().stream()
                        .anyMatch(mapping -> apiId.equals(mapping.getRestApiId())
                                && (mapping.getApiType() == null || REST_API_TYPE.equals(mapping.getApiType()))
                                && (stageName == null || stageName.equals(mapping.getStage()))))
                .findFirst()
                .ifPresent(domain -> {
                    String kind = stageName == null ? "RestApi" : "stage";
                    throw new AwsException("BadRequestException", "Deleting " + kind + " "
                            + (stageName == null ? apiId : stageName) + " failed. Please remove all base path "
                            + "mappings related to the " + kind + " in your domains: " + domain, 400);
                });
    }

    // ──────────────────────────── Authorizers ────────────────────────────

    public Authorizer createAuthorizer(String region, String apiId, Map<String, Object> request) {
        getRestApi(region, apiId);
        Authorizer authorizer = saveAuthorizer(region, apiId, shortId(6), request);
        LOG.infov("Created authorizer {0} for API {1}", authorizer.getId(), apiId);
        return authorizer;
    }

    private Authorizer saveAuthorizer(String region, String apiId, String authorizerId,
                                      Map<String, Object> request) {
        Authorizer authorizer = new Authorizer();
        authorizer.setId(authorizerId);
        authorizer.setName((String) request.get("name"));
        authorizer.setType(validateAuthorizerType((String) request.get("type")));
        authorizer.setAuthorizerUri((String) request.get("authorizerUri"));
        authorizer.setAuthorizerCredentials((String) request.get("authorizerCredentials"));
        authorizer.setIdentitySource((String) request.get("identitySource"));
        authorizer.setIdentityValidationExpression((String) request.get("identityValidationExpression"));
        authorizer.setAuthType((String) request.get("authType"));
        authorizer.setAuthorizerResultTtlInSeconds(String.valueOf(request.getOrDefault("authorizerResultTtlInSeconds", "300")));
        validateAuthorizerIdentitySource(authorizer.getType(), authorizer.getIdentitySource(),
                authorizer.getAuthorizerResultTtlInSeconds(), false);
        // COGNITO_USER_POOLS authorizers carry the pool ARNs; keep them so get-authorizer reflects them.
        if (request.get("providerARNs") instanceof List<?> arns) {
            List<String> providerArns = new ArrayList<>();
            for (Object arn : arns) {
                if (arn != null) {
                    providerArns.add(arn.toString());
                }
            }
            authorizer.setProviderARNs(providerArns);
        }

        authorizerStore.put(authorizerKey(region, apiId, authorizer.getId()), authorizer);
        return authorizer;
    }

    public Authorizer getAuthorizer(String region, String apiId, String authorizerId) {
        return authorizerStore.get(authorizerKey(region, apiId, authorizerId))
                .orElseThrow(() -> ApiGatewayErrors.notFound("Authorizer"));
    }

    public List<Authorizer> getAuthorizers(String region, String apiId) {
        getRestApi(region, apiId);
        return storedAuthorizers(region, apiId);
    }

    private List<Authorizer> storedAuthorizers(String region, String apiId) {
        String prefix = region + "::" + apiId + "::";
        return authorizerStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<Authorizer> getAuthorizerPage(String region, String apiId, Integer limit,
                                                         String position) {
        return pageById(getAuthorizers(region, apiId), Authorizer::getId, limit, position);
    }

    /**
     * One page of a list, sorted by id here. The token is the id of the last item returned, and
     * an unrecognised token is a {@code BadRequestException}, as on AWS. So is an explicitly empty
     * {@code position}, which AWS refuses instead of serving the first page, and a blank one.
     */
    private static <T> PaginatedResult<T> pageById(List<T> items, Function<T, String> idOf, Integer limit,
                                                   String position) {
        return page(items.stream().sorted(Comparator.comparing(idOf)).toList(), idOf, limit, position);
    }

    /** One page of {@code sorted}, whose position is the id of the last item of the page before. */
    private static <T> PaginatedResult<T> page(List<T> sorted, Function<T, String> idOf, Integer limit,
                                               String position) {
        int pageSize = resolvePageSize(limit);
        int start = 0;
        if (position != null) {
            while (start < sorted.size() && !position.equals(idOf.apply(sorted.get(start)))) {
                start++;
            }
            if (start == sorted.size()) {
                throw new AwsException("BadRequestException", "Invalid position parameter", 400);
            }
            start++;
        }
        int end = Math.min(start + pageSize, sorted.size());
        String nextPosition = end < sorted.size() ? idOf.apply(sorted.get(end - 1)) : null;
        return new PaginatedResult<>(List.copyOf(sorted.subList(start, end)), nextPosition);
    }

    public synchronized void deleteAuthorizer(String region, String apiId, String authorizerId) {
        Authorizer authorizer = getAuthorizer(region, apiId, authorizerId);
        firstUse(region, apiId, method -> authorizerId.equals(method.getAuthorizerId())).ifPresent(use -> {
            throw new AwsException("ConflictException", "Cannot delete authorizer '" + authorizer.getName()
                    + "', is referenced in method: " + use.method().getHttpMethod() + "/" + use.path(), 409);
        });
        authorizerStore.delete(authorizerKey(region, apiId, authorizerId));
    }

    public Authorizer updateAuthorizer(String region, String apiId, String authorizerId, List<Map<String, String>> patchOperations) {
        Authorizer authorizer = getAuthorizer(region, apiId, authorizerId);
        // The store hands back live objects, so every op is validated against pending values first and
        // only applied once the whole patch is known to be good.
        String newName = authorizer.getName();
        String newType = authorizer.getType();
        String newAuthorizerUri = authorizer.getAuthorizerUri();
        String newCredentials = authorizer.getAuthorizerCredentials();
        String newIdentitySource = authorizer.getIdentitySource();
        String newExpression = authorizer.getIdentityValidationExpression();
        String newAuthType = authorizer.getAuthType();
        String newTtl = authorizer.getAuthorizerResultTtlInSeconds();
        boolean identityOrTypePatched = false;
        List<String> newProviderArns = authorizer.getProviderARNs() == null
                ? null : new ArrayList<>(authorizer.getProviderARNs());
        if (patchOperations != null) {
        for (Map<String, String> op : patchOperations) {
            if (op == null) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            String path = op.get("path");
            String value = op.get("value");
            String opType = op.get("op");
            if ("/authorizerCredentials".equals(path)) {
                if (!"replace".equals(opType)) {
                    throw new AwsException("BadRequestException", "Invalid operation", 400);
                }
                newCredentials = value;
                continue;
            }
            // remove clears the identity source, the validation expression and the auth type, and takes
            // one pool ARN off the list.
            boolean clearable = "/identitySource".equals(path) || "/identityValidationExpression".equals(path)
                    || "/authType".equals(path);
            boolean providerArns = "/providerARNs".equals(path);
            boolean remove = "remove".equals(opType) && (clearable || providerArns);
            boolean add = "add".equals(opType) || ("replace".equals(opType) && !providerArns);
            if (!add && !remove) {
                throw new AwsException("BadRequestException", "Invalid operation", 400);
            }
            if (path == null || (value == null && !(remove && clearable))) {
                throw new AwsException("BadRequestException", "Missing path or value", 400);
            }
            if ("/name".equals(path)) {
                newName = value;
            } else if ("/type".equals(path)) {
                newType = validateAuthorizerType(value);
                identityOrTypePatched = true;
            } else if ("/authorizerUri".equals(path)) {
                newAuthorizerUri = value;
            } else if ("/identitySource".equals(path)) {
                newIdentitySource = remove ? null : value;
                identityOrTypePatched = true;
            } else if ("/identityValidationExpression".equals(path)) {
                newExpression = remove ? null : value;
            } else if ("/authType".equals(path)) {
                newAuthType = remove ? null : value;
            } else if (providerArns) {
                newProviderArns = newProviderArns == null ? new ArrayList<>() : newProviderArns;
                if (remove) {
                    newProviderArns.remove(value);
                } else if (!newProviderArns.contains(value)) {
                    newProviderArns.add(value);
                }
            } else if ("/authorizerResultTtlInSeconds".equals(path)) {
                // Validate before accepting: the store hands back live objects, and an unparseable TTL
                // would break serialisation on every later GetAuthorizer/GetAuthorizers.
                String ttl = value.trim();
                try {
                    Integer.parseInt(ttl);
                } catch (NumberFormatException e) {
                    throw new AwsException("BadRequestException",
                            "authorizerResultTtlInSeconds must be an integer", 400);
                }
                newTtl = ttl;
            } else {
                throw new AwsException("BadRequestException", "Unsupported path: " + path, 400);
            }
        }
        }
        validateAuthorizerIdentitySource(newType, newIdentitySource, newTtl, identityOrTypePatched);
        return writeAuthorizer(region, apiId, authorizer, newName, newType, newAuthorizerUri,
                newIdentitySource, newTtl, newProviderArns, newCredentials, newExpression, newAuthType);
    }

    /** The authorizer types AWS accepts; a missing type is left to the caller, as create always did. */
    private static String validateAuthorizerType(String type) {
        if (type != null && !List.of("TOKEN", "REQUEST", "COGNITO_USER_POOLS").contains(type)) {
            throw new AwsException("BadRequestException",
                    "Authorizer type must be TOKEN, REQUEST or COGNITO_USER_POOLS", 400);
        }
        return type;
    }

    /**
     * Writes back an authorizer exactly as a stack update's snapshot held it, a null URI included,
     * which a patch cannot express. For the stack rollback only.
     */
    public void restoreAuthorizer(String region, String apiId, Authorizer snapshot) {
        writeAuthorizer(region, apiId, getAuthorizer(region, apiId, snapshot.getId()), snapshot.getName(),
                snapshot.getType(), snapshot.getAuthorizerUri(), snapshot.getIdentitySource(),
                snapshot.getAuthorizerResultTtlInSeconds(),
                snapshot.getProviderARNs() == null ? null : new ArrayList<>(snapshot.getProviderARNs()),
                snapshot.getAuthorizerCredentials(), snapshot.getIdentityValidationExpression(),
                snapshot.getAuthType());
    }

    private Authorizer writeAuthorizer(String region, String apiId, Authorizer authorizer, String name,
                                       String type, String authorizerUri, String identitySource, String ttl,
                                       List<String> providerArns, String credentials, String expression,
                                       String authType) {
        authorizer.setName(name);
        authorizer.setType(type);
        authorizer.setAuthorizerUri(authorizerUri);
        authorizer.setIdentitySource(identitySource);
        authorizer.setAuthorizerResultTtlInSeconds(ttl);
        authorizer.setProviderARNs(providerArns);
        authorizer.setAuthorizerCredentials(credentials);
        authorizer.setIdentityValidationExpression(expression);
        authorizer.setAuthType(authType);
        authorizerStore.put(authorizerKey(region, apiId, authorizer.getId()), authorizer);
        return authorizer;
    }

    /**
     * Checks the identity source of an authorizer's final values: AWS requires it for REQUEST when
     * caching is on, and for TOKEN and COGNITO_USER_POOLS. Create does not enforce the second rule
     * yet, and a patch enforces it only when it has an op on {@code /identitySource} or {@code /type}
     * ({@code requiredForTokenAndCognito}), so an authorizer created without one can still be renamed.
     */
    private static void validateAuthorizerIdentitySource(String type, String identitySource, String ttl,
                                                         boolean requiredForTokenAndCognito) {
        if (requiredForTokenAndCognito && ("TOKEN".equals(type) || "COGNITO_USER_POOLS".equals(type))) {
            if (identitySource == null || identitySource.isBlank()) {
                throw new AwsException("BadRequestException",
                        "Identity source is required for a " + type + " authorizer", 400);
            }
            return;
        }
        if (!"REQUEST".equals(type)) {
            return;
        }
        int ttlSeconds;
        try {
            ttlSeconds = Integer.parseInt(ttl);
        } catch (NumberFormatException exception) {
            throw new AwsException("BadRequestException", "authorizerResultTtlInSeconds must be an integer", 400);
        }
        if (ttlSeconds > 0 && (identitySource == null || identitySource.isBlank())) {
            throw new AwsException("BadRequestException",
                    "Identity source is required for a REQUEST authorizer when caching is enabled", 400);
        }
    }

    // ──────────────────────────── API Keys ────────────────────────────

    public ApiKey createApiKey(String region, Map<String, Object> request) {
        String supplied = (String) request.get("value");
        String value = supplied == null || supplied.isBlank() ? null : supplied;
        apiKeyRefusal((String) request.get("name"), value)
                .ifPresent(refusal -> {
                    throw new AwsException("BadRequestException", refusal, 400);
                });
        synchronized (usagePlanLock) {
            if (value != null
                    && getApiKeys(region).stream().anyMatch(key -> value.equals(key.getValue()))) {
                throw new AwsException("ConflictException", "API Key already exists", 409);
            }
            return storeApiKey(region, request);
        }
    }

    private ApiKey storeApiKey(String region, Map<String, Object> request) {
        ApiKey apiKey = new ApiKey();
        apiKey.setName((String) request.get("name"));
        apiKey.setEnabled(Boolean.TRUE.equals(request.get("enabled")));
        apiKey.setCreatedDate(System.currentTimeMillis() / 1000L);
        apiKey.setLastUpdatedDate(apiKey.getCreatedDate());
        apiKey.setDescription((String) request.get("description"));
        apiKey.setCustomerId((String) request.get("customerId"));

        String suppliedValue = (String) request.get("value");
        String keyValue = (suppliedValue != null && !suppliedValue.isBlank())
                ? suppliedValue
                : UUID.randomUUID().toString().replace("-", "");
        boolean generateDistinctId = !Boolean.FALSE.equals(request.get("generateDistinctId"));
        apiKey.setId(generateDistinctId ? shortId(10) : keyValue);
        apiKey.setValue(keyValue);

        List<String> stageKeys = new ArrayList<>();
        if (request.get("stageKeys") instanceof List<?> rawStageKeys) {
            for (Object rawStageKey : rawStageKeys) {
                if (rawStageKey instanceof Map<?, ?> stageKey) {
                    Object restApiId = stageKey.get("restApiId");
                    Object stageName = stageKey.get("stageName");
                    if (restApiId != null && stageName != null) {
                        stageKeys.add(restApiId + "/" + stageName);
                    }
                }
            }
        }
        apiKey.setStageKeys(stageKeys);

        apiKey.setTags(requestTags(request));

        apiKeyStore.put(apiKeyGlobalKey(region, apiKey.getId()), apiKey);
        LOG.infov("Created API Key {0}", apiKey.getId());
        return apiKey;
    }

    /** Result of ImportApiKeys: the ids of the keys plus any non-fatal warnings raised for the CSV. */
    public record ImportApiKeysResult(List<String> ids, List<String> warnings) {}

    /** One record of an imported file. */
    private record ImportedApiKey(String name, String value, String description, boolean enabled) {}

    /**
     * Imports API keys from the AWS CSV format. AWS ships a TitleCase header
     * ({@code Name,Key,Description,Enabled,UsagePlanIds}); columns are addressed by name rather than
     * position, and {@code value} is accepted as an alias for {@code Key}. A key whose value is there already
     * is overwritten, not added a second time: the older one would stay usable however the file sets it. Of two
     * records with one value the later stands. A record AWS can't take is skipped with a warning, and
     * {@code failOnWarnings} refuses the call but keeps the keys it stored, as AWS does.
     */
    public ImportApiKeysResult importApiKeys(String region, String csv, boolean failOnWarnings) {
        List<String> warnings = new ArrayList<>();
        List<ImportedApiKey> imported = readApiKeys(csv, warnings);
        Set<String> ids = new LinkedHashSet<>();
        synchronized (usagePlanLock) {
            for (ImportedApiKey key : imported) {
                storeImportedApiKey(region, key).forEach(stored -> ids.add(stored.getId()));
            }
        }
        if (failOnWarnings && !warnings.isEmpty()) {
            throw new AwsException("BadRequestException",
                    "Warnings found during import:\n\t" + String.join("\n\t", warnings), 400);
        }
        return new ImportApiKeysResult(List.copyOf(ids), warnings);
    }

    private static List<ImportedApiKey> readApiKeys(String csv, List<String> warnings) {
        if (csv == null || csv.isEmpty()) {
            throw new AwsException("BadRequestException", "1 validation error detected: Value null at 'body' failed "
                    + "to satisfy constraint: Member must not be null", 400);
        }
        List<List<String>> rows = csvRows(csv);
        List<String> header = rows.get(0);
        Map<String, Integer> columns = new HashMap<>();
        for (int i = 0; i < header.size(); i++) {
            columns.putIfAbsent(header.get(i).trim().toLowerCase(Locale.ROOT), i);
        }
        int nameIndex = columns.getOrDefault("name", -1);
        int keyIndex = columns.containsKey("key") ? columns.get("key") : columns.getOrDefault("value", -1);
        if (keyIndex < 0 || nameIndex < 0) {
            throw new AwsException("BadRequestException",
                    "Missing required column '" + (keyIndex < 0 ? "Key" : "Name") + "' ", 400);
        }
        int descriptionIndex = columns.getOrDefault("description", -1);
        int enabledIndex = columns.getOrDefault("enabled", -1);

        Map<String, ImportedApiKey> imported = new LinkedHashMap<>();
        for (int i = 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.size() == 1 && row.get(0).isBlank()) {
                continue;
            }
            String name = csvCell(row, nameIndex);
            String value = csvCell(row, keyIndex);
            Optional<String> refusal = name.isEmpty() ? Optional.of("API Key name must be specified")
                    : apiKeyRefusal(name, value);
            if (refusal.isPresent()) {
                warnings.add("Skipped invalid record: " + i + ". " + refusal.get());
                continue;
            }
            String description = csvCell(row, descriptionIndex);
            String enabled = csvCell(row, enabledIndex);
            // Absent or blank Enabled means enabled, matching the AWS default.
            imported.put(value, new ImportedApiKey(name, value, description.isEmpty() ? null : description,
                    enabled.isEmpty() || Boolean.parseBoolean(enabled)));
        }
        return List.copyOf(imported.values());
    }

    private static List<List<String>> csvRows(String csv) {
        boolean text = csv.chars().noneMatch(c -> c < ' ' && c != '\n' && c != '\r' && c != '\t');
        try {
            if (text) {
                return ApiKeyCsvParser.parse(csv);
            }
        } catch (IllegalArgumentException unclosedQuote) {
            LOG.debugv("The imported API keys are no CSV: {0}", unclosedQuote.getMessage());
        }
        throw new AwsException("BadRequestException",
                "Invalid API Key import content specified for format: csv", 400);
    }

    /**
     * What AWS answers for a key's name or value it doesn't take, the same alone and in an imported file.
     *
     * @param value null for a key whose value is generated
     */
    private static Optional<String> apiKeyRefusal(String name, String value) {
        if (name != null && name.length() > 1024) {
            return Optional.of("Invalid API Key name, can be at most 1024 characters.");
        }
        if (value == null) {
            return Optional.empty();
        }
        if (value.length() < 20) {
            return Optional.of("API Key value should be at least 20 characters");
        }
        if (value.length() > 128) {
            return Optional.of("API Key value exceeds maximum size of 128 characters");
        }
        return value.equals(value.strip()) ? Optional.empty()
                : Optional.of("Invalid API Key value specified. Must not have leading or trailing space.");
    }

    /** The keys that have the record's value now: the new one, or each one that had it. Under the plan lock. */
    private List<ApiKey> storeImportedApiKey(String region, ImportedApiKey imported) {
        List<ApiKey> standing = getApiKeys(region).stream()
                .filter(key -> imported.value().equals(key.getValue())).toList();
        if (standing.isEmpty()) {
            Map<String, Object> request = new HashMap<>();
            request.put("name", imported.name());
            request.put("value", imported.value());
            request.put("enabled", imported.enabled());
            // The CSV Key column is the key VALUE; AWS generates a separate id for the key itself.
            request.put("generateDistinctId", true);
            request.put("description", imported.description());
            return List.of(storeApiKey(region, request));
        }
        for (ApiKey key : standing) {
            key.setName(imported.name());
            key.setDescription(imported.description());
            key.setEnabled(imported.enabled());
            key.setLastUpdatedDate(System.currentTimeMillis() / 1000L);
            apiKeyStore.put(apiKeyGlobalKey(region, key.getId()), key);
        }
        return standing;
    }

    /** Reads one CSV cell by column index, tolerating rows shorter than the header. */
    private static String csvCell(List<String> row, int index) {
        if (index < 0 || index >= row.size()) {
            return "";
        }
        String value = row.get(index);
        return value == null ? "" : value.trim();
    }

    public ApiKey getApiKey(String region, String apiKeyId) {
        return findApiKey(region, apiKeyId)
                .orElseThrow(() -> new AwsException("NotFoundException", "Invalid API Key identifier specified", 404));
    }

    /**
     * Non-throwing key lookup for callers on the data plane, which must treat a missing key as
     * "not authenticated" rather than surface a management-plane 404.
     */
    public Optional<ApiKey> findApiKey(String region, String apiKeyId) {
        return apiKeyStore.get(apiKeyGlobalKey(region, apiKeyId));
    }

    public List<ApiKey> getApiKeys(String region) {
        String prefix = region + "::";
        return apiKeyStore.scan(k -> k.startsWith(prefix));
    }

    /**
     * One {@code GetApiKeys} page. {@code name} keeps the keys whose name starts with it and
     * {@code customerId} the keys of that customer; the filtered keys are then paged.
     */
    public PaginatedResult<ApiKey> getApiKeyPage(String region, String name, String customerId, Integer limit,
                                                 String position) {
        List<ApiKey> keys = getApiKeys(region).stream()
                .filter(key -> name == null || name.isEmpty()
                        || (key.getName() != null && key.getName().startsWith(name)))
                .filter(key -> customerId == null || customerId.isEmpty() || customerId.equals(key.getCustomerId()))
                .toList();
        return pageById(keys, ApiKey::getId, limit, position);
    }

    /**
     * Deleting a key detaches it from every usage plan, matching AWS. Usage plan keys hold their own
     * copy of the key value, so leaving the associations behind would keep a deleted key working as a
     * credential on the data plane and keep it listed by GetUsagePlanKeys. Under the plan lock, so
     * CreateUsagePlanKey cannot attach the key after the sweep.
     */
    public void deleteApiKey(String region, String apiKeyId) {
        synchronized (usagePlanLock) {
            getApiKey(region, apiKeyId);
            for (UsagePlan plan : getUsagePlans(region)) {
                usagePlanKeyStore.delete(usagePlanKeyPathKey(region, plan.getId(), apiKeyId));
            }
            forgetUsage(meterKey -> meterKey.startsWith(region + "::") && meterKey.endsWith("::" + apiKeyId));
            apiKeyStore.delete(apiKeyGlobalKey(region, apiKeyId));
        }
    }

    /**
     * Applies the patch operations AWS's Patch Operations page lists for UpdateApiKey and Floci keeps:
     * {@code replace} of {@code /name}, {@code /description}, {@code /enabled} and {@code /customerId},
     * and {@code add} or {@code remove} of {@code /stages} with the value {@code restApiId/stageName}.
     * An add of a stage the key has, or a remove of one it lacks, changes nothing. The stages are not
     * checked for existence, as CreateApiKey does not check them.
     */
    public ApiKey updateApiKey(String region, String apiKeyId, List<Map<String, String>> patchOperations) {
        ApiKey key = getApiKey(region, apiKeyId);
        if (patchOperations != null) {
            for (Map<String, String> op : patchOperations) {
                if ("/stages".equals(op.get("path"))
                        && ("add".equals(op.get("op")) || "remove".equals(op.get("op")))) {
                    patchStages(key, op.get("op"), op.get("value"));
                    continue;
                }
                if (!"replace".equals(op.get("op"))) { continue; }
                switch (op.getOrDefault("path", "")) {
                    case "/name"        -> key.setName(op.get("value"));
                    case "/description" -> key.setDescription(op.get("value"));
                    case "/enabled"     -> key.setEnabled(Boolean.parseBoolean(op.get("value")));
                    case "/customerId"  -> key.setCustomerId(op.get("value"));
                }
            }
        }
        key.setLastUpdatedDate(System.currentTimeMillis() / 1000L);
        apiKeyStore.put(apiKeyGlobalKey(region, apiKeyId), key);
        return key;
    }

    private static void patchStages(ApiKey key, String op, String stage) {
        if (stage == null || !stage.matches("[^/]+/[^/]+")) {
            throw new AwsException("BadRequestException",
                    "Invalid stage key " + stage + ": the value of a /stages patch is restApiId/stageName", 400);
        }
        // The key is the stored object, so the list changes on a copy and replaces the old one whole.
        List<String> stages = new ArrayList<>(key.getStageKeys());
        if ("add".equals(op)) {
            if (!stages.contains(stage)) {
                stages.add(stage);
            }
        } else {
            stages.remove(stage);
        }
        key.setStageKeys(stages);
    }

    /**
     * Replaces an API key's tags wholesale. CloudFormation drives a resource's tags to the
     * template's desired state on update, so a dropped key has to disappear, which the additive
     * TagResource shape cannot express.
     */
    public ApiKey replaceApiKeyTags(String region, String apiKeyId, Map<String, String> tags) {
        ApiKey key = getApiKey(region, apiKeyId);
        // A reserved tag is an id override and only means something at create time, so adding or
        // changing one here is refused. One the key already carries from its creation may stay, or
        // a template that pins an id could never change any other tag afterwards.
        Map<String, String> changed = new HashMap<>();
        tags.forEach((tagKey, value) -> {
            if (!Objects.equals(value, key.getTags().get(tagKey))) {
                changed.put(tagKey, value);
            }
        });
        ReservedTags.rejectApiGatewayReservedTagsOnUpdate(changed);
        return storeApiKeyTags(region, key, tags);
    }

    /**
     * Sets an API key's tags to exactly the given ones, reserved tags included. It is for putting
     * back the tags a key had before a failed stack update, which may include a reserved tag the
     * key was created with and the update removed, so it skips the reserved-tag check.
     */
    public ApiKey restoreApiKeyTags(String region, String apiKeyId, Map<String, String> tags) {
        return storeApiKeyTags(region, getApiKey(region, apiKeyId), tags);
    }

    private ApiKey storeApiKeyTags(String region, ApiKey key, Map<String, String> tags) {
        key.setTags(new HashMap<>(tags));
        key.setLastUpdatedDate(System.currentTimeMillis() / 1000L);
        apiKeyStore.put(apiKeyGlobalKey(region, key.getId()), key);
        return key;
    }

    public void tagApiKey(String region, String apiKeyId, Map<String, String> tags) {
        Map<String, String> merged = new HashMap<>(getApiKey(region, apiKeyId).getTags());
        merged.putAll(tags);
        replaceApiKeyTags(region, apiKeyId, merged);
    }

    public void untagApiKey(String region, String apiKeyId, List<String> tagKeys) {
        Map<String, String> remaining = new HashMap<>(getApiKey(region, apiKeyId).getTags());
        tagKeys.forEach(remaining::remove);
        replaceApiKeyTags(region, apiKeyId, remaining);
    }

    // ──────────────────────────── Usage Plans ────────────────────────────

    public UsagePlan createUsagePlan(String region, Map<String, Object> request) {
        // CreateUsagePlan's input model reports every violation in one message, the period's before the name's.
        List<String> violations = new ArrayList<>();
        String periodViolation = UsagePlanLimits.periodViolation(request);
        if (periodViolation != null) {
            violations.add(periodViolation);
        }
        if (request.get("name") == null) {
            violations.add(SmithyValidationErrors.notNull("createUsagePlanInput.name"));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        if (String.valueOf(request.get("name")).isEmpty()) {
            throw new AwsException("BadRequestException", "Usage Plan name must be specified", 400);
        }
        UsagePlan.Limits limits = UsagePlanLimits.fromRequest(request);
        Map<String, String> tags = requestTags(request);

        String customId = ReservedTags.extractOverrideApiId(tags);
        String planId = customId != null ? customId : shortId(10);

        UsagePlan plan = new UsagePlan();
        plan.setId(planId);
        plan.setName((String) request.get("name"));
        plan.setDescription((String) request.get("description"));
        plan.setTags(ReservedTags.stripApiGatewayReservedTags(tags));
        plan.applyLimits(limits);

        usagePlanStore.put(usagePlanKey(region, plan.getId()), plan);
        LOG.infov("Created Usage Plan {0}", plan.getId());
        return plan;
    }

    public UsagePlan getUsagePlan(String region, String usagePlanId) {
        return usagePlanStore.get(usagePlanKey(region, usagePlanId))
                .orElseThrow(() -> ApiGatewayErrors.usagePlanNotFound());
    }

    /** Reads the stored plan under the lock patches hold, so the reader sees one revision of it. */
    public <T> T readUsagePlan(String region, String usagePlanId, Function<UsagePlan, T> reader) {
        synchronized (usagePlanLock) {
            return reader.apply(getUsagePlan(region, usagePlanId));
        }
    }

    public UsagePlan updateUsagePlan(String region, String usagePlanId, List<Map<String, String>> patchOperations) {
        synchronized (usagePlanLock) {
            UsagePlan plan = getUsagePlan(region, usagePlanId);
            // The store hands back live objects, so every op is validated against pending values first and
            // the plan only changes once the whole patch is known to be good.
            String newName = plan.getName();
            String newDescription = plan.getDescription();
            UsagePlanLimits.Patch limits = new UsagePlanLimits.Patch(plan);
            if (patchOperations != null) {
                for (Map<String, String> op : patchOperations) {
                    if (op == null) {
                        throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                    }
                    String opType = op.get("op");
                    String path = op.get("path");
                    String value = op.get("value");
                    UsagePlanLimits.requirePatchOp(opType);
                    if (path == null) {
                        throw new AwsException("BadRequestException", "Missing path or value", 400);
                    }
                    // A remove of /throttle, /quota or a stage throttle carries no value, so only the name
                    // and description ops below insist on one.
                    if (limits.apply(opType, path, value)) {
                        continue;
                    }
                    // API Gateway allows /productCode on add, remove and replace; Floci has no product codes to set.
                    if ("/productCode".equals(path)) {
                        throw new AwsException("BadRequestException", "Usage plan product codes are not supported", 400);
                    }
                    // API Gateway takes /name and /description through replace only.
                    if (!"replace".equals(opType) || (!"/name".equals(path) && !"/description".equals(path))) {
                        throw UsagePlanLimits.invalidPatchPath(opType, path);
                    }
                    if (value == null) {
                        throw new AwsException("BadRequestException",
                                "/name".equals(path) ? "Usage Plan name must be specified" : "Missing path or value", 400);
                    }
                    if ("/name".equals(path)) {
                        newName = value;
                    } else {
                        newDescription = value;
                    }
                }
            }
            UsagePlan.Limits newLimits = limits.result();
            plan.setName(newName);
            plan.setDescription(newDescription);
            plan.applyLimits(newLimits);
            usagePlanStore.put(usagePlanKey(region, usagePlanId), plan);
            return plan;
        }
    }

    public List<UsagePlan> getUsagePlans(String region) {
        String prefix = region + "::";
        return usagePlanStore.scan(k -> k.startsWith(prefix));
    }

    /**
     * {@code GetUsagePlans} with its {@code keyId} filter, measured on API Gateway: only the plans
     * the key is added to, an empty list for a key in no plan or no key at all, and every plan for a
     * blank {@code keyId}.
     */
    public List<UsagePlan> getUsagePlans(String region, String keyId) {
        List<UsagePlan> plans = getUsagePlans(region);
        if (keyId == null || keyId.isBlank()) {
            return plans;
        }
        return plans.stream()
                .filter(plan -> usagePlanKeyStore.get(usagePlanKeyPathKey(region, plan.getId(), keyId)).isPresent())
                .toList();
    }

    /**
     * One {@code GetUsagePlans} page: the {@code keyId}-filtered plans, paged by {@code limit} and
     * {@code position} like the other API Gateway collections.
     */
    public PaginatedResult<UsagePlan> getUsagePlanPage(String region, String keyId, Integer limit,
                                                       String position) {
        return pageById(getUsagePlans(region, keyId), UsagePlan::getId, limit, position);
    }

    /** Its key associations go with it, or a plan recreated with its id would inherit the old keys. */
    public void deleteUsagePlan(String region, String usagePlanId) {
        synchronized (usagePlanLock) {
            getUsagePlan(region, usagePlanId);
            usagePlanStore.delete(usagePlanKey(region, usagePlanId));
            String prefix = region + "::" + usagePlanId + "::";
            usagePlanKeyStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(usagePlanKeyStore::delete);
            forgetUsage(meterKey -> meterKey.startsWith(prefix));
        }
    }

    /**
     * Replaces a usage plan's tags wholesale. CloudFormation drives a resource's tags to the
     * template's desired state on update, so a dropped key has to disappear, which the additive
     * TagResource shape cannot express.
     */
    public UsagePlan replaceUsagePlanTags(String region, String usagePlanId, Map<String, String> tags) {
        UsagePlan plan = getUsagePlan(region, usagePlanId);
        // createUsagePlan consumes the reserved id-override tags and strips them, so a template that
        // pinned the id still carries them on every update. They are stripped here the same way
        // rather than refused, or a pinned plan could never change an ordinary tag again.
        plan.setTags(ReservedTags.stripApiGatewayReservedTags(tags));
        usagePlanStore.put(usagePlanKey(region, usagePlanId), plan);
        return plan;
    }

    /**
     * Replaces a usage plan's stages, throttle and quota wholesale. CloudFormation drives them to the
     * template's desired state on update, as it does tags, so a stage the template dropped has to go.
     */
    public UsagePlan replaceUsagePlanLimits(String region, String usagePlanId, UsagePlan.Limits limits) {
        synchronized (usagePlanLock) {
            UsagePlan plan = getUsagePlan(region, usagePlanId);
            plan.applyLimits(limits);
            usagePlanStore.put(usagePlanKey(region, usagePlanId), plan);
            return plan;
        }
    }

    /**
     * Sets a usage plan's name, description, stages, throttle and quota to exactly the given
     * values, a null description included, which no patch can set. It is for putting back the plan
     * as it was before a failed CloudFormation update changed it.
     */
    public UsagePlan restoreUsagePlan(String region, String usagePlanId, String name, String description,
                                      UsagePlan.Limits limits) {
        synchronized (usagePlanLock) {
            UsagePlan plan = getUsagePlan(region, usagePlanId);
            plan.setName(name);
            plan.setDescription(description);
            plan.applyLimits(limits);
            usagePlanStore.put(usagePlanKey(region, usagePlanId), plan);
            return plan;
        }
    }

    public void tagUsagePlan(String region, String usagePlanId, Map<String, String> tags) {
        ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags);
        Map<String, String> merged = new HashMap<>(getUsagePlan(region, usagePlanId).getTags());
        merged.putAll(tags);
        replaceUsagePlanTags(region, usagePlanId, merged);
    }

    public void untagUsagePlan(String region, String usagePlanId, List<String> tagKeys) {
        Map<String, String> remaining = new HashMap<>(getUsagePlan(region, usagePlanId).getTags());
        tagKeys.forEach(remaining::remove);
        replaceUsagePlanTags(region, usagePlanId, remaining);
    }

    // ──────────────────────────── Usage Plan Keys ────────────────────────────

    /** Under the plan lock, so a key cannot be written after DeleteUsagePlan or DeleteApiKey swept it. */
    public UsagePlanKey createUsagePlanKey(String region, String usagePlanId, Map<String, Object> request) {
        synchronized (usagePlanLock) {
            getUsagePlan(region, usagePlanId);
            String keyId = (String) request.get("keyId");
            String keyType = (String) request.get("keyType");

            ApiKey apiKey = getApiKey(region, keyId);
            String key = usagePlanKeyPathKey(region, usagePlanId, keyId);
            if (usagePlanKeyStore.get(key).isPresent()) {
                throw new AwsException("ConflictException", "API Key is already subscribed to Usage Plan", 409);
            }

            UsagePlanKey usagePlanKey = new UsagePlanKey();
            usagePlanKey.setId(apiKey.getId());
            usagePlanKey.setName(apiKey.getName());
            usagePlanKey.setType(keyType);
            usagePlanKey.setValue(apiKey.getValue());

            usagePlanKeyStore.put(key, usagePlanKey);
            LOG.infov("Created Usage Plan Key {0} for Usage Plan {1}", keyId, usagePlanId);
            return usagePlanKey;
        }
    }

    public UsagePlanKey getUsagePlanKey(String region, String usagePlanId, String keyId) {
        return usagePlanKeyStore.get(usagePlanKeyPathKey(region, usagePlanId, keyId))
                // The unknown key is what AWS names when there is no such API key; a real key the plan
                // does not hold is reported against the plan.
                .orElseThrow(() -> findApiKey(region, keyId).isEmpty()
                        ? ApiGatewayErrors.notFound("API Key") : ApiGatewayErrors.usagePlanNotFound());
    }

    /**
     * Builds a {@code GetUsage} report for a usage plan.
     *
     * <p>Shape measured against real API Gateway: the envelope carries {@code usagePlanId},
     * {@code startDate}, {@code endDate} and an {@code items} map of API key id to one
     * {@code [used, remaining]} pair per day of the inclusive range. {@code position} is absent
     * when there is no further page, which is what stops a caller's pagination loop.
     *
     * <p>{@code used} is what {@link #meterApiKeyCall} admitted that day and {@code remaining} the
     * quota limit minus the use from the start of that day's quota period through the day, so a day
     * nothing was called on still reports the limit left. A plan without a quota reports
     * {@code [0, 0]}, as AWS does.
     */
    public UsageReport getUsage(String region, String usagePlanId, String startDate, String endDate,
                                String keyId, Integer limit, String position) {
        // Resolving the plan first gives the same NotFoundException an unknown id gets on AWS.
        UsagePlan.Quota quota = getUsagePlan(region, usagePlanId).getQuota();

        LocalDate start = parseUsageDate(startDate, "startDate");
        LocalDate end = parseUsageDate(endDate, "endDate");
        if (end.isBefore(start)) {
            throw new AwsException("BadRequestException", "Usage end date must be after start date", 400);
        }
        int pageSize = resolvePageSize(limit);

        List<UsagePlanKey> keys = getUsagePlanKeys(region, usagePlanId).stream()
                .filter(key -> keyId == null || keyId.isBlank() || keyId.equals(key.getId()))
                .sorted(Comparator.comparing(UsagePlanKey::getId))
                .toList();

        // The page token is the last key id already returned, so a page resumes after it rather
        // than at a positional offset a concurrent key attachment could shift. Measured: an
        // unrecognised token is a BadRequestException, not an empty page. An empty or blank one
        // is refused the same way, as on the collections paged by pageById.
        int from = 0;
        if (position != null) {
            int previous = -1;
            for (int i = 0; i < keys.size(); i++) {
                if (position.equals(keys.get(i).getId())) {
                    previous = i;
                    break;
                }
            }
            if (previous < 0) {
                throw new AwsException("BadRequestException", "Invalid position parameter", 400);
            }
            from = previous + 1;
        }

        List<UsagePlanKey> page = keys.subList(Math.min(from, keys.size()),
                Math.min(from + pageSize, keys.size()));
        boolean more = from + pageSize < keys.size();

        Map<String, List<long[]>> items = new LinkedHashMap<>();
        // Under the metering lock, so a pair never mixes counts from before and after a call.
        synchronized (usageLock) {
            for (UsagePlanKey key : page) {
                items.put(key.getId(), quota == null
                        ? start.datesUntil(end.plusDays(1)).map(day -> new long[] {0L, 0L}).toList()
                        : usagePerDay(usagePlanKeyPathKey(region, usagePlanId, key.getId()), start, end, quota));
            }
        }
        // A token only when another page exists; its absence is what ends a caller's loop.
        String next = more && !page.isEmpty() ? page.get(page.size() - 1).getId() : null;
        return new UsageReport(usagePlanId, start.toString(), end.toString(), items, next);
    }

    /** One pass from the start of {@code start}'s quota period, carrying the period's use from day to day. */
    private List<long[]> usagePerDay(String meterKey, LocalDate start, LocalDate end, UsagePlan.Quota quota) {
        List<long[]> perDay = new ArrayList<>();
        long periodUsed = 0L;
        for (LocalDate day = quotaPeriodStart(start, quota); !day.isAfter(end); day = day.plusDays(1)) {
            long used = usageStore.get(meterKey + "::" + day).orElse(0L);
            periodUsed = (quotaPeriodStart(day, quota).equals(day) ? 0L : periodUsed) + used;
            if (!day.isBefore(start)) {
                perDay.add(new long[] {used, Math.max(0L, quota.limit() - periodUsed)});
            }
        }
        return perDay;
    }

    /**
     * Resolves the effective page size of a paged list call ({@code GetUsage}, {@code GetAuthorizers},
     * {@code GetDocumentationParts}), which is not the same thing as accepting the request.
     *
     * <p>Request acceptance and response page size are separate. The probe below was made against
     * {@code GetUsage} on real API Gateway:
     * every {@code limit} from 500 up to {@link Integer#MAX_VALUE} is accepted without error, so
     * none is rejected here either. What that probe does <em>not</em> establish is that the service
     * ever returns more than 500 entries in one page, and the documented contract says 500 is the
     * maximum number of results per page. The effective page is therefore capped at 500 until a
     * real result with more than 500 keys shows otherwise.
     *
     * <p>The lower bound is a deliberate divergence: real API Gateway answers {@code limit=0} and
     * {@code limit=-1} with an {@code InternalFailure}, which is a fault rather than a contract, so
     * a page size below one is rejected as a bad request instead of reproducing a 500.
     */
    static int resolvePageSize(Integer limit) {
        if (limit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (limit < 1) {
            throw new AwsException("BadRequestException", "Invalid limit parameter", 400);
        }
        return Math.min(limit, MAX_PAGE_SIZE);
    }

    /**
     * One {@code GetUsage} report: {@code items} maps an API key id to its per-day pairs, and
     * {@code position} is the continuation token, absent on the terminal page.
     */
    public record UsageReport(String usagePlanId, String startDate, String endDate,
                              Map<String, List<long[]>> items, String position) {}

    private static LocalDate parseUsageDate(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new AwsException("BadRequestException", field + " is required", 400);
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new AwsException("BadRequestException", field + " must be a date of the form YYYY-MM-DD", 400);
        }
    }

    /**
     * Meters one execute-api call made with a key of a usage plan, as measured on a REST API in
     * eu-west-1: the plan's throttle refuses it first, then its quota, and only an admitted call
     * counts. Nothing is counted for a plan without a quota, which AWS reports as {@code [0, 0]}.
     *
     * @return the gateway response refusing the call, or null when it is admitted
     */
    public GatewayResponseType meterApiKeyCall(String region, String usagePlanId, String keyId) {
        synchronized (usageLock) {
            UsagePlan plan = usagePlanStore.get(usagePlanKey(region, usagePlanId)).orElse(null);
            String meterKey = usagePlanKeyPathKey(region, usagePlanId, keyId);
            // Rechecked here because deletion detaches the key before forgetUsage takes this lock.
            if (plan == null || usagePlanKeyStore.get(meterKey).isEmpty()) {
                return null;
            }
            // One snapshot, as an update can replace the throttle and quota while this call runs.
            UsagePlan.Limits limits = plan.limits();
            Instant now = clock.instant();
            if (limits.throttle() != null && !takeToken(meterKey, limits.throttle(), now)) {
                return GatewayResponseType.THROTTLED;
            }
            UsagePlan.Quota quota = limits.quota();
            if (quota == null) {
                return null;
            }
            LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
            if (usedBetween(meterKey, quotaPeriodStart(today, quota), today) >= quota.limit()) {
                return GatewayResponseType.QUOTA_EXCEEDED;
            }
            usageStore.put(meterKey + "::" + today, usedBetween(meterKey, today, today) + 1);
            return null;
        }
    }

    /**
     * A token bucket holding up to {@code burstLimit} calls, starting full and refilled at
     * {@code rateLimit} a second: measured, burst 0 throttles every call and rate 0 never refills.
     * ponytail: per-method throttles of the plan's stages are not enforced.
     */
    private boolean takeToken(String meterKey, UsagePlan.Throttle throttle, Instant now) {
        // The usage store is account-scoped by its backend; the buckets are not, so the key carries it.
        String bucketKey = regionResolver.getAccountId() + "::" + meterKey;
        TokenBucket bucket = throttleBuckets.get(bucketKey);
        double tokens = bucket == null ? throttle.burstLimit() : Math.min(throttle.burstLimit(), bucket.tokens()
                + throttle.rateLimit() * Math.max(0L, Duration.between(bucket.refilledAt(), now).toNanos()) / 1e9);
        boolean admitted = tokens >= 1;
        // Never rewound, so a clock stepping back and forth cannot refill the bucket twice.
        Instant refilledAt = bucket == null || now.isAfter(bucket.refilledAt()) ? now : bucket.refilledAt();
        throttleBuckets.put(bucketKey, new TokenBucket(admitted ? tokens - 1 : tokens, refilledAt));
        return admitted;
    }

    private record TokenBucket(double tokens, Instant refilledAt) {}

    /**
     * Drops, in one pass, the counts and buckets of each meter key ({@code region::plan::key}) matched,
     * so a plan or key recreated with its id starts unused.
     */
    private void forgetUsage(Predicate<String> meterKey) {
        synchronized (usageLock) {
            usageStore.keys().stream().filter(k -> meterKey.test(k.substring(0, k.lastIndexOf("::"))))
                    .forEach(usageStore::delete);
            String accountPrefix = regionResolver.getAccountId() + "::";
            throttleBuckets.keySet().removeIf(k -> k.startsWith(accountPrefix)
                    && meterKey.test(k.substring(accountPrefix.length())));
        }
    }

    /** Storage is wiped before this runs; the in-memory token buckets go with it. */
    @Override
    public void clear() {
        synchronized (usageLock) {
            throttleBuckets.clear();
        }
        responseCache.clear();
    }

    /**
     * Forgets the account's throttle buckets and cached stage responses, in every Region. A new account with
     * the same id starts with full buckets and empty caches. Usage counts and the APIs themselves are stored
     * records and go with the account's storage.
     */
    @Override
    public void purgeAccount(String accountId) {
        String accountPrefix = accountId + "::";
        synchronized (usageLock) {
            throttleBuckets.keySet().removeIf(k -> k.startsWith(accountPrefix));
        }
        responseCache.dropAccount(accountId);
    }

    private long usedBetween(String meterKey, LocalDate from, LocalDate to) {
        return from.datesUntil(to.plusDays(1))
                .mapToLong(day -> usageStore.get(meterKey + "::" + day).orElse(0L))
                .sum();
    }

    /**
     * The first UTC day of the quota period holding {@code day}. Measured, the offset does not
     * subtract requests as documented, and AWS bounds it below the days of the period (WEEK 0-6,
     * MONTH 0-27), so it is read as the days the period starts after Sunday or the 1st.
     * ponytail: that anchor is inferred, as a period boundary cannot be measured within a day.
     */
    static LocalDate quotaPeriodStart(LocalDate day, UsagePlan.Quota quota) {
        return switch (quota.period()) {
            case "WEEK" -> {
                LocalDate start = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
                        .plusDays(quota.offset());
                yield start.isAfter(day) ? start.minusWeeks(1) : start;
            }
            case "MONTH" -> {
                LocalDate start = day.withDayOfMonth(1).plusDays(quota.offset());
                yield start.isAfter(day) ? day.minusMonths(1).withDayOfMonth(1).plusDays(quota.offset()) : start;
            }
            default -> day;
        };
    }

    public List<UsagePlanKey> getUsagePlanKeys(String region, String usagePlanId) {
        String prefix = region + "::" + usagePlanId + "::";
        return usagePlanKeyStore.scan(k -> k.startsWith(prefix));
    }

    /**
     * Resolves the API key id and value for a request by matching the key value it carries (the
     * {@code x-api-key} header, or a Lambda authorizer's {@code usageIdentifierKey}) against usage
     * plan keys linked to this (apiId, stageName) pair, of a REST or a WebSocket API.
     *
     * <p>Empty when the value is missing or does not match any enabled key linked to this
     * (apiId, stage) through a usage plan.
     */
    public Optional<ResolvedApiKey> resolveApiKey(String region, String apiId, String stageName, String keyValue) {
        if (keyValue == null || keyValue.isBlank()) {
            return Optional.empty();
        }
        // Find all usage plans that include this (apiId, stage) pair
        for (UsagePlan plan : getUsagePlans(region)) {
            boolean planCoversStage = plan.getApiStages().stream()
                    .anyMatch(s -> apiId.equals(s.apiId()) && stageName.equals(s.stage()));
            if (!planCoversStage) {
                continue;
            }
            // Check if any key in this plan matches the header value. The usage plan key holds a copy
            // of the value, so the key itself must still exist and be enabled for the match to count.
            for (UsagePlanKey planKey : getUsagePlanKeys(region, plan.getId())) {
                if (keyValue.equals(planKey.getValue())
                        && findApiKey(region, planKey.getId()).filter(ApiKey::isEnabled).isPresent()) {
                    return Optional.of(new ResolvedApiKey(planKey.getId(), planKey.getValue(), plan.getId()));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The id and value of an API key matched to a request via a usage plan. A REQUEST authorizer
     * resolves {@code GetApiKey} by id (event.requestContext.identity.apiKeyId), while the key
     * value is carried separately under identity.apiKey. The usage plan is the one metering the call.
     */
    public record ResolvedApiKey(String id, String value, String usagePlanId) {}

    public PaginatedResult<UsagePlanKey> getUsagePlanKeyPage(String region, String usagePlanId, Integer limit,
                                                             String position) {
        return pageById(getUsagePlanKeys(region, usagePlanId), UsagePlanKey::getId, limit, position);
    }

    public void deleteUsagePlanKey(String region, String usagePlanId, String keyId) {
        getUsagePlanKey(region, usagePlanId, keyId);
        usagePlanKeyStore.delete(usagePlanKeyPathKey(region, usagePlanId, keyId));
    }


    // ──────────────────────────── Gateway Responses ────────────────────────────

    private static final String GATEWAY_STATUS_CODE_PATTERN = "[1-5]\\d\\d";
    private static final String GATEWAY_RESPONSE_HEADER_PREFIX = "gatewayresponse.header.";
    private static final List<String> GATEWAY_RESPONSE_PARAMETER_SOURCES = List.of(
            "method.request.header.", "method.request.querystring.", "method.request.path.",
            "method.request.multivalueheader.", "method.request.multivaluequerystring.",
            "context.", "stageVariables.");

    /**
     * {@code PutGatewayResponse}: an upsert keyed by response type. A {@code statusCode} left out
     * is stored as null, so the type's own default keeps applying on the execute plane and is what
     * {@code GetGatewayResponse} reports, exactly as AWS does.
     */
    public GatewayResponse putGatewayResponse(String region, String apiId, String responseType,
                                              Map<String, Object> request) {
        getRestApi(region, apiId);
        GatewayResponseType type = requireGatewayResponseType(responseType);
        Map<String, Object> body = request != null ? request : Map.of();

        GatewayResponse response = new GatewayResponse();
        response.setResponseType(type.name());
        response.setStatusCode(putGatewayResponseStatusCode(body.get("statusCode")));
        response.setResponseParameters(validatedGatewayResponseParameters(stringMap(body.get("responseParameters"))));
        response.setResponseTemplates(stringMap(body.get("responseTemplates")));
        response.setDefaultResponse(false);

        gatewayResponseStore.put(gatewayResponseKey(region, apiId, type), response);
        LOG.infov("Put gateway response {0} for API {1}", type, apiId);
        return response.copy();
    }

    /** The customised response, or the AWS default (flagged {@code defaultResponse}) when there is none. */
    public GatewayResponse getGatewayResponse(String region, String apiId, String responseType) {
        getRestApi(region, apiId);
        GatewayResponseType type = requireGatewayResponseType(responseType);
        return gatewayResponseStore.get(gatewayResponseKey(region, apiId, type))
                .map(GatewayResponse::copy)
                .orElseGet(() -> GatewayResponse.defaultFor(type));
    }

    /** Every type, as AWS lists them: customised ones as stored, the rest as their defaults. */
    public List<GatewayResponse> getGatewayResponses(String region, String apiId) {
        getRestApi(region, apiId);
        List<GatewayResponse> responses = new ArrayList<>();
        for (GatewayResponseType type : GatewayResponseType.values()) {
            responses.add(gatewayResponseStore.get(gatewayResponseKey(region, apiId, type))
                    .map(GatewayResponse::copy)
                    .orElseGet(() -> GatewayResponse.defaultFor(type)));
        }
        return responses;
    }

    /** Removes the customisation so the type falls back to its default. */
    public void deleteGatewayResponse(String region, String apiId, String responseType) {
        getRestApi(region, apiId);
        GatewayResponseType type = requireGatewayResponseType(responseType);
        String key = gatewayResponseKey(region, apiId, type);
        if (gatewayResponseStore.get(key).isEmpty()) {
            throw new AwsException("NotFoundException", "Gateway response type not defined on api", 404);
        }
        gatewayResponseStore.delete(key);
    }

    /**
     * {@code UpdateGatewayResponse}. Paths are {@code /statusCode},
     * {@code /responseParameters/<name>} and {@code /responseTemplates/<content-type>}, the latter
     * with JSON-pointer escaping ({@code application~1json}). Patching a type that has no
     * customisation yet starts from its default, as on AWS.
     */
    public GatewayResponse updateGatewayResponse(String region, String apiId, String responseType,
                                                 List<Map<String, String>> patchOperations) {
        getRestApi(region, apiId);
        GatewayResponseType type = requireGatewayResponseType(responseType);
        if (patchOperations == null) {
            throw new AwsException("BadRequestException", "Invalid patch operation", 400);
        }
        String key = gatewayResponseKey(region, apiId, type);
        GatewayResponse updated = gatewayResponseStore.get(key)
                .map(GatewayResponse::copy)
                .orElseGet(() -> GatewayResponse.defaultFor(type));

        for (Map<String, String> operation : patchOperations) {
            if (operation == null) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            String op = operation.get("op");
            String path = operation.get("path");
            String value = operation.get("value");
            if (op == null || path == null) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            boolean remove = "remove".equals(op);
            if (!remove && !"add".equals(op) && !"replace".equals(op)) {
                throw new AwsException("BadRequestException",
                        "Invalid patch operation '" + op + "'. Must be one of: add, remove, replace", 400);
            }
            if (!remove && value == null) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }

            if ("/statusCode".equals(path)) {
                updated.setStatusCode(remove ? null : validatedGatewayStatusCode(value));
            } else if (path.startsWith("/responseParameters/")) {
                String name = unescapeJsonPointer(path.substring("/responseParameters/".length()));
                if (remove) {
                    updated.getResponseParameters().remove(name);
                } else {
                    validatedGatewayResponseParameters(Map.of(name, value));
                    updated.getResponseParameters().put(name, value);
                }
            } else if (path.startsWith("/responseTemplates/")) {
                String contentType = unescapeJsonPointer(path.substring("/responseTemplates/".length()));
                if (remove) {
                    updated.getResponseTemplates().remove(contentType);
                } else {
                    updated.getResponseTemplates().put(contentType, value);
                }
            } else {
                throw new AwsException("BadRequestException", "Invalid patch path '" + path + "'", 400);
            }
        }

        updated.setDefaultResponse(false);
        gatewayResponseStore.put(key, updated);
        return updated.copy();
    }

    /**
     * The customisation the execute plane applies for a gateway-generated error: the type's own
     * when it has one, otherwise the DEFAULT_4XX / DEFAULT_5XX of its class, otherwise null so the
     * caller answers exactly as it did before gateway responses existed.
     */
    public GatewayResponse resolveGatewayResponse(String region, String apiId, GatewayResponseType type,
                                                  int statusCode) {
        Optional<GatewayResponse> specific = gatewayResponseStore.get(gatewayResponseKey(region, apiId, type));
        if (specific.isPresent()) {
            return specific.get().copy();
        }
        if (type.isDefaultType()) {
            return null;
        }
        return gatewayResponseStore.get(gatewayResponseKey(region, apiId, type.fallback(statusCode)))
                .map(GatewayResponse::copy)
                .orElse(null);
    }

    @SuppressWarnings("unchecked")
    private void importGatewayResponses(String region, String apiId, Object extension) {
        if (!(extension instanceof Map<?, ?> definitions)) {
            return;
        }
        for (Map.Entry<?, ?> entry : definitions.entrySet()) {
            String responseType = String.valueOf(entry.getKey());
            Map<String, Object> definition = entry.getValue() instanceof Map<?, ?> map
                    ? (Map<String, Object>) map
                    : Map.of();
            Map<String, Object> request = new HashMap<>();
            if (definition.get("statusCode") != null) {
                request.put("statusCode", String.valueOf(definition.get("statusCode")));
            }
            request.put("responseParameters", definition.get("responseParameters"));
            request.put("responseTemplates", definition.get("responseTemplates"));
            putGatewayResponse(region, apiId, responseType, request);
        }
    }

    private static GatewayResponseType requireGatewayResponseType(String responseType) {
        return GatewayResponseType.fromName(responseType)
                .orElseThrow(() -> new AwsException("BadRequestException",
                        "Invalid Gateway response type specified: " + responseType, 400));
    }

    /** PutGatewayResponse refuses a malformed statusCode in the request model, before the operation runs. */
    private static String putGatewayResponseStatusCode(Object statusCode) {
        if (statusCode != null && !String.valueOf(statusCode).matches(GATEWAY_STATUS_CODE_PATTERN)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.pattern(
                    "putGatewayResponseInput.statusCode", String.valueOf(statusCode), GATEWAY_STATUS_CODE_PATTERN));
        }
        return validatedGatewayStatusCode(statusCode);
    }

    private static String validatedGatewayStatusCode(Object statusCode) {
        if (statusCode == null) {
            return null;
        }
        String value = String.valueOf(statusCode);
        if (!value.matches("[1-5]\\d\\d")) {
            throw new AwsException("BadRequestException", "Invalid status code specified: " + value, 400);
        }
        return value;
    }

    private static AwsException invalidMappingExpressionError(String expression) {
        return new AwsException("BadRequestException",
                "Invalid mapping expression specified: Validation Result: warnings : [], errors : "
                        + "[Invalid mapping expression specified: " + expression + "]", 400);
    }

    private static Map<String, String> validatedGatewayResponseParameters(Map<String, String> parameters) {
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            String destination = entry.getKey();
            String source = entry.getValue();
            if (!destination.startsWith(GATEWAY_RESPONSE_HEADER_PREFIX)
                    || destination.length() == GATEWAY_RESPONSE_HEADER_PREFIX.length()) {
                throw invalidMappingExpressionError(destination);
            }
            if (!isValidGatewayResponseParameterSource(source)) {
                throw invalidMappingExpressionError(source);
            }
        }
        return parameters;
    }

    private static boolean isValidGatewayResponseParameterSource(String source) {
        if (source == null) {
            return false;
        }
        if (isStaticValue(source)) {
            return true;
        }
        for (String prefix : GATEWAY_RESPONSE_PARAMETER_SOURCES) {
            if (namesAfter(source, prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The tags of a create's {@code request}, each value as its text, none without {@code tags}. A null value is
     * refused, as a server refuses a null in a map: left out, it would make the resource without a tag that the request
     * was checked with.
     */
    private static Map<String, String> requestTags(Map<String, Object> request) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (request.get("tags") instanceof Map<?, ?> given) {
            given.forEach((key, value) -> {
                if (value == null) {
                    throw ApiGatewayErrors.tagValueNotString(String.valueOf(key));
                }
                tags.put(String.valueOf(key), String.valueOf(value));
            });
        }
        return tags;
    }

    private static Map<String, String> stringMap(Object value) {
        Map<String, String> out = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    out.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
        }
        return out;
    }

    // ──────────────────────────── Request Validators ────────────────────────────

    public RequestValidator createRequestValidator(String region, String apiId, Map<String, Object> request) {
        if (!restApiExists(region, apiId)) {
            throw new AwsException("BadRequestException", "Invalid REST API identifier specified", 400);
        }
        RequestValidator validator = saveRequestValidator(region, apiId, shortId(6), request);
        LOG.infov("Created request validator {0} for API {1}", validator.getId(), apiId);
        return validator;
    }

    private RequestValidator saveRequestValidator(String region, String apiId, String validatorId,
                                                  Map<String, Object> request) {
        RequestValidator validator = new RequestValidator();
        validator.setId(validatorId);
        validator.setName((String) request.get("name"));
        validator.setValidateRequestBody(Boolean.TRUE.equals(request.get("validateRequestBody")));
        validator.setValidateRequestParameters(Boolean.TRUE.equals(request.get("validateRequestParameters")));

        requestValidatorStore.put(requestValidatorKey(region, apiId, validator.getId()), validator);
        return validator;
    }

    public RequestValidator getRequestValidator(String region, String apiId, String validatorId) {
        return requestValidatorStore.get(requestValidatorKey(region, apiId, validatorId))
                .orElseThrow(() -> ApiGatewayErrors.notFound("Request Validator"));
    }

    public List<RequestValidator> getRequestValidators(String region, String apiId) {
        getRestApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return requestValidatorStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<RequestValidator> getRequestValidatorPage(String region, String apiId, Integer limit,
                                                                     String position) {
        return pageById(getRequestValidators(region, apiId), RequestValidator::getId, limit, position);
    }

    public synchronized void deleteRequestValidator(String region, String apiId, String validatorId) {
        RequestValidator validator = getRequestValidator(region, apiId, validatorId);
        firstUse(region, apiId, method -> validatorId.equals(method.getRequestValidatorId())).ifPresent(use -> {
            throw new AwsException("ConflictException", "Cannot delete Request Validator '" + validator.getName()
                    + "' referenced in method: " + use.method().getHttpMethod() + "/" + use.path(), 409);
        });
        requestValidatorStore.delete(requestValidatorKey(region, apiId, validatorId));
    }

    public RequestValidator updateRequestValidator(String region, String apiId, String validatorId, List<Map<String, String>> patchOperations) {
        RequestValidator validator = getRequestValidator(region, apiId, validatorId);

        if (patchOperations == null) {
            throw new AwsException("BadRequestException", "Invalid patch operation", 400);
        }

        // The store hands back live objects, so every op is validated against pending values first and
        // only applied once the whole patch is known to be good.
        String newName = validator.getName();
        boolean newValidateRequestBody = validator.isValidateRequestBody();
        boolean newValidateRequestParameters = validator.isValidateRequestParameters();

        for (Map<String, String> operation : patchOperations) {
            if (operation == null) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }

            String op = operation.get("op");
            String path = operation.get("path");
            String value = operation.get("value");

            if (op == null || path == null || value == null) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }

            if (!"add".equals(op) && !"replace".equals(op)) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }

            switch (path) {
                case "/name":
                    newName = value;
                    break;
                case "/validateRequestBody":
                    newValidateRequestBody = Boolean.parseBoolean(value);
                    break;
                case "/validateRequestParameters":
                    newValidateRequestParameters = Boolean.parseBoolean(value);
                    break;
                default:
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
        }

        validator.setName(newName);
        validator.setValidateRequestBody(newValidateRequestBody);
        validator.setValidateRequestParameters(newValidateRequestParameters);
        requestValidatorStore.put(requestValidatorKey(region, apiId, validatorId), validator);
        return validator;
    }

    // ──────────────────────────── Models ────────────────────────────

    /** A model name is alphanumeric, which the API and a stack's Model both require. */
    public static void requireModelName(String name) {
        if (name == null || !name.matches("[A-Za-z0-9]+")) {
            throw new AwsException("BadRequestException",
                    "Invalid model name specified: " + name + " (it must be alphanumeric)", 400);
        }
    }

    public synchronized Model createModel(String region, String apiId, Map<String, Object> request) {
        getRestApi(region, apiId);
        String name = (String) request.get("name");
        requireModelName(name);
        if (modelStore.get(modelKey(region, apiId, name)).isPresent()) {
            throw new AwsException("ConflictException", "Model name already exists for this REST API", 409);
        }
        return storeModel(region, apiId, request);
    }

    /**
     * Writes the model the request describes, replacing one of the same name. An OpenAPI import takes
     * its model names from the schema names, which need not be alphanumeric.
     */
    private Model storeModel(String region, String apiId, Map<String, Object> request) {
        Model model = new Model();
        model.setId(shortId(6));
        model.setName((String) request.get("name"));
        model.setDescription((String) request.get("description"));
        model.setContentType((String) request.getOrDefault("contentType", "application/json"));
        model.setSchema((String) request.get("schema"));

        modelStore.put(modelKey(region, apiId, model.getName()), model);
        LOG.infov("Created model {0} for API {1}", model.getName(), apiId);
        return model;
    }

    public Model getModel(String region, String apiId, String modelName) {
        return modelStore.get(modelKey(region, apiId, modelName))
                .orElseThrow(() -> new AwsException("NotFoundException", "Invalid model name specified: " + modelName, 404));
    }

    public Model updateModel(String region, String apiId, String modelName, List<Map<String, String>> patchOperations) {
        Model model = getModel(region, apiId, modelName);
        // The store hands back live objects, so every op is validated against pending values first and
        // only applied once the whole patch is known to be good.
        String newDescription = model.getDescription();
        String newSchema = model.getSchema();
        String newContentType = model.getContentType();
        if (patchOperations != null) {
            for (Map<String, String> op : patchOperations) {
                if (op == null) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
                String opType = op.get("op");
                String path = op.get("path");
                String value = op.get("value");
                if (!"add".equals(opType) && !"replace".equals(opType)) {
                    throw new AwsException("BadRequestException", "Invalid operation", 400);
                }
                if (path == null || value == null) {
                    throw new AwsException("BadRequestException", "Missing path or value", 400);
                }
                if ("/description".equals(path)) {
                    newDescription = value;
                } else if ("/schema".equals(path)) {
                    newSchema = value;
                } else if ("/contentType".equals(path)) {
                    newContentType = value;
                } else {
                    // AWS treats the model name as an immutable identifier, so /name is refused like any other path.
                    throw ApiGatewayErrors.invalidPatchPath(path, opType, "[/description, /schema]");
                }
            }
        }
        model.setDescription(newDescription);
        model.setSchema(newSchema);
        model.setContentType(newContentType);
        modelStore.put(modelKey(region, apiId, modelName), model);
        return model;
    }

    /**
     * Puts the description and schema a model had back, a null one included, which a patch cannot
     * express. For the stack rollback only.
     */
    public void restoreModel(String region, String apiId, String modelName, String description, String schema) {
        Model model = getModel(region, apiId, modelName);
        model.setDescription(description);
        model.setSchema(schema);
        modelStore.put(modelKey(region, apiId, modelName), model);
    }

    /**
     * Removes a model's description, which a patch cannot express: its replace takes a value. For a
     * CloudFormation update whose template drops the description.
     */
    public void clearModelDescription(String region, String apiId, String modelName) {
        Model model = getModel(region, apiId, modelName);
        model.setDescription(null);
        modelStore.put(modelKey(region, apiId, modelName), model);
    }

    public String getModelTemplate(String region, String apiId, String modelName) {
        getRestApi(region, apiId);
        Model model = getModel(region, apiId, modelName);
        return ModelTemplateGenerator.generate(model.getSchema(), model.getContentType());
    }

    public List<Model> getModels(String region, String apiId) {
        getRestApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return modelStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<Model> getModelPage(String region, String apiId, Integer limit, String position) {
        return pageById(getModels(region, apiId), Model::getId, limit, position);
    }

    public synchronized void deleteModel(String region, String apiId, String modelName) {
        getModel(region, apiId, modelName);
        firstUse(region, apiId, method -> method.getRequestModels() != null
                && method.getRequestModels().containsValue(modelName)).ifPresent(use -> {
            throw new AwsException("ConflictException", "Cannot delete model '" + modelName
                    + "', is referenced in method request: " + use.path() + "/" + use.method().getHttpMethod(), 409);
        });
        modelStore.delete(modelKey(region, apiId, modelName));
    }

    // ──────────────────────────── Documentation Parts ────────────────────────────

    /** The DocumentationPartLocationType enum, in the order API Gateway lists it. */
    private static final List<String> DOCUMENTATION_PART_TYPES = List.of("RESPONSE_BODY", "RESPONSE", "METHOD",
            "MODEL", "AUTHORIZER", "RESPONSE_HEADER", "RESOURCE", "PATH_PARAMETER", "REQUEST_BODY",
            "QUERY_PARAMETER", "API", "REQUEST_HEADER");
    private static final Set<String> DOCUMENTATION_PART_NAMED_TYPES = Set.of("AUTHORIZER", "MODEL",
            "PATH_PARAMETER", "QUERY_PARAMETER", "REQUEST_HEADER", "REQUEST_BODY", "RESPONSE_HEADER");
    private static final Set<String> DOCUMENTATION_PART_PATH_TYPES = Set.of("RESOURCE", "METHOD", "PATH_PARAMETER",
            "QUERY_PARAMETER", "REQUEST_HEADER", "REQUEST_BODY", "RESPONSE", "RESPONSE_HEADER", "RESPONSE_BODY");
    private static final Set<String> DOCUMENTATION_PART_METHOD_TYPES = Set.of("METHOD", "PATH_PARAMETER",
            "QUERY_PARAMETER", "REQUEST_HEADER", "REQUEST_BODY", "RESPONSE", "RESPONSE_HEADER", "RESPONSE_BODY");
    private static final Set<String> DOCUMENTATION_PART_STATUS_TYPES = Set.of("RESPONSE", "RESPONSE_HEADER",
            "RESPONSE_BODY");

    public record DocumentationPartImportResult(List<String> ids, List<String> warnings) {}

    /** Imports documentation metadata without applying the OpenAPI document's API definitions. */
    public synchronized DocumentationPartImportResult importDocumentationParts(String region, String apiId,
                                                                                String mode, String body,
                                                                                boolean failOnWarnings) {
        getRestApi(region, apiId);
        String effectiveMode = mode == null ? "merge" : mode;
        if (!Set.of("merge", "overwrite").contains(effectiveMode)) {
            throw new AwsException("BadRequestException", "Invalid documentation import mode", 400);
        }
        JsonNode document;
        try {
            document = body == null ? null : JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(body);
        } catch (JacksonException exception) {
            throw new AwsException("BadRequestException", "Documentation import requires a JSON OpenAPI document", 400);
        }
        if (document == null || !document.isObject()) {
            throw new AwsException("BadRequestException", "Documentation import requires a JSON OpenAPI document", 400);
        }
        JsonNode parts = document.path("x-amazon-apigateway-documentation").path("documentationParts");
        if (!parts.isArray()) {
            throw new AwsException("BadRequestException", "documentationParts must be an array", 400);
        }
        ParseOptions options = new ParseOptions();
        options.setResolve(false);
        options.setResolveFully(false);
        SwaggerParseResult parsed = new OpenAPIParser().readContents(body, null, options);
        if (parsed.getOpenAPI() == null) {
            throw new AwsException("BadRequestException", "Invalid OpenAPI document", 400);
        }
        List<String> warnings = parsed.getMessages() == null ? List.of() : List.copyOf(parsed.getMessages());
        if (failOnWarnings && !warnings.isEmpty()) {
            throw new AwsException("BadRequestException", "Warnings found during documentation import: "
                    + String.join("; ", warnings), 400);
        }
        return new DocumentationPartImportResult(storeDocumentationParts(region, apiId, effectiveMode, parts),
                warnings);
    }

    /**
     * Imports the documentation parts a REST API definition brings along, unless its import leaves them out. One that
     * brings none leaves those the API has, in either mode: a stack may have given them apart from its definition.
     */
    private void importDocumentation(String region, String apiId, String mode, OpenAPI openAPI,
                                     RestApiImportParameters parameters) {
        JsonNode parts = openAPI.getExtensions() == null ? null : JSON.valueToTree(openAPI.getExtensions())
                .path("x-amazon-apigateway-documentation").path("documentationParts");
        if (parameters.documentation() && parts != null && parts.isArray()) {
            storeDocumentationParts(region, apiId, mode, parts);
        }
    }

    private List<String> storeDocumentationParts(String region, String apiId, String mode, JsonNode parts) {
        String prefix = region + "::" + apiId + "::";
        List<DocumentationPart> existing = documentationPartStore.scan(key -> key.startsWith(prefix));
        Map<Map<String, String>, DocumentationPart> byLocation = new HashMap<>();
        Set<String> usedIds = new HashSet<>();
        existing.forEach(part -> {
            byLocation.put(part.getLocation(), part);
            usedIds.add(part.getId());
        });
        Set<Map<String, String>> incomingLocations = new HashSet<>();
        Map<String, DocumentationPart> replacements = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>();
        for (JsonNode input : parts) {
            if (!input.isObject() || !input.path("properties").isObject()) {
                throw new AwsException("BadRequestException", "Imported documentation properties must be an object", 400);
            }
            ObjectNode request = JSON.createObjectNode().put("restApiId", apiId)
                    .put("properties", input.get("properties").toString());
            request.set("location", input.get("location"));
            ApiGatewayDocumentationRequestShapes.check("CreateDocumentationPart", request);
            Map<String, String> location = documentationPartLocation(JSON.convertValue(input.get("location"), Map.class));
            if (!incomingLocations.add(location)) {
                throw new AwsException("BadRequestException", "Duplicate documentation part location in import", 400);
            }
            DocumentationPart previous = byLocation.get(location);
            String id = previous == null ? shortId(6) : previous.getId();
            while (previous == null && !usedIds.add(id)) {
                id = shortId(6);
            }
            ObjectNode properties = JSON.createObjectNode();
            if (previous != null && "merge".equals(mode)) {
                try {
                    properties.setAll((ObjectNode) JSON.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                            .readTree(previous.getProperties()));
                } catch (JacksonException exception) {
                    throw new IllegalStateException("Stored documentation properties are invalid", exception);
                }
            }
            properties.setAll((ObjectNode) input.get("properties"));
            DocumentationPart replacement = new DocumentationPart();
            replacement.setId(id);
            replacement.setLocation(location);
            replacement.setProperties(properties.toString());
            replacements.put(documentationPartKey(region, apiId, id), replacement);
            ids.add(id);
        }
        Set<String> deletions = new HashSet<>();
        if ("overwrite".equals(mode)) {
            existing.forEach(part -> deletions.add(documentationPartKey(region, apiId, part.getId())));
            deletions.removeAll(replacements.keySet());
        }
        documentationPartStore.applyAtomically(replacements, deletions);
        return List.copyOf(ids);
    }

    public synchronized DocumentationPart createDocumentationPart(String region, String apiId,
                                                                   Map<String, Object> request) {
        getRestApi(region, apiId);
        if (request == null) {
            throw new AwsException("BadRequestException", "Documentation part request is required", 400);
        }
        if (request.get("location") instanceof Map<?, ?> input && input.get("type") instanceof String type
                && !DOCUMENTATION_PART_TYPES.contains(type)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notInEnum(type,
                    "createDocumentationPartInput.location.type", DOCUMENTATION_PART_TYPES));
        }
        ObjectNode modeledRequest = JSON.valueToTree(request);
        modeledRequest.put("restApiId", apiId);
        ApiGatewayDocumentationRequestShapes.check("CreateDocumentationPart", modeledRequest);
        Map<String, String> location = documentationPartLocation(request.get("location"));
        String properties = documentationPartProperties(request.get("properties"));
        String prefix = region + "::" + apiId + "::";
        if (documentationPartStore.scan(key -> key.startsWith(prefix)).stream()
                .anyMatch(part -> part.getLocation().equals(location))) {
            StringJoiner fields = new StringJoiner(", ");
            location.forEach((field, value) -> fields.add(field + " '" + value + "'"));
            throw new AwsException("ConflictException",
                    "Documentation part already exists for the specified location: " + fields + ".", 409);
        }

        DocumentationPart part = new DocumentationPart();
        String id;
        do {
            id = shortId(6);
        } while (!documentationPartKeys(region, id).isEmpty());
        part.setId(id);
        part.setLocation(location);
        part.setProperties(properties);
        documentationPartStore.putAllAtomically(Map.of(documentationPartKey(region, apiId, part.getId()), part));
        return part;
    }

    public DocumentationPart getDocumentationPart(String region, String apiId, String partId) {
        getRestApi(region, apiId);
        return documentationPartStore.get(documentationPartKey(region, apiId, partId))
                .orElseThrow(() -> ApiGatewayErrors.notFound("Documentation part"));
    }

    public PaginatedResult<DocumentationPart> getDocumentationParts(String region, String apiId, String type, String name,
                                                        String path, String locationStatus, Integer limit,
                                                        String position) {
        getRestApi(region, apiId);
        ObjectNode modeledRequest = JSON.createObjectNode().put("restApiId", apiId);
        if (type != null) {
            modeledRequest.put("type", type);
        }
        if (name != null) {
            modeledRequest.put("nameQuery", name);
        }
        if (path != null) {
            modeledRequest.put("path", path);
        }
        if (locationStatus != null) {
            modeledRequest.put("locationStatus", locationStatus);
        }
        if (limit != null) {
            modeledRequest.put("limit", limit);
        }
        if (position != null) {
            modeledRequest.put("position", position);
        }
        ApiGatewayDocumentationRequestShapes.check("GetDocumentationParts", modeledRequest);
        String prefix = region + "::" + apiId + "::";
        List<DocumentationPart> parts = documentationPartStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(part -> type == null || type.equals(part.getLocation().get("type")))
                .filter(part -> name == null || name.equals(part.getLocation().get("name")))
                .filter(part -> path == null || path.equals(part.getLocation().get("path")))
                .filter(part -> !"UNDOCUMENTED".equals(locationStatus))
                .toList();

        return pageById(parts, DocumentationPart::getId, limit, position);
    }

    public synchronized DocumentationPart updateDocumentationPart(String region, String apiId, String partId,
                                                                   List<Map<String, String>> patchOperations) {
        DocumentationPart part = getDocumentationPart(region, apiId, partId);
        String properties = part.getProperties();
        if (patchOperations != null) {
            for (Map<String, String> operation : patchOperations) {
                if (!"replace".equals(operation.get("op")) || !"/properties".equals(operation.get("path"))) {
                    throw new AwsException("BadRequestException", "Unsupported documentation part patch operation", 400);
                }
                properties = documentationPartProperties(operation.get("value"));
            }
        }
        DocumentationPart updated = new DocumentationPart();
        updated.setId(part.getId());
        updated.setLocation(part.getLocation());
        updated.setProperties(properties);
        documentationPartStore.putAllAtomically(Map.of(documentationPartKey(region, apiId, partId), updated));
        return updated;
    }

    public synchronized void deleteDocumentationPart(String region, String apiId, String partId) {
        getDocumentationPart(region, apiId, partId);
        documentationPartStore.deleteAllAtomically(Set.of(documentationPartKey(region, apiId, partId)));
    }

    public synchronized DocumentationVersion createDocumentationVersion(String region, String apiId,
                                                                         Map<String, Object> request) {
        ObjectNode modeled = request == null ? JSON.createObjectNode() : JSON.valueToTree(request);
        modeled.put("restApiId", apiId);
        ApiGatewayDocumentationRequestShapes.check("CreateDocumentationVersion", modeled);
        requireDocumentationApi(region, apiId);
        String version = documentationVersionName(request.get("documentationVersion"));
        if (stageStore.hasVersion(region, apiId, version)) {
            throw new AwsException("ConflictException", "Documentation version " + version + " already exists.", 409);
        }
        String stageName = request.get("stageName") == null ? null : documentationVersionName(request.get("stageName"));
        Stage stage = stageName == null ? null : stageStore.get(stageKey(region, apiId, stageName))
                .orElseThrow(() -> new AwsException("BadRequestException", INVALID_STAGE_IDENTIFIER, 400));
        List<DocumentationVersion.Part> parts = documentationSnapshot(region, apiId);
        List<DocumentationVersion> existing = documentationVersions(region, apiId);
        DocumentationVersion snapshot = new DocumentationVersion(version, emptyToNull(request.get("description")),
                clock.instant().getEpochSecond(), existing.isEmpty() ? 0 : existing.getLast().sequence() + 1,
                apiStore.accountId(), region, apiId, parts);
        if (stage != null) {
            stage.setDocumentationVersion(version);
            stage.setLastUpdatedDate(System.currentTimeMillis() / 1000L);
        }
        stageStore.publish(snapshot, stageName == null ? null : stageKey(region, apiId, stageName), stage);
        return snapshot;
    }

    public synchronized DocumentationVersion getDocumentationVersion(String region, String apiId, String version) {
        requireDocumentationApi(region, apiId);
        return stageStore.version(region, apiId, version)
                .orElseThrow(ApiGatewayErrors::documentationVersionNotFound);
    }

    public record DocumentationVersionPage(List<DocumentationVersion> items, String position) {}

    public synchronized DocumentationVersionPage getDocumentationVersions(String region, String apiId, Integer limit,
                                                                           String position) {
        requireDocumentationApi(region, apiId);
        if (limit != null && (limit < 1 || limit > 500)) {
            throw new AwsException("BadRequestException", "Documentation version limit must be between 1 and 500", 400);
        }
        int size = limit == null ? 25 : limit;
        List<DocumentationVersion> versions = documentationVersions(region, apiId);
        if (position != null) {
            String after = documentationCursor.decode(position, apiStore.accountId(), region, apiId, limit);
            int named = after.indexOf(':');
            long sequence = Long.parseLong(after.substring(0, named));
            String name = after.substring(named + 1);
            versions = versions.stream().filter(version -> version.sequence() > sequence
                    || version.sequence() == sequence && version.version().compareTo(name) > 0).toList();
        }
        List<DocumentationVersion> page = versions.subList(0, Math.min(size, versions.size()));
        String next = page.size() == versions.size() ? null : documentationCursor.encode(apiStore.accountId(), region,
                apiId, limit, page.getLast().sequence() + ":" + page.getLast().version());
        return new DocumentationVersionPage(List.copyOf(page), next);
    }

    public synchronized DocumentationVersion updateDocumentationVersion(String region, String apiId, String version,
                                                                         List<Map<String, String>> operations) {
        DocumentationVersion updated = getDocumentationVersion(region, apiId, version);
        for (Map<String, String> operation : descriptionPatches(operations)) {
            updated = updated.withDescription(emptyToNull(operation.get("value")));
        }
        stageStore.publish(updated, null, null);
        return updated;
    }

    /** Puts back a documentation version as it was, also one without a description. */
    public synchronized void restoreDocumentationVersion(DocumentationVersion held) {
        getDocumentationVersion(held.region(), held.apiId(), held.version());
        stageStore.publish(held, null, null);
    }

    public synchronized void deleteDocumentationVersion(String region, String apiId, String version) {
        getDocumentationVersion(region, apiId, version);
        String prefix = region + "::" + apiId + "::";
        if (stageStore.scan(key -> key.startsWith(prefix)).stream()
                .anyMatch(stage -> version.equals(stage.getDocumentationVersion()))) {
            // Local association policy: the API documents ConflictException without defining this case.
            throw new AwsException("ConflictException", "Documentation version is associated with a stage", 409);
        }
        stageStore.deleteVersion(region, apiId, version);
    }

    /** The versions of an API in the order they were created, those stored before they had one by name and first. */
    private List<DocumentationVersion> documentationVersions(String region, String apiId) {
        return stageStore.versions(region, apiId).stream().sorted(Comparator
                .comparingLong(DocumentationVersion::sequence).thenComparing(DocumentationVersion::version)).toList();
    }

    /** Refuses a version the API does not have for the stage that is to publish it. */
    private void requireDocumentationVersion(String region, String apiId, String version) {
        if (stageStore.version(region, apiId, version).isEmpty()) {
            throw ApiGatewayErrors.invalidDocumentationVersion();
        }
    }

    private RestApi requireDocumentationApi(String region, String apiId) {
        String account = apiStore.accountId();
        return documentationApi(account, region, apiId)
                .orElseThrow(() -> ApiGatewayErrors.restApiNotFound(account, apiId));
    }

    private Optional<RestApi> documentationApi(String account, String region, String apiId) {
        String key = apiKey(region, apiId);
        Optional<RestApi> scoped = apiStore.getForAccount(account, key);
        if (scoped.isPresent()) {
            return scoped.filter(api -> apiId.equals(api.getId()));
        }
        return apiStore.getLegacyForAccount(account, key).filter(api -> apiId.equals(api.getId()));
    }

    private List<DocumentationVersion.Part> documentationSnapshot(String region, String apiId) {
        String prefix = region + "::" + apiId + "::";
        String account = apiStore.accountId();
        Map<String, DocumentationVersion.Part> parts = new TreeMap<>();
        for (AccountAwareStorageBackend.AccountEntry<DocumentationPart> entry
                : documentationPartStore.scanAllAccountEntries(key -> key.startsWith(prefix))) {
            if (!account.equals(entry.accountId())) {
                continue;
            }
            Optional<DocumentationPart> scoped = documentationPartStore.getForAccount(account, entry.key());
            DocumentationPart part = scoped.isPresent() ? scoped.get()
                    : documentationPartStore.getLegacyForAccount(account, entry.key()).orElseThrow();
            if (!entry.key().equals(documentationPartKey(region, apiId, part.getId()))) {
                throw new IllegalStateException("Stored documentation part does not match its key");
            }
            parts.put(part.getId(), new DocumentationVersion.Part(documentationPartLocation(part.getLocation()),
                    documentationPartProperties(part.getProperties())));
        }
        return List.copyOf(parts.values());
    }

    private static String documentationVersionName(Object value) {
        if (!(value instanceof String name) || name.isBlank()) {
            throw new AwsException("BadRequestException", "Documentation version and stage names must be nonempty strings", 400);
        }
        return name;
    }

    private Deployment documentationDeployment(String region, String apiId, String id) {
        String key = deploymentKey(region, apiId, id);
        String account = apiStore.accountId();
        Optional<Deployment> scoped = deploymentStore.getForAccount(account, key);
        Optional<Deployment> result = scoped.isPresent() ? scoped : deploymentStore.getLegacyForAccount(account, key);
        return result.filter(deployment -> id.equals(deployment.id()))
                .orElseThrow(() -> new AwsException("NotFoundException", "Invalid deployment identifier specified", 404));
    }

    /** The API that has the documentation part, which a stack knows by its id alone. */
    public String documentationPartApi(String region, String partId) {
        List<String[]> found = documentationPartStore.keys().stream().map(key -> key.split("::"))
                .filter(key -> key.length == 3 && key[0].equals(region) && key[2].equals(partId)).toList();
        if (found.size() > 1) {
            throw new AwsException("ConflictException", "More than one API has the documentation part " + partId, 409);
        }
        if (found.isEmpty()) {
            throw ApiGatewayErrors.notFound("Documentation part");
        }
        return found.getFirst()[1];
    }

    /** The operations of a patch that can only replace the description, after refusing any other. */
    private static List<Map<String, String>> descriptionPatches(List<Map<String, String>> patchOperations) {
        if (patchOperations == null) {
            return List.of();
        }
        for (Map<String, String> operation : patchOperations) {
            String path = operation.get("path");
            requireReplace(operation.get("op"), path);
            if (!DESCRIPTION_PATH.equals(path)) {
                throw ApiGatewayErrors.invalidPatchPath(path, "replace", "[" + DESCRIPTION_PATH + "]");
            }
        }
        return patchOperations;
    }

    static String emptyToNull(Object value) {
        return value instanceof String text && !text.isEmpty() ? text : null;
    }

    // ──────────────────────────── Client Certificates ────────────────────────────

    public PaginatedResult<ClientCertificate> getClientCertificates(String region, Integer limit, String position) {
        return pageById(clientCertificates.list(region), ClientCertificate::id, limit, position);
    }

    public ClientCertificate updateClientCertificate(String region, String id,
                                                     List<Map<String, String>> patchOperations) {
        ClientCertificate certificate = clientCertificates.get(region, id);
        for (Map<String, String> operation : descriptionPatches(patchOperations)) {
            certificate = clientCertificates.setDescription(region, id, operation.get("value"));
        }
        return certificate;
    }

    /** Deletes a certificate no stage uses, under the monitor stages are given theirs. */
    public synchronized void deleteClientCertificate(String region, String id) {
        clientCertificates.get(region, id);
        stageStore.scan(key -> key.startsWith(region + "::")).stream()
                .filter(stage -> id.equals(stage.getClientCertificateId()))
                .map(Stage::getStageName).sorted().findFirst().ifPresent(stageName -> {
                    throw new AwsException("BadRequestException", "Cannot delete client certificate. Certificate ID '"
                            + id + "', is referenced in stage " + stageName + ".", 400);
                });
        clientCertificates.delete(region, id);
    }

    /** The key of the part with this id, whichever API of the Region it belongs to. */
    private Set<String> documentationPartKeys(String region, String partId) {
        return documentationPartStore.keys().stream()
                .filter(key -> key.startsWith(region + "::") && key.endsWith("::" + partId))
                .collect(Collectors.toSet());
    }

    private static Map<String, String> documentationPartLocation(Object value) {
        Map<?, ?> input = (Map<?, ?>) value;
        String type = (String) input.get("type");
        Map<String, String> location = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : input.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String fieldValue)
                    || !Set.of("type", "path", "method", "statusCode", "name").contains(key)) {
                throw new AwsException("BadRequestException", "Invalid documentation part location", 400);
            }
            // Terraform sends unset location members as empty strings.
            if (!fieldValue.isBlank()) {
                location.put(key, fieldValue);
            }
        }
        // AWS REST examples allow REQUEST_BODY without a name despite the model's required marker.
        if (DOCUMENTATION_PART_NAMED_TYPES.contains(type) && !"REQUEST_BODY".equals(type)
                && !location.containsKey("name")) {
            throw new AwsException("BadRequestException", "Documentation part location name is required", 400);
        }
        if (location.containsKey("name") && !DOCUMENTATION_PART_NAMED_TYPES.contains(type)
                || location.containsKey("path") && !DOCUMENTATION_PART_PATH_TYPES.contains(type)
                || location.containsKey("method") && !DOCUMENTATION_PART_METHOD_TYPES.contains(type)
                || location.containsKey("statusCode") && !DOCUMENTATION_PART_STATUS_TYPES.contains(type)) {
            throw new AwsException("BadRequestException", "Invalid documentation part location field", 400);
        }
        if (DOCUMENTATION_PART_PATH_TYPES.contains(type)) {
            location.putIfAbsent("path", "/");
        }
        if (DOCUMENTATION_PART_METHOD_TYPES.contains(type)) {
            location.putIfAbsent("method", "*");
        }
        if (DOCUMENTATION_PART_STATUS_TYPES.contains(type)) {
            location.putIfAbsent("statusCode", "*");
        }
        return location;
    }

    private static String documentationPartProperties(Object value) {
        if (!(value instanceof String properties)) {
            throw new AwsException("BadRequestException", "Documentation part properties must be a JSON string", 400);
        }
        try {
            JsonNode content = JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(properties);
            if (content == null || !content.isObject()) {
                throw new AwsException("BadRequestException", "Documentation part properties must be a JSON object", 400);
            }
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", "Invalid documentation part properties", 400);
        }
        return properties;
    }

    // ──────────────────────────── Custom Domains ────────────────────────────

    /**
     * A public custom domain's ARN, {@code arn:<partition>:apigateway:<region>::/domainnames/<name>},
     * which both APIs report and CloudFormation's {@code DomainNameArn} returns.
     */
    public static String domainNameArn(String region, String domainName) {
        return AwsArnUtils.Arn.of("apigateway", region, "",
                ApiGatewayResourceType.DOMAIN_NAME.prefix() + domainName).toString();
    }

    private static String stageArn(String region, String apiId, String stageName) {
        return AwsArnUtils.Arn.of("apigateway", region, "", ApiGatewayResourceType.REST_API.prefix() + apiId
                + ApiGatewayResourceType.STAGE.prefix() + stageName).toString();
    }

    public CustomDomain createDomainName(String region, Map<String, Object> request) {
        String domainName = (String) request.get("domainName");
        if (domainName == null) throw new AwsException("BadRequestException", "domainName is required", 400);
        String endpointType = endpointTypeOf(request);
        if (endpointType == null) {
            // EDGE is AWS's default for a REST domain: terraform-provider-aws v6.70.0
            // internal/service/apigateway/domain_name_test.go (acceptance test against AWS) creates one
            // with only certificate_body/certificate_name and asserts a CloudFront domain and zone.
            // A regional certificate => REGIONAL is NOT verified against AWS; it keeps Floci's previous
            // behaviour, as does REGIONAL in a partition without edge.
            boolean regionalCertificate = request.get("regionalCertificateArn") != null
                    || request.get("regionalCertificateName") != null;
            boolean edgeAvailable = EDGE_OPTIMIZED_PARTITIONS.contains(AwsPartitions.forRegionOrCommercial(region).id());
            endpointType = !regionalCertificate && edgeAvailable ? "EDGE" : "REGIONAL";
        }
        if (!"REGIONAL".equals(endpointType) && !"EDGE".equals(endpointType)) {
            // Private custom domains are not emulated; anything else would be a domain that is
            // neither regional nor edge-optimized, which nothing here could route or describe.
            throw new AwsException("BadRequestException", "Invalid value for endpoint type: " + endpointType, 400);
        }
        requireEndpointTypeAvailable(endpointType, region);

        CustomDomain domain = new CustomDomain();
        domain.setDomainName(domainName);
        domain.setCertificateName((String) request.get("certificateName"));
        domain.setCertificateArn((String) request.get("certificateArn"));
        domain.setRegionalCertificateName((String) request.get("regionalCertificateName"));
        domain.setRegionalCertificateArn((String) request.get("regionalCertificateArn"));
        domain.setRegionalDomainName(domainName + ".regional.local");
        domain.setRegionalHostedZoneId(AwsRegionFacts.apiGatewayRegionalHostedZoneId(region)
                .orElse(UNSOURCED_REGIONAL_HOSTED_ZONE_ID));
        applyEndpointType(domain, endpointType, region);
        domain.setSecurityPolicy((String) request.getOrDefault("securityPolicy", "TLS_1_2"));
        applyRequestedDomainSettings(domain, request);
        // Nothing is provisioned behind the domain, so it is usable as soon as it exists.
        domain.setDomainNameStatus("AVAILABLE");
        Map<String, String> tags = requestTags(request);
        if (!tags.isEmpty()) {
            domain.setTags(tags);
        }

        // AWS enforces global uniqueness of custom domain names across all regions. The check and
        // the store are one step, so two concurrent creates of one name cannot both succeed.
        synchronized (domainNameLock) {
            boolean exists = !domainStore.scan(k -> k.endsWith("::" + domainName)).isEmpty();
            if (exists) {
                throw new AwsException("BadRequestException",
                        "The domain name you provided already exists.", 400);
            }
            domainStore.put(domainKey(region, domainName), domain);
        }
        // Outside the lock: the reissue blocks until the HTTPS listener has switched certificates.
        certificateManager.ensureHost(domainName);
        LOG.infov("Created custom domain {0} in {1}", domainName, region);
        return domain;
    }

    /**
     * The settings of a {@code CreateDomainName} request that are stored and returned but change nothing
     * Floci does: the routing mode, the endpoint access mode, the IP address type, the ownership verification
     * certificate and the mutual TLS truststore. Requests are never routed by routing rules, no handshake checks
     * a client certificate against the truststore, which is never read, STRICT's host and SNI checks are not
     * made, and the domain is reached over whichever address family the caller uses.
     */
    private static void applyRequestedDomainSettings(CustomDomain domain, Map<String, Object> request) {
        String routingMode = domainSetting(request, "routingMode");
        if (routingMode != null) {
            domain.setRoutingMode(requireSupportedRoutingMode(routingMode));
        }
        String endpointAccessMode = domainSetting(request, "endpointAccessMode");
        if (endpointAccessMode != null) {
            domain.setEndpointAccessMode(requireEndpointAccessMode(endpointAccessMode));
        }
        if (request.get("endpointConfiguration") instanceof Map<?, ?> configuration) {
            Object ipAddressType = configuration.get("ipAddressType");
            if (ipAddressType != null) {
                domain.setIpAddressType(requireDomainIpAddressType(ipAddressType));
            }
        }
        domain.setOwnershipVerificationCertificateArn(domainSetting(request, "ownershipVerificationCertificateArn"));
        Object mutualTls = request.get("mutualTlsAuthentication");
        if (mutualTls != null) {
            if (!(mutualTls instanceof Map<?, ?> truststore)
                    || !(truststore.get("truststoreUri") instanceof String uri) || uri.isBlank()) {
                throw new AwsException("BadRequestException",
                        "mutualTlsAuthentication needs a truststoreUri", 400);
            }
            domain.setMutualTlsTruststoreUri(uri);
            domain.setMutualTlsTruststoreVersion(truststore.get("truststoreVersion") instanceof String version
                    && !version.isBlank() ? version : null);
        }
    }

    private static String domainSetting(Map<String, Object> request, String key) {
        Object value = request.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new AwsException("BadRequestException", "Invalid value for " + key, 400);
        }
        return text;
    }

    /**
     * A domain is routed by its base path mappings only: routing rules are not emulated, so the two modes
     * that use them are refused, as the HTTP API's domains refuse any routing mode but their own.
     */
    private static String requireSupportedRoutingMode(String routingMode) {
        if (!DOMAIN_ROUTING_MODES.contains(routingMode)) {
            throw new AwsException("BadRequestException", "Invalid value for routing mode: " + routingMode, 400);
        }
        if (!BASE_PATH_MAPPING_ONLY.equals(routingMode)) {
            throw new AwsException("BadRequestException",
                    "Only " + BASE_PATH_MAPPING_ONLY + " routing is supported", 400);
        }
        return routingMode;
    }

    private static String requireDomainIpAddressType(Object ipAddressType) {
        if (!(ipAddressType instanceof String type) || !DOMAIN_IP_ADDRESS_TYPES.contains(type)) {
            throw new AwsException("BadRequestException",
                    "Invalid value for IP address type: " + ipAddressType, 400);
        }
        return type;
    }

    private static String requireEndpointAccessMode(String endpointAccessMode) {
        if (!ENDPOINT_ACCESS_MODES.contains(endpointAccessMode)) {
            throw new AwsException("BadRequestException",
                    "Invalid value for endpoint access mode: " + endpointAccessMode, 400);
        }
        return endpointAccessMode;
    }

    /**
     * Edge-optimized APIs and domains exist only in the commercial partition: GovCloud and the
     * ISO partitions have no CloudFront, and China has CloudFront but no edge-optimized API Gateway
     * (https://docs.amazonaws.cn/en_us/aws/latest/userguide/api-gateway.html). No source shows
     * AWS's message for the refusal, so the wording is Floci's own.
     */
    private static void requireEndpointTypeAvailable(String endpointType, String region) {
        AwsPartition partition = AwsPartitions.forRegionOrCommercial(region);
        if ("EDGE".equals(endpointType) && !EDGE_OPTIMIZED_PARTITIONS.contains(partition.id())) {
            throw new AwsException("BadRequestException",
                    "Endpoint type EDGE is not available in partition " + partition.id() + ".", 400);
        }
    }

    /**
     * An edge-optimized domain fronts a CloudFront distribution, and a DNS alias points at the
     * distribution's name in the CloudFront hosted zone of its partition. A regional domain has
     * none, so a move to {@code REGIONAL} drops the distribution again while a move to {@code EDGE}
     * puts one in front of the domain, as the migration does on AWS.
     */
    private void applyEndpointType(CustomDomain domain, String endpointType, String region) {
        domain.setEndpointConfigurationType(endpointType);
        if (!"EDGE".equals(endpointType)) {
            domain.setDistributionDomainName(null);
            domain.setDistributionHostedZoneId(null);
        } else if (domain.getDistributionDomainName() == null) {
            CloudFrontEdgeDomain edge = CloudFrontEdgeDomain.create(regionResolver.partitionForRegion(region),
                    config.services().cloudfront().domainSuffix().orElse(null));
            domain.setDistributionDomainName(edge.domainName());
            domain.setDistributionHostedZoneId(edge.hostedZoneId());
        }
    }

    /** The type in {@code endpointConfiguration.types}, or null when the request names none. */
    private static String endpointTypeOf(Map<String, Object> request) {
        if (request.get("endpointConfiguration") instanceof Map<?, ?> configuration
                && configuration.get("types") instanceof List<?> types && !types.isEmpty()
                && types.getFirst() instanceof String type && !type.isBlank()) {
            return type;
        }
        return null;
    }

    public CustomDomain getDomainName(String region, String domainName) {
        return domainStore.get(domainKey(region, domainName))
                .orElseThrow(() -> ApiGatewayErrors.notFound("domain name"));
    }

    public List<CustomDomain> getDomainNames(String region) {
        String prefix = region + "::";
        return domainStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<CustomDomain> getDomainNamePage(String region, Integer limit, String position,
                                                           String resourceOwner) {
        // Only owned domains are stored until cross-account private domain sharing is supported.
        List<CustomDomain> domains = "OTHER_ACCOUNTS".equals(resourceOwner) ? List.of() : getDomainNames(region);
        return pageById(domains, CustomDomain::getDomainName, limit, position);
    }

    /**
     * The ACM certificate each of the account's custom domain names serves for its current endpoint
     * type, held by the domain, so ACM lists the domain in {@code InUseBy} and refuses to delete the
     * certificate. A certificate left in the other endpoint type's field after a migration is not
     * served, so it is not held. Reads the store without taking {@code domainNameLock}.
     */
    public List<CertificateReference> acmCertificateReferences() {
        List<CertificateReference> references = new ArrayList<>();
        for (String key : domainStore.keys()) {
            int separator = key.indexOf("::");
            if (separator <= 0) {
                continue;
            }
            String region = key.substring(0, separator);
            domainStore.get(key).ifPresent(domain -> {
                String certificateArn = v2CertificateArn(domain);
                if (certificateArn != null && !certificateArn.isBlank()) {
                    references.add(new CertificateReference(certificateArn,
                            domainNameArn(region, domain.getDomainName())));
                }
            });
        }
        for (String key : stageStore.keys()) {
            String[] location = key.split("::", 3);
            stageStore.get(key).map(Stage::getClientCertificateId).filter(AwsArnUtils::isArn)
                    .ifPresent(certificateArn -> references.add(new CertificateReference(certificateArn,
                            stageArn(location[0], location[1], location[2]))));
        }
        return references;
    }

    public void deleteDomainName(String region, String domainName) {
        synchronized (domainNameLock) {
            getDomainName(region, domainName);
            domainStore.delete(domainKey(region, domainName));
            // Delete associated mappings
            String prefix = region + "::" + domainName + "::";
            basePathMappingStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(basePathMappingStore::delete);
        }
    }

    public CustomDomain updateDomainName(String region, String domainName, List<Map<String, String>> patchOperations) {
        synchronized (domainNameLock) {
            return applyDomainNamePatch(region, domainName, patchOperations);
        }
    }

    private CustomDomain applyDomainNamePatch(String region, String domainName, List<Map<String, String>> patchOperations) {
        String domainKey = domainKey(region, domainName);
        CustomDomain domain = getDomainName(region, domainName);
        if (domain == null) {
            throw new AwsException("BadRequestException", "Domain not found", 400);
        }
        if (patchOperations == null) {
            domainStore.put(domainKey, domain);
            return domain;
        }
        // The store hands back live objects, so every op is validated against pending values first and
        // only applied once the whole patch is known to be good.
        String newCertificateName = domain.getCertificateName();
        String newCertificateArn = domain.getCertificateArn();
        String newRegionalCertificateName = domain.getRegionalCertificateName();
        String newRegionalCertificateArn = domain.getRegionalCertificateArn();
        String newSecurityPolicy = domain.getSecurityPolicy();
        String newEndpointConfigurationType = domain.getEndpointConfigurationType();
        String newRoutingMode = domain.getRoutingMode();
        String newEndpointAccessMode = domain.getEndpointAccessMode();
        String newIpAddressType = domain.getIpAddressType();
        String newOwnershipCertificateArn = domain.getOwnershipVerificationCertificateArn();
        String newTruststoreUri = domain.getMutualTlsTruststoreUri();
        String newTruststoreVersion = domain.getMutualTlsTruststoreVersion();
        for (Map<String, String> op : patchOperations) {
            if (op == null) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            String operation = op.get("op");
            String path = op.get("path");
            String value = op.get("value");
            if (operation == null || path == null) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            boolean removal = "remove".equals(operation) && DOMAIN_REMOVABLE_PATHS.contains(path);
            if (!"add".equals(operation) && !"replace".equals(operation) && !removal) {
                throw new AwsException("BadRequestException", "Unsupported operation: " + operation, 400);
            }
            if (value == null && !removal) {
                // Check if value is required for the specific path
                if ("/certificateName".equals(path) || "/certificateArn".equals(path)
                    || "/regionalCertificateName".equals(path) || "/regionalCertificateArn".equals(path)
                    || "/securityPolicy".equals(path) || path.startsWith("/endpointConfiguration/types/")
                    || DOMAIN_VALUED_PATHS.contains(path)) {
                    throw new AwsException("BadRequestException", "Value is required for path: " + path, 400);
                }
            }

            if ("/certificateName".equals(path)) {
                newCertificateName = value;
            } else if ("/certificateArn".equals(path)) {
                newCertificateArn = value;
            } else if ("/regionalCertificateName".equals(path)) {
                newRegionalCertificateName = value;
            } else if ("/regionalCertificateArn".equals(path)) {
                newRegionalCertificateArn = value;
            } else if ("/securityPolicy".equals(path)) {
                newSecurityPolicy = value;
            } else if ("/routingMode".equals(path)) {
                newRoutingMode = requireSupportedRoutingMode(value);
            } else if ("/endpointAccessMode".equals(path)) {
                newEndpointAccessMode = requireEndpointAccessMode(value);
            } else if (DOMAIN_IP_ADDRESS_TYPE_PATH.equals(path)) {
                newIpAddressType = requireDomainIpAddressType(value);
            } else if ("/ownershipVerificationCertificateArn".equals(path)) {
                newOwnershipCertificateArn = removal ? null : value;
            } else if ("/mutualTlsAuthentication/truststoreUri".equals(path)) {
                newTruststoreUri = removal || value.isEmpty() ? null : value;
                newTruststoreVersion = newTruststoreUri == null ? null : newTruststoreVersion;
            } else if ("/mutualTlsAuthentication/truststoreVersion".equals(path)) {
                newTruststoreVersion = removal ? null : value;
            } else if (removal && "/mutualTlsAuthentication".equals(path)) {
                newTruststoreUri = null;
                newTruststoreVersion = null;
            } else if (path.startsWith("/endpointConfiguration/types/")) {
                // The path names the type the domain has now; the value names the one it should get.
                if (!path.equals("/endpointConfiguration/types/" + newEndpointConfigurationType)) {
                    throw new AwsException("BadRequestException", "Invalid patch path " + path
                            + ": the path must name the domain's current endpoint type, "
                            + newEndpointConfigurationType, 400);
                }
                if (!"REGIONAL".equals(value) && !"EDGE".equals(value)) {
                    throw new AwsException("BadRequestException", "Invalid value for endpoint type: " + value, 400);
                }
                newEndpointConfigurationType = value;
            } else {
                throw new AwsException("BadRequestException", path + " Invalid request input", 400);
            }
        }
        if (newTruststoreUri == null && newTruststoreVersion != null) {
            throw new AwsException("BadRequestException", "mutualTlsAuthentication needs a truststoreUri", 400);
        }
        if (!Objects.equals(newSecurityPolicy, domain.getSecurityPolicy())) {
            requireMappingsAllowSecurityPolicy(region, domainName, newSecurityPolicy);
        }
        // Only a change of type is held to the partition: an EDGE domain stored before the rule
        // existed must still take certificate or security-policy updates.
        if (!Objects.equals(newEndpointConfigurationType, domain.getEndpointConfigurationType())) {
            requireEndpointTypeAvailable(newEndpointConfigurationType, region);
        }
        domain.setCertificateName(newCertificateName);
        domain.setCertificateArn(newCertificateArn);
        domain.setRegionalCertificateName(newRegionalCertificateName);
        domain.setRegionalCertificateArn(newRegionalCertificateArn);
        domain.setSecurityPolicy(newSecurityPolicy);
        domain.setRoutingMode(newRoutingMode);
        domain.setEndpointAccessMode(newEndpointAccessMode);
        domain.setIpAddressType(newIpAddressType);
        domain.setOwnershipVerificationCertificateArn(newOwnershipCertificateArn);
        domain.setMutualTlsTruststoreUri(newTruststoreUri);
        domain.setMutualTlsTruststoreVersion(newTruststoreVersion);
        applyEndpointType(domain, newEndpointConfigurationType, region);
        domainStore.put(domainKey, domain);
        return domain;
    }

    /** Gives a domain the settings and the tags it had {@code before} an update. */
    public void restoreDomainName(String region, CustomDomain before) {
        synchronized (domainNameLock) {
            String domainName = before.getDomainName();
            CustomDomain domain = getDomainName(region, domainName);
            if (!Objects.equals(before.getSecurityPolicy(), domain.getSecurityPolicy())) {
                requireMappingsAllowSecurityPolicy(region, domainName, before.getSecurityPolicy());
            }
            domainStore.put(domainKey(region, domainName), before);
        }
    }

    // ──────────────────────────── Base Path Mappings ────────────────────────────

    /**
     * The canonical spelling of a base path. Reads have always normalised the root this way, so
     * writes have to as well: otherwise the store holds several records that all mean the root, a
     * mapping created as "" cannot be read back as "", and anything deriving an identity from the
     * base path sees one path under several names.
     */
    public static String canonicalBasePath(String basePath) {
        return basePath == null || basePath.isBlank() || "/".equals(basePath) ? "(none)" : basePath;
    }

    public BasePathMapping createBasePathMapping(String region, String domainName, Map<String, Object> request) {
        synchronized (domainNameLock) {
            getDomainName(region, domainName);
            requireRestApiTarget(region, (String) request.get("restApiId"), (String) request.get("stage"));
            return createBasePathMapping(region, domainName, request, REST_API_TYPE, Set.of());
        }
    }

    private BasePathMapping createBasePathMapping(String region, String domainName, Map<String, Object> request,
                                                  String apiType, Set<String> excludedIds) {
        String basePath = canonicalBasePath((String) request.get("basePath"));
        String apiId = (String) request.get("restApiId");
        String stage = (String) request.get("stage");

        BasePathMapping mapping = new BasePathMapping(basePath, apiId, stage);
        mapping.setApiType(apiType);
        synchronized (domainNameLock) {
            getDomainName(region, domainName);
            String key = mappingKey(region, domainName, basePath);
            if (basePathMappingStore.get(key).isPresent()) {
                throw new AwsException("ConflictException", "Base path already exists for this domain name", 409);
            }
            requireProtocolTypesCompatible(region, domainName, apiType, null);
            mapping.setApiMappingId(unusedApiMappingId(region, domainName, basePath, excludedIds));
            basePathMappingStore.put(key, mapping);
        }
        LOG.infov("Created mapping for {0} path={1} -> API {2}", domainName, basePath, apiId);
        return mapping;
    }

    /**
     * Refuses to let an API go while a custom domain still maps to it, which is what AWS answers:
     * the mapping would otherwise be left pointing at an API that no longer exists.
     */
    public void requireNoApiMappings(String apiId) {
        // Every region is scanned, not just the caller's: a mapping is keyed under the region of
        // the domain it belongs to, which need not be the region the API is being deleted in.
        boolean mapped = basePathMappingStore.scan(key -> true).stream()
                .anyMatch(mapping -> apiId.equals(mapping.getRestApiId()));
        if (mapped) {
            throw new AwsException("BadRequestException", "Deleting API " + apiId
                    + " failed. Please remove all API mappings for the API from your custom domain names.", 400);
        }
    }

    public BasePathMapping getBasePathMapping(String region, String domainName, String basePath) {
        getDomainName(region, domainName);
        String path = (basePath == null || basePath.isEmpty() || "/" .equals(basePath)) ? "(none)" : basePath;
        return basePathMappingStore.get(mappingKey(region, domainName, path))
                .orElseThrow(() -> ApiGatewayErrors.notFound("base path mapping"));
    }

    public List<BasePathMapping> getBasePathMappings(String region, String domainName) {
        getDomainName(region, domainName);
        String prefix = region + "::" + domainName + "::";
        return basePathMappingStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<BasePathMapping> getBasePathMappingsPage(String region, String domainName,
                                                                   String limit, String position) {
        List<Map.Entry<String, BasePathMapping>> mappings =
                new ArrayList<>(basePathMappingsByStoredPath(region, domainName).entrySet());
        String scope = regionResolver.getAccountId() + "::" + mappingKey(region, domainName, "");
        PaginatedResult<Map.Entry<String, BasePathMapping>> page = pageById(mappings,
                entry -> scope + entry.getKey(), Pagination.parseMaxResults(limit, "limit", "BadRequestException"),
                position);
        return new PaginatedResult<>(page.items().stream().map(Map.Entry::getValue).toList(), page.nextToken());
    }

    public void deleteBasePathMapping(String region, String domainName, String basePath) {
        synchronized (domainNameLock) {
            getBasePathMapping(region, domainName, basePath);
            String path = (basePath == null || basePath.isEmpty() || "/" .equals(basePath)) ? "(none)" : basePath;
            basePathMappingStore.delete(mappingKey(region, domainName, path));
        }
    }

    /**
     * The mappings on a domain, keyed by the base path each record is stored under.
     *
     * <p>That path is the record's identity, and it is not always what the record reports:
     * {@link BasePathMapping} normalises an empty base path to {@code (none)} in its constructor,
     * so a record written before writes were canonicalised can sit under the key {@code ""} while
     * its own field reads {@code (none)}. Anything identifying a record — an id derived from it, a
     * delete aimed at it — has to use the key rather than the field.
     */
    public Map<String, BasePathMapping> basePathMappingsByStoredPath(String region, String domainName) {
        getDomainName(region, domainName);
        String prefix = region + "::" + domainName + "::";
        Map<String, BasePathMapping> byStoredPath = new LinkedHashMap<>();
        for (String key : basePathMappingStore.keys()) {
            if (key.startsWith(prefix)) {
                basePathMappingStore.get(key)
                        .ifPresent(mapping -> byStoredPath.put(key.substring(prefix.length()), mapping));
            }
        }
        return byStoredPath;
    }

    /**
     * Deletes the record stored under exactly this base path, for a caller that already holds the
     * record rather than a key to look one up by. Normalising here would delete the canonical root
     * instead — state written before writes were canonicalised can hold a record under "/" or "",
     * and that is the record such a caller selected.
     */
    public void deleteBasePathMappingRecord(String region, String domainName, String storedBasePath) {
        String key = mappingKey(region, domainName, storedBasePath == null ? "" : storedBasePath);
        synchronized (domainNameLock) {
            if (basePathMappingStore.get(key).isEmpty()) {
                throw ApiGatewayErrors.notFound("base path mapping");
            }
            basePathMappingStore.delete(key);
        }
    }

    public BasePathMapping updateBasePathMapping(String region, String domainName, String basePath, List<Map<String, String>> patchOperations) {
        synchronized (domainNameLock) {
            return applyBasePathMappingPatch(region, domainName, basePath, patchOperations);
        }
    }

    private BasePathMapping applyBasePathMappingPatch(String region, String domainName, String basePath,
                                                      List<Map<String, String>> patchOperations) {
        String normalizedPath = (basePath == null || basePath.isEmpty() || "/".equals(basePath)) ? "(none)" : basePath;

        BasePathMapping mapping = getBasePathMapping(region, domainName, basePath);

        // The store hands back live objects, so every op is validated against pending values first and
        // only applied once the whole patch is known to be good.
        String newRestApiId = mapping.getRestApiId();
        String newStage = mapping.getStage();
        String newStoredPath = normalizedPath;
        if (patchOperations != null) {
            for (Map<String, String> op : patchOperations) {
                if (op == null) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
                String path = op.get("path");
                String value = op.get("value");
                requireBasePathMappingPatch(path, op.get("op"));
                if (value == null) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
                switch (path) {
                    case "/restapiId" -> newRestApiId = value;
                    case "/stage" -> newStage = value;
                    default -> newStoredPath = movedBasePath(value);
                }
            }
        }

        // AWS checks the target of every patch, so one that sets the stage or API a WebSocket mapping already
        // has is refused too (measured).
        requireRestApiTarget(region, newRestApiId, newStage);
        if (!Objects.equals(newRestApiId, mapping.getRestApiId()) || !Objects.equals(newStage, mapping.getStage())) {
            // A mapping the v2 API made to an HTTP or WebSocket API can be retargeted here, and only to a REST
            // API, after which the custom-domain routes have to serve it as one.
            requireProtocolTypesCompatible(region, domainName, REST_API_TYPE, normalizedPath);
            mapping.setApiType(REST_API_TYPE);
        }
        mapping.setRestApiId(newRestApiId);
        mapping.setStage(newStage);
        // AWS moves the mapping, and one already at the new base path is replaced (measured).
        storeMapping(region, domainName, normalizedPath, mapping, newStoredPath);
        return mapping;
    }

    /** Gives a mapping the API and the stage it had {@code before} an update that left its path. */
    public void restoreBasePathMapping(String region, String domainName, String basePath, BasePathMapping before) {
        synchronized (domainNameLock) {
            BasePathMapping mapping = getBasePathMapping(region, domainName, basePath);
            mapping.setRestApiId(before.getRestApiId());
            mapping.setStage(before.getStage());
            mapping.setApiType(before.getApiType());
            basePathMappingStore.put(mappingKey(region, domainName, canonicalBasePath(basePath)), mapping);
        }
    }

    /**
     * Stores {@code mapping}, read from the record under {@code storedPath}, under {@code basePath}, and
     * answers the path it is stored under. A mapping that moves keeps its id, pinned before the record
     * leaves the path a legacy id was derived from. A record already at {@code basePath} is replaced,
     * under whichever spelling it was stored (a root record written before writes were canonicalised
     * sits under {@code ""} or {@code "/"}), so a caller that must not replace one checks first. The new
     * record is written before the old one goes, so an interrupted move cannot lose the mapping.
     */
    private String storeMapping(String region, String domainName, String storedPath, BasePathMapping mapping,
                                String basePath) {
        if (basePath.equals(canonicalBasePath(storedPath))) {
            basePathMappingStore.put(mappingKey(region, domainName, storedPath), mapping);
            return storedPath;
        }
        mapping.setApiMappingId(new StoredMapping(storedPath, mapping).apiMappingId());
        mapping.setBasePath(basePath);
        for (String occupied : storedPaths(region, domainName, basePath)) {
            if (!occupied.equals(basePath)) {
                basePathMappingStore.delete(mappingKey(region, domainName, occupied));
            }
        }
        basePathMappingStore.put(mappingKey(region, domainName, basePath), mapping);
        basePathMappingStore.delete(mappingKey(region, domainName, storedPath));
        return basePath;
    }

    /**
     * Refuses a patch operation UpdateBasePathMapping does not take, with AWS's messages (measured,
     * us-east-1, 2026-12-11): only {@code replace}, of {@code /basePath}, {@code /restapiId} or
     * {@code /stage}, spelled so.
     */
    private static void requireBasePathMappingPatch(String path, String op) {
        if (!"/basePath".equals(path) && !"/restapiId".equals(path) && !"/stage".equals(path)) {
            throw UsagePlanLimits.invalidPatchPath(op, path, "Must be one of: " + BASE_PATH_MAPPING_PATCH_PATHS);
        }
        if (!"replace".equals(op)) {
            throw UsagePlanLimits.invalidPatchPath(op, path, "Please choose supported operations");
        }
    }

    /**
     * The path a {@code /basePath} patch moves a mapping to. AWS takes {@code (none)}, and a blank value,
     * for the root, and answers an empty base path, or one with more than one level, as a mapping it
     * cannot find (measured).
     */
    private static String movedBasePath(String value) {
        if (value.isEmpty() || value.contains("/")) {
            throw new AwsException("NotFoundException", "Invalid base path mapping identifier specified", 404);
        }
        return canonicalBasePath(value);
    }

    // ──────────────────────────── Custom Domains and API Mappings (v2) ────────────────────────────
    //
    // A custom domain is one resource in AWS, reachable through both APIs, so the v2 operations read
    // and write the same records the v1 ones do. The rules live here rather than in the controller
    // because CloudFormation's AWS::ApiGatewayV2 types go through them too.

    /** {@code CreateDomainName} through the v2 API, from its request body. */
    public CustomDomain createV2DomainName(String region, Map<String, Object> request) {
        return createDomainName(region, toV1DomainRequest(request));
    }

    /**
     * {@code UpdateDomainName} through the v2 API: a body with a configuration replaces the domain's
     * as {@link #replaceV2DomainConfiguration} does. One without changes nothing, after the same
     * refusals: of what Floci does not emulate, and of an edge-optimized domain, which the v2 API
     * does not manage.
     */
    public CustomDomain updateV2DomainName(String region, String domainName, Map<String, Object> request) {
        if (request.get("domainNameConfigurations") != null) {
            return replaceV2DomainConfiguration(region, domainName, request);
        }
        rejectUnemulatedDomainInputs(request, Map.of());
        CustomDomain domain = getDomainName(region, domainName);
        requireRegionalDomain(domain);
        return domain;
    }

    /**
     * Drives a domain's configuration to the one in a v2 {@code CreateDomainName} body, validated the
     * same way. This is what an update of {@code DomainNameConfigurations} does on AWS: the list is
     * replaced as a whole, so a certificate the body leaves out is cleared and a security policy it
     * leaves out takes the {@code TLS_1_2} default. The domain is regional, so its certificate goes to
     * the regional fields, and one left in the edge-optimized fields by an earlier v2 write is
     * cleared with the rest. Tags are not touched.
     */
    public CustomDomain replaceV2DomainConfiguration(String region, String domainName,
                                                     Map<String, Object> request) {
        Map<String, Object> v1Request = toV1DomainRequest(request);
        String securityPolicy = (String) v1Request.getOrDefault("securityPolicy", TLS_1_2);
        synchronized (domainNameLock) {
            CustomDomain domain = getDomainName(region, domainName);
            requireRegionalDomain(domain);
            if (!Objects.equals(securityPolicy, domain.getSecurityPolicy())) {
                requireMappingsAllowSecurityPolicy(region, domainName, securityPolicy);
            }
            domain.setCertificateArn(null);
            domain.setCertificateName(null);
            domain.setRegionalCertificateArn((String) v1Request.get("regionalCertificateArn"));
            domain.setRegionalCertificateName((String) v1Request.get("regionalCertificateName"));
            domain.setSecurityPolicy(securityPolicy);
            applyEndpointType(domain, endpointTypeOf(v1Request), region);
            domainStore.put(domainKey(region, domainName), domain);
            return domain;
        }
    }

    /**
     * Flattens a v2 {@code CreateDomainName} body onto the keys the shared custom-domain store is
     * written with, after refusing what floci does not emulate.
     */
    private static Map<String, Object> toV1DomainRequest(Map<String, Object> request) {
        // HTTP APIs require exactly one configuration, where the REST API takes none at all. It has
        // to be an object: a scalar or a list there is still a body AWS would not have accepted.
        if (!(request.get("domainNameConfigurations") instanceof List<?> configurations)
                || configurations.size() != 1
                || !(configurations.getFirst() instanceof Map<?, ?> configuration)) {
            throw new AwsException("BadRequestException",
                    "Invalid input. Expected one domain name configuration", 400);
        }
        if ("EDGE".equals(configuration.get("endpointType"))) {
            throw new AwsException("BadRequestException", V2_EDGE_ENDPOINT_TYPE_MESSAGE, 400);
        }
        rejectUnemulatedDomainInputs(request, configuration);
        Map<String, Object> v1Request = new HashMap<>();
        v1Request.put("domainName", request.get("domainName"));
        copyIfPresent(request, v1Request, "tags", "tags");
        // An HTTP API domain is regional: API Gateway creates or keeps any other endpoint type it is
        // given, PRIVATE or one it does not know, as REGIONAL (measured, eu-west-1, 2026-10-04). Its
        // certificate is the regional one, which the v1 API reports as regionalCertificateArn.
        copyIfPresent(configuration, v1Request, "certificateArn", "regionalCertificateArn");
        copyIfPresent(configuration, v1Request, "certificateName", "regionalCertificateName");
        v1Request.put("endpointConfiguration", Map.of("types", List.of("REGIONAL")));
        copyIfPresent(configuration, v1Request, "securityPolicy", "securityPolicy");
        return v1Request;
    }

    /**
     * Refuses the parts of a domain that floci does not emulate, rather than accepting them and
     * answering with a domain that behaves differently from the one that was asked for.
     */
    private static void rejectUnemulatedDomainInputs(Map<String, Object> request, Map<?, ?> configuration) {
        Object routingMode = request.get("routingMode");
        if (routingMode != null && !"API_MAPPING_ONLY".equals(routingMode)) {
            throw new AwsException("BadRequestException",
                    "Only API_MAPPING_ONLY routing is supported", 400);
        }
        if (request.get("mutualTlsAuthentication") != null) {
            throw new AwsException("BadRequestException",
                    "Mutual TLS authentication is not supported", 400);
        }
        Object ipAddressType = configuration.get("ipAddressType");
        if (ipAddressType != null && !"ipv4".equals(ipAddressType)) {
            throw new AwsException("BadRequestException",
                    "Only the ipv4 address type is supported", 400);
        }
        if (configuration.get("ownershipVerificationCertificateArn") != null) {
            throw new AwsException("BadRequestException",
                    "Ownership verification certificates are not supported", 400);
        }
    }

    private static void copyIfPresent(Map<?, ?> source, Map<String, Object> target, String from, String to) {
        Object value = source.get(from);
        if (value != null) {
            target.put(to, value);
        }
    }

    /** A v2 API mapping: the base path mapping record, with the base path it is stored under. */
    public record StoredMapping(String storedPath, BasePathMapping mapping) {

        /** The id stored on the record, or for a record persisted before ids were stored, the derived one. */
        public String apiMappingId() {
            return mapping.getApiMappingId() != null
                    ? mapping.getApiMappingId()
                    : ApiGatewayService.apiMappingId(storedPath);
        }
    }

    /** What a mapping routes to: an API, one of its stages, and the type of API it is routed as. */
    private record MappingTarget(String apiId, String stage, String apiType) {}

    /** The mappings of a domain, refused for an edge-optimized one as AWS refuses every v2 call on it. */
    public List<StoredMapping> getApiMappings(String region, String domainName) {
        requireRegionalDomain(getDomainName(region, domainName));
        List<StoredMapping> mappings = new ArrayList<>();
        basePathMappingsByStoredPath(region, domainName)
                .forEach((storedPath, mapping) -> mappings.add(new StoredMapping(storedPath, mapping)));
        return mappings;
    }

    /**
     * Creates a v2 API mapping, stored as a base path mapping that remembers the type of API it
     * routes to.
     */
    public StoredMapping createApiMapping(String region, String domainName, String apiMappingKey,
                                          String apiId, String stage) {
        return createApiMapping(region, domainName, apiMappingKey, apiId, stage, Set.of());
    }

    /**
     * As above, with ids the new mapping must not be given. A caller that still tracks a mapping on
     * another domain under one of them would otherwise hold two mappings it cannot tell apart; on
     * AWS a new mapping never takes the id of another.
     */
    public StoredMapping createApiMapping(String region, String domainName, String apiMappingKey,
                                          String apiId, String stage, Set<String> excludedIds) {
        // A mapping to an API or stage that does not exist would route nowhere, so AWS refuses it
        // rather than answering 201 with something unusable.
        requireValidApiMappingKey(apiMappingKey, false);
        synchronized (domainNameLock) {
            MappingTarget target = requireMappingTarget(region, apiId, stage);
            String basePath = canonicalBasePath(apiMappingKey);
            requireMappingAllowed(getDomainName(region, domainName), basePath, target.apiType());
            requireApiMappingKeyFree(region, domainName, basePath);

            Map<String, Object> v1Request = new HashMap<>();
            v1Request.put("restApiId", target.apiId());
            v1Request.put("stage", target.stage());
            v1Request.put("basePath", basePath);
            return new StoredMapping(basePath,
                    createBasePathMapping(region, domainName, v1Request, target.apiType(), excludedIds));
        }
    }

    /**
     * The v2 {@code UpdateApiMapping} from its request body: what the body leaves out keeps its value,
     * as on AWS. The values it keeps are read under the lock the update takes, so two updates naming
     * different fields of one mapping cannot write back each other's old values.
     */
    public StoredMapping updateApiMapping(String region, String domainName, String apiMappingId,
                                          Map<String, Object> request) {
        synchronized (domainNameLock) {
            StoredMapping current = getApiMapping(region, domainName, apiMappingId);
            String currentKey = canonicalBasePath(current.storedPath());
            String apiMappingKey = request.containsKey("apiMappingKey")
                    ? Objects.toString(request.get("apiMappingKey"), null)
                    : ("(none)".equals(currentKey) ? null : currentKey);
            String apiId = Objects.toString(request.get("apiId"), current.mapping().getRestApiId());
            String stage = Objects.toString(request.get("stage"), current.mapping().getStage());
            return updateApiMapping(region, domainName, apiMappingId, apiMappingKey, apiId, stage);
        }
    }

    /**
     * Points a v2 API mapping at a new key, API and stage, the v2 {@code UpdateApiMapping}. The id
     * names the mapping rather than its key, so it stays with the record when the key changes, as on
     * AWS.
     */
    public StoredMapping updateApiMapping(String region, String domainName, String apiMappingId,
                                          String apiMappingKey, String apiId, String stage) {
        requireValidApiMappingKey(apiMappingKey, true);
        synchronized (domainNameLock) {
            MappingTarget target = requireMappingTarget(region, apiId, stage);
            String basePath = canonicalBasePath(apiMappingKey);
            CustomDomain domain = getDomainName(region, domainName);
            StoredMapping found = getApiMapping(region, domainName, apiMappingId);
            requireMappingAllowed(domain, basePath, target.apiType());
            requireProtocolTypesCompatible(region, domainName, target.apiType(), found.storedPath());
            BasePathMapping mapping = found.mapping();
            if (!basePath.equals(canonicalBasePath(found.storedPath()))) {
                requireApiMappingKeyFree(region, domainName, basePath);
            }
            mapping.setRestApiId(target.apiId());
            mapping.setStage(target.stage());
            mapping.setApiType(target.apiType());
            return new StoredMapping(storeMapping(region, domainName, found.storedPath(), mapping, basePath), mapping);
        }
    }

    /**
     * The API and stage a v2 API mapping points at. AWS takes a REST API here as well as an HTTP or
     * WebSocket API, which is how a REST API gets a mapping with more than one level, and refuses an
     * API or stage that does not exist rather than creating a mapping that routes nowhere. A v2 API
     * answers first, as it did before REST APIs were accepted.
     */
    private MappingTarget requireMappingTarget(String region, String apiId, String stageName) {
        String apiType = v2ApiType(region, apiId);
        boolean restApi = apiType == null && restApiExists(region, apiId);
        if (apiType == null && !restApi) {
            throw new AwsException("BadRequestException", "Invalid API identifier specified: " + apiId, 400);
        }
        if (restApi) {
            requireRestStage(region, apiId, stageName);
        } else {
            try {
                apiGatewayV2Service.getStage(region, apiId, stageName);
            } catch (AwsException e) {
                throw new AwsException("BadRequestException", INVALID_STAGE_IDENTIFIER, 400);
            }
        }
        return new MappingTarget(apiId, stageName, restApi ? REST_API_TYPE : apiType);
    }

    /** Refuses a stage the REST API does not have, with the message AWS gives a mapping to one. */
    private void requireRestStage(String region, String apiId, String stageName) {
        try {
            getStage(region, apiId, stageName);
        } catch (AwsException e) {
            throw new AwsException("BadRequestException", INVALID_STAGE_IDENTIFIER, 400);
        }
    }

    /**
     * The v1 base path mapping calls map only a REST API that exists, to a stage of it that exists when
     * they name one (measured, us-east-1, 2026-12-11). No stage, or {@code (none)}, leaves the stage to
     * the request path, as the API reference documents. AWS refuses an HTTP or WebSocket API there, even
     * on a domain with no other mapping and for a PATCH of only the stage of a mapping the v2 API made to
     * one, even one that sets the stage or API the mapping already has (measured, us-east-1, 2026-12-12). An
     * id that also names a REST API, which only an overridden id can do, is that REST API here.
     */
    private void requireRestApiTarget(String region, String apiId, String stageName) {
        boolean restApi = restApiExists(region, apiId);
        if (!restApi && v2ApiType(region, apiId) != null) {
            throw new AwsException("BadRequestException", V1_MAPPING_OF_V2_API_MESSAGE, 400);
        }
        if (!restApi) {
            throw new AwsException("BadRequestException", "Invalid REST API identifier specified", 400);
        }
        if (stageName != null && !stageName.isEmpty() && !"(none)".equals(stageName)) {
            requireRestStage(region, apiId, stageName);
        }
    }

    private String v2ApiType(String region, String apiId) {
        try {
            return apiGatewayV2Service.getApi(region, apiId).getProtocolType();
        } catch (AwsException notAV2Api) {
            LOG.debugv("{0} is not an HTTP or WebSocket API in {1}: {2}", apiId, region, notAV2Api.getMessage());
            return null;
        }
    }

    private boolean restApiExists(String region, String apiId) {
        try {
            getRestApi(region, apiId);
            return true;
        } catch (AwsException notARestApi) {
            LOG.debugv("{0} is not a REST API in {1}: {2}", apiId, region, notARestApi.getMessage());
            return false;
        }
    }

    /**
     * Refuses an API mapping key that API Gateway refuses, with its messages (measured, eu-west-1,
     * 2026-10-04). No key or an empty one is the root mapping, and so is a key of whitespace only
     * on a create; an update refuses that one.
     */
    private static void requireValidApiMappingKey(String apiMappingKey, boolean update) {
        if (apiMappingKey == null || apiMappingKey.isEmpty()) {
            return;
        }
        if (apiMappingKey.isBlank()) {
            if (update) {
                throw new AwsException("BadRequestException", MAPPING_KEY_SLASHES_MESSAGE, 400);
            }
            return;
        }
        if (apiMappingKey.length() > MAX_API_MAPPING_KEY_LENGTH) {
            throw new AwsException("BadRequestException",
                    "ApiMapping key length must be under " + MAX_API_MAPPING_KEY_LENGTH + " characters.", 400);
        }
        if (apiMappingKey.endsWith("/")) {
            throw new AwsException("BadRequestException", "API mapping key should not end with a '/'.", 400);
        }
        if (apiMappingKey.startsWith("/") || apiMappingKey.contains("//")) {
            throw new AwsException("BadRequestException", MAPPING_KEY_SLASHES_MESSAGE, 400);
        }
        if (!API_MAPPING_KEY.matcher(apiMappingKey).matches()) {
            throw new AwsException("BadRequestException",
                    "An API mapping key may contain only letters, numbers and one of $-_.+!*'(), characters.", 400);
        }
    }

    /**
     * The restrictions AWS puts on an API mapping's domain: only a regional domain is reachable
     * through the v2 API, and an HTTP API or a key with more than one level needs a domain on the
     * TLS 1.2 security policy.
     */
    private static void requireMappingAllowed(CustomDomain domain, String basePath, String apiType) {
        requireRegionalDomain(domain);
        boolean root = "(none)".equals(basePath);
        if (!TLS_1_2.equals(securityPolicyOf(domain))) {
            if ("HTTP".equals(apiType)) {
                throw new AwsException("BadRequestException",
                        "HTTP APIs can only be mapped to a regional custom domain name with the TLS 1.2 security policy",
                        400);
            }
            if (!root && basePath.contains("/")) {
                throw new AwsException("BadRequestException",
                        "API mappings with multiple levels require a regional custom domain name with the TLS 1.2 "
                                + "security policy", 400);
            }
        }
    }

    private static void requireRegionalDomain(CustomDomain domain) {
        if ("EDGE".equals(domain.getEndpointConfigurationType())) {
            throw new AwsException("BadRequestException", V2_EDGE_DOMAIN_MESSAGE, 400);
        }
    }

    /**
     * A domain whose mappings need TLS 1.2, an HTTP API or a key with more than one level, cannot be
     * moved to another security policy: the mappings AWS accepted would no longer be allowed on it.
     */
    private void requireMappingsAllowSecurityPolicy(String region, String domainName, String securityPolicy) {
        if (TLS_1_2.equals(securityPolicy == null ? TLS_1_2 : securityPolicy)) {
            return;
        }
        for (Map.Entry<String, BasePathMapping> entry : basePathMappingsByStoredPath(region, domainName).entrySet()) {
            String basePath = canonicalBasePath(entry.getKey());
            if ("HTTP".equals(entry.getValue().getApiType())
                    || (!"(none)".equals(basePath) && basePath.contains("/"))) {
                throw new AwsException("BadRequestException", "Custom domain name " + domainName
                        + " has HTTP API mappings or API mappings with multiple levels, which require the TLS 1.2 "
                        + "security policy", 400);
            }
        }
    }

    /**
     * AWS keeps WebSocket APIs off a custom domain name that an HTTP or REST API is mapped to, and the
     * other way round. {@code ignoredStoredPath} is the mapping being changed, if any. A record
     * persisted before mappings remembered their API type is not held against either.
     */
    private void requireProtocolTypesCompatible(String region, String domainName, String apiType,
                                                String ignoredStoredPath) {
        boolean webSocket = "WEBSOCKET".equals(apiType);
        for (Map.Entry<String, BasePathMapping> entry : basePathMappingsByStoredPath(region, domainName).entrySet()) {
            String otherType = entry.getValue().getApiType();
            if (otherType == null || entry.getKey().equals(ignoredStoredPath)) {
                continue;
            }
            if (webSocket != "WEBSOCKET".equals(otherType)) {
                throw new AwsException("BadRequestException",
                        "WebSocket APIs can't be mapped to the same custom domain name as an HTTP API or REST API",
                        400);
            }
        }
    }

    private static String securityPolicyOf(CustomDomain domain) {
        return domain.getSecurityPolicy() == null ? TLS_1_2 : domain.getSecurityPolicy();
    }

    /** Whichever spelling an earlier record was written under, "" and an omitted key are one key. */
    private void requireApiMappingKeyFree(String region, String domainName, String basePath) {
        if (!storedPaths(region, domainName, basePath).isEmpty()) {
            throw new AwsException("ConflictException",
                    "ApiMapping key already exists for this domain name", 409);
        }
    }

    /**
     * The paths records of {@code basePath} are stored under on the domain: the canonical one, and for the
     * root also {@code ""} or {@code "/"}, where writes before canonicalisation left a root record.
     */
    private List<String> storedPaths(String region, String domainName, String basePath) {
        return basePathMappingsByStoredPath(region, domainName).keySet().stream()
                .filter(existing -> canonicalBasePath(existing).equals(basePath))
                .toList();
    }

    public StoredMapping getApiMapping(String region, String domainName, String apiMappingId) {
        requireRegionalDomain(getDomainName(region, domainName));
        return basePathMappingsByStoredPath(region, domainName).entrySet().stream()
                .map(entry -> new StoredMapping(entry.getKey(), entry.getValue()))
                .filter(stored -> stored.apiMappingId().equals(apiMappingId))
                .findFirst()
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Unable to find ApiMapping with ID " + apiMappingId, 404));
    }

    /**
     * The id a new mapping on {@code basePath} is given: the one derived from the path, so a mapping
     * gets the id it always had, unless a mapping whose key changed since it was created still holds
     * it, or the caller excludes it. Then a numbered variant, so no two mappings on a domain share one.
     */
    private String unusedApiMappingId(String region, String domainName, String basePath, Set<String> excludedIds) {
        Set<String> taken = new HashSet<>(excludedIds);
        basePathMappingsByStoredPath(region, domainName)
                .forEach((storedPath, mapping) -> taken.add(new StoredMapping(storedPath, mapping).apiMappingId()));
        String derived = apiMappingId(basePath);
        String id = derived;
        for (int n = 2; taken.contains(id); n++) {
            id = derived + "-" + n;
        }
        return id;
    }

    public void deleteApiMapping(String region, String domainName, String apiMappingId) {
        // Deleted by the path the selected record is stored under, so the record that answered the
        // lookup is the record that goes. The lookup and the delete hold the domain lock together, so
        // a v1 move cannot put another mapping under that path in between.
        synchronized (domainNameLock) {
            StoredMapping found = getApiMapping(region, domainName, apiMappingId);
            deleteBasePathMappingRecord(region, domainName, found.storedPath());
        }
    }

    /**
     * Derives a mapping id from the path the mapping is stored under. A new mapping is given this id
     * and stores it, so the id outlives a later change of key; a record persisted before ids were
     * stored is still read under it. The base path is encoded rather than hashed: two base paths
     * sharing a hash would share an id, and a read or delete by that id would pick between them.
     */
    public static String apiMappingId(String storedPath) {
        // Encoded from the key the record is stored under: not its canonical form, and not the
        // record's own field, which BasePathMapping normalises on construction. State written
        // before writes were canonicalised can sit under "" or "/" beside "(none)", and reading
        // identity from anywhere but the key hands several records one id for a read or a delete
        // to choose between. The prefix keeps an empty stored path from producing an empty id.
        return "m" + HexFormat.of().formatHex(
                (storedPath == null ? "" : storedPath).getBytes(StandardCharsets.UTF_8));
    }

    /** The certificate a v2 domain configuration reports, see {@link #v2CertificateIsRegional}. */
    public static String v2CertificateArn(CustomDomain domain) {
        return v2CertificateIsRegional(domain) ? domain.getRegionalCertificateArn() : domain.getCertificateArn();
    }

    /** The certificate name a v2 domain configuration reports, see {@link #v2CertificateIsRegional}. */
    public static String v2CertificateName(CustomDomain domain) {
        return v2CertificateIsRegional(domain) ? domain.getRegionalCertificateName() : domain.getCertificateName();
    }

    /**
     * The v1 model keeps an edge-optimized domain's certificate apart from a regional one's, and the
     * v2 API reports whichever the domain uses. A regional domain the v2 API wrote before its
     * certificate went to the regional fields still holds it in the edge-optimized ones, so those
     * answer while the regional ones are empty.
     */
    private static boolean v2CertificateIsRegional(CustomDomain domain) {
        return !"EDGE".equals(domain.getEndpointConfigurationType())
                && (domain.getRegionalCertificateArn() != null || domain.getRegionalCertificateName() != null);
    }

    // ──────────────────────────── Custom Domain Resolution ────────────────────────────

    public record CustomDomainRoute(String accountId, String region, String domainName) {}

    public record DomainDnsTarget(String hostedZoneId) {}

    /** Read the actual target across owners; a DNS query has no management account. */
    public Optional<DomainDnsTarget> findDomainDnsTarget(String target) {
        if (target == null) {
            return Optional.empty();
        }
        String normalized = target.endsWith(".") ? target.substring(0, target.length() - 1) : target;
        List<DomainDnsTarget> matches = domainStore.scanAllAccountEntries(key -> true).stream()
                .map(AccountAwareStorageBackend.AccountEntry::value)
                .filter(domain -> "REGIONAL".equals(domain.getEndpointConfigurationType())
                        ? normalized.equalsIgnoreCase(domain.getRegionalDomainName())
                        : "EDGE".equals(domain.getEndpointConfigurationType())
                                && normalized.equalsIgnoreCase(domain.getDistributionDomainName()))
                .map(domain -> new DomainDnsTarget("REGIONAL".equals(domain.getEndpointConfigurationType())
                        ? domain.getRegionalHostedZoneId() : domain.getDistributionHostedZoneId())).toList();
        if (matches.size() > 1) {
            throw new AwsException("ConflictException", "Custom domain DNS target is ambiguous", 409);
        }
        return matches.stream().findFirst();
    }

    /**
     * The custom domain a request's {@code Host} names, by its regional hostname
     * ({@code {domain}.regional.local}) or by its own name, a port and letter case ignored.
     *
     * @return the domain's routing scope if found, or null if no domain matches
     */
    public CustomDomainRoute findDomainByHost(String host) {
        if (isOwnHost(host)) {
            return null;
        }
        String hostname = RequestHost.withoutPort(host);
        CustomDomainRoute domain = findDomainByRegionalHostname(hostname);
        return domain != null ? domain : findDomainByName(hostname);
    }

    /** Whether {@code host} is one of Floci's own names, which no custom domain may take. */
    boolean isOwnHost(String host) {
        return RequestHost.isOwnName(host, config);
    }

    /**
     * Resolves a custom domain by its regionalDomainName (e.g., "my-domain.regional.local").
     * Derives the domain name from the regionalDomainName and performs a key-based lookup,
     * letter case ignored as {@link #findDomainByName} ignores it.
     *
     * @return the domain's routing scope if found, or null if no domain matches
     */
    public CustomDomainRoute findDomainByRegionalHostname(String regionalDomainName) {
        String domainName = domainNameOfRegional(regionalDomainName);
        return domainName == null ? null : findDomainByName(domainName);
    }

    /**
     * Resolves data-plane ownership before the caller's account context is initialized.
     * Management reads keep their account-scoped lookup. A host name is matched regardless of
     * letter case, as DNS matches it, and the route carries the domain's name as stored.
     *
     * @return the domain's routing scope if found, or null if no domain matches
     */
    public CustomDomainRoute findDomainByName(String domainName) {
        String keySuffix = "::" + domainName;
        List<AccountAwareStorageBackend.AccountEntry<CustomDomain>> matches = domainEntries(key -> key.regionMatches(
                true, key.length() - keySuffix.length(), keySuffix, 0, keySuffix.length()));
        if (matches.size() > 1) {
            // Names that differ only in letter case are distinct domains to the management API.
            List<AccountAwareStorageBackend.AccountEntry<CustomDomain>> exact = matches.stream()
                    .filter(entry -> entry.key().endsWith(keySuffix)).toList();
            matches = exact.isEmpty() ? matches : exact;
        }
        if (matches.size() > 1) {
            throw new AwsException("ConflictException",
                    "Custom domain '" + domainName + "' is ambiguous across accounts or regions", 409);
        }
        if (matches.isEmpty()) {
            return null;
        }
        AccountAwareStorageBackend.AccountEntry<CustomDomain> entry = matches.getFirst();
        int delimiter = entry.key().indexOf("::");
        if (delimiter <= 0) {
            throw new IllegalStateException("Invalid custom domain storage key: " + entry.key());
        }
        return new CustomDomainRoute(entry.accountId(), entry.key().substring(0, delimiter),
                entry.key().substring(delimiter + 2));
    }

    /**
     * The custom domains, in any account or region, whose regionalDomainName is this name. DNS
     * resolves outside any request, so this reads every account rather than the caller's.
     */
    public List<CustomDomain> findDomainsByRegionalDomainName(String regionalDomainName) {
        String normalized = regionalDomainName.toLowerCase(Locale.ROOT);
        String domainName = domainNameOfRegional(normalized);
        if (domainName == null) {
            return List.of();
        }
        String keySuffix = "::" + domainName;
        return domainEntries(key -> key.toLowerCase(Locale.ROOT).endsWith(keySuffix)).stream()
                .map(AccountAwareStorageBackend.AccountEntry::value)
                .filter(domain -> normalized.equalsIgnoreCase(domain.getRegionalDomainName()))
                .toList();
    }

    private static String domainNameOfRegional(String regionalDomainName) {
        String suffix = ".regional.local";
        int nameLength = regionalDomainName.length() - suffix.length();
        if (nameLength <= 0 || !regionalDomainName.regionMatches(true, nameLength, suffix, 0, suffix.length())) {
            return null;
        }
        return regionalDomainName.substring(0, nameLength);
    }

    private List<AccountAwareStorageBackend.AccountEntry<CustomDomain>> domainEntries(Predicate<String> matchesKey) {
        // Every request of every service gets here, and scanAllAccountEntries copies every key.
        if (domainStore.scanRaw(matchesKey).isEmpty()) {
            return List.of();
        }
        return domainStore.scanAllAccountEntries(matchesKey);
    }

    /**
     * The certificate that a custom domain names. {@code region} is the one that the certificate has to be in, the
     * domain's own; null for an edge-optimized domain, whose certificate lies where the distributions take theirs.
     */
    record DomainCertificate(CustomDomainRoute domain, String region, String arn) {}

    /** What the custom domain of this name answers with, or empty for another name. */
    Optional<DomainCertificate> certificateOfDomain(String domainName) {
        CustomDomainRoute route = findDomainByName(domainName);
        return route == null ? Optional.empty()
                : domainStore.getForAccount(route.accountId(), domainKey(route.region(), route.domainName()))
                        .map(domain -> new DomainCertificate(route, "EDGE".equals(domain.getEndpointConfigurationType())
                                ? null : route.region(), v2CertificateArn(domain)));
    }

    /** Every API mapping of a custom domain, read in the domain owner's account. */
    public List<BasePathMapping> domainMappings(CustomDomainRoute domain) {
        String mappingPrefix = domainKey(domain.region(), domain.domainName()) + "::";
        return basePathMappingStore.scanForAccount(domain.accountId(), key -> key.startsWith(mappingPrefix));
    }

    /**
     * Resolves the base path mapping for a given domain and request path.
     * Uses longest-prefix matching on the base path.
     *
     * @param domain the exact custom domain owner and region
     * @param requestPath the incoming request path (e.g., "/v1/items/123")
     * @return the matching BasePathMapping, or null if none matches
     */
    public BasePathMapping resolveBasePathMapping(CustomDomainRoute domain, String requestPath) {
        List<BasePathMapping> allMappings = domainMappings(domain);

        if (allMappings.isEmpty()) {
            return null;
        }

        // Find the best match using longest-prefix matching
        BasePathMapping bestMatch = null;
        int bestLength = -1;

        for (BasePathMapping mapping : allMappings) {
            String basePath = mapping.getBasePath();
            if ("(none)".equals(basePath)) {
                // Catch-all mapping — matches if no better mapping exists
                if (bestLength < 0) {
                    bestMatch = mapping;
                    bestLength = 0;
                }
            } else {
                String prefix = "/" + basePath;
                if (requestPath.equals(prefix) || requestPath.startsWith(prefix + "/")) {
                    if (basePath.length() > bestLength) {
                        bestMatch = mapping;
                        bestLength = basePath.length();
                    }
                }
            }
        }

        return bestMatch;
    }

    /**
     * Returns the remaining path after stripping the matched base path prefix.
     */
    public String stripBasePath(String requestPath, BasePathMapping mapping) {
        String basePath = mapping.getBasePath();
        if ("(none)".equals(basePath)) {
            return requestPath;
        }
        String prefix = "/" + basePath;
        if (requestPath.equals(prefix)) {
            return "/";
        }
        return requestPath.substring(prefix.length());
    }

    // ──────────────────────────── Update Methods ────────────────────────────

    public synchronized RestApi updateRestApi(String region, String apiId,
                                              List<Map<String, String>> patchOperations) {
        RestApi api = getRestApi(region, apiId);
        if (patchOperations != null) {
            patchOperations.forEach(ApiGatewayService::requireRestApiPatch);
            // Worked out before anything is set: the store hands back the live API, and a rejected
            // endpoint change, API key source or binary media type must leave it as it was.
            EndpointConfiguration endpointConfiguration = patchEndpointConfiguration(api, patchOperations, region);
            List<String> binaryMediaTypes = patchBinaryMediaTypes(api.getBinaryMediaTypes(), patchOperations);
            for (Map<String, String> op : patchOperations) {
                if (!"replace".equals(op.get("op"))) {
                    continue;
                }
                if ("/apiKeySource".equals(op.get("path"))) {
                    apiKeySource(op.get("value"));
                } else if (MIN_COMPRESSION_PATH.equals(op.get("path")) && !clearsCompression(op.get("value"))) {
                    minimumCompressionSize(op.get("value"));
                } else if (DISABLE_EXECUTE_API_PATH.equals(op.get("path"))) {
                    booleanValue("disableExecuteApiEndpoint", op.get("value"));
                } else if ("/policy".equals(op.get("path")) && op.get("value") != null) {
                    resourcePolicy(op.get("value"));
                } else if (SECURITY_POLICY_PATH.equals(op.get("path")) && !clearsSetting(op.get("value"))) {
                    securityPolicy(op.get("value"));
                } else if (ENDPOINT_ACCESS_MODE_PATH.equals(op.get("path")) && !clearsSetting(op.get("value"))) {
                    requireEndpointAccessMode(op.get("value"));
                }
            }
            for (Map<String, String> op : patchOperations) {
                if (!"replace" .equals(op.get("op"))) {
                    continue;
                }
                String path = op.getOrDefault("path", "");
                String value = op.get("value");
                if ("/name" .equals(path)) {
                    api.setName(value);
                } else if ("/description" .equals(path)) {
                    api.setDescription(value);
                } else if ("/policy" .equals(path)) {
                    // aws_api_gateway_rest_api_policy writes the policy this way, and clears it by
                    // replacing it with an empty string.
                    api.setPolicy(value == null || value.isEmpty() ? null : value);
                } else if ("/apiKeySource" .equals(path)) {
                    // aws_api_gateway_rest_api sends this for a changed api_key_source.
                    api.setApiKeySource(apiKeySource(value));
                } else if (MIN_COMPRESSION_PATH.equals(path)) {
                    // A patch without a value turns compression off, which is how
                    // aws_api_gateway_rest_api clears minimum_compression_size.
                    api.setMinimumCompressionSize(clearsCompression(value) ? null : minimumCompressionSize(value));
                } else if ("/version".equals(path)) {
                    api.setVersion(value);
                } else if (DISABLE_EXECUTE_API_PATH.equals(path)) {
                    api.setDisableExecuteApiEndpoint(booleanValue("disableExecuteApiEndpoint", value));
                } else if (SECURITY_POLICY_PATH.equals(path)) {
                    // A patch without a value leaves the API with no policy chosen, which is how a
                    // stack update puts back an API that had none.
                    api.setSecurityPolicy(clearsSetting(value) ? null : securityPolicy(value));
                } else if (ENDPOINT_ACCESS_MODE_PATH.equals(path)) {
                    api.setEndpointAccessMode(clearsSetting(value) ? null : requireEndpointAccessMode(value));
                }
            }
            if (endpointConfiguration != null) {
                api.setEndpointConfiguration(endpointConfiguration);
            }
            api.setBinaryMediaTypes(binaryMediaTypes);
        }
        apiStore.put(apiKey(region, apiId), api);
        if (patchOperations != null && patchOperations.stream().anyMatch(op -> "/policy".equals(op.get("path")))) {
            keepPolicyPrincipals(region, api);
        }
        return api;
    }

    /**
     * Refuses an operation that does not replace what can only be replaced, the endpoint type included
     * (https://docs.aws.amazon.com/apigateway/latest/api/patch-operations.html#UpdateRestApi-Patch), so that an update
     * leaves the values its caller was checked on.
     */
    private static void requireRestApiPatch(Map<String, String> operation) {
        String path = operation == null ? null : operation.get("path");
        if (path == null) {
            throw new AwsException("BadRequestException", "Invalid patch operation", 400);
        }
        boolean replaces = "replace".equals(operation.get("op"));
        if (REST_API_REPLACED_PATHS.contains(path) && !replaces) {
            throw new AwsException("BadRequestException",
                    "Invalid patch operation specified. Must be one of: [replace]", 400);
        }
        boolean endpoint = path.equals("/" + EPC_KEY) || (path + "/").startsWith(EPC_TYPES_PATH);
        if (endpoint && !(replaces && path.startsWith(EPC_TYPES_PATH))) {
            throw new AwsException("BadRequestException", "Invalid patch path " + path, 400);
        }
    }

    /**
     * The binary media types {@code patchOperations} leave an API with. {@code add}, {@code remove} and
     * {@code replace /binaryMediaTypes/<type>} name the type in the path, escaped as in
     * {@code image~1png}; a {@code replace} carries the new type as its value. A blank type is refused.
     */
    private static List<String> patchBinaryMediaTypes(List<String> current, List<Map<String, String>> patchOperations) {
        List<String> types = new ArrayList<>(current);
        for (Map<String, String> op : patchOperations) {
            String path = op.getOrDefault("path", "");
            if (!path.startsWith(BINARY_MEDIA_TYPES_PATH)) {
                continue;
            }
            String type = unescapeJsonPointer(path.substring(BINARY_MEDIA_TYPES_PATH.length()));
            String operation = op.get("op");
            String value = op.get("value");
            if (type.isBlank() || "replace".equals(operation) && (value == null || value.isBlank())) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            if ("add".equals(operation) && !types.contains(type)) {
                types.add(type);
            } else if ("remove".equals(operation)) {
                types.remove(type);
            } else if ("replace".equals(operation) && types.contains(type)) {
                types.set(types.indexOf(type), value);
            }
        }
        return types.stream().distinct().toList();
    }

    /** True when a {@code /minimumCompressionSize} patch value turns compression off. */
    private static boolean clearsCompression(String value) {
        return clearsSetting(value);
    }

    /** True when a patch value is missing or blank, which takes an optional setting back to unset. */
    private static boolean clearsSetting(String value) {
        return value == null || value.isBlank();
    }

    /**
     * The endpoint configuration {@code patchOperations} leave {@code api} with, or null when none of
     * them touches it. {@code replace /endpointConfiguration/types/<type>} changes the type: the path
     * names the type the API has now, as for a domain name, or its index, {@code 0}, which is what
     * Terraform sends. {@code add} and {@code remove /endpointConfiguration/vpcEndpointIds} associate
     * and disassociate a VPC endpoint.
     */
    private static EndpointConfiguration patchEndpointConfiguration(RestApi api,
                                                                    List<Map<String, String>> patchOperations,
                                                                    String region) {
        EndpointConfiguration current = api.getEndpointConfiguration();
        // An API stored without one is REGIONAL, which is also what GetRestApi reports for it.
        EndpointType currentType = current == null || current.getTypes().isEmpty()
                ? EndpointType.REGIONAL : current.getTypes().getFirst();
        EndpointType type = currentType;
        List<String> vpcEndpointIds = new ArrayList<>(current == null ? List.of() : current.getVpcEndpointIds());
        boolean patched = false;
        for (Map<String, String> op : patchOperations) {
            String operation = op.get("op");
            String path = op.getOrDefault("path", "");
            String value = op.get("value");
            if ("replace".equals(operation) && path.startsWith(EPC_TYPES_PATH)) {
                // An API has exactly one type, so its index is always 0.
                String typeRef = path.substring(EPC_TYPES_PATH.length());
                if (!typeRef.equals(type.name()) && !typeRef.equals("0")) {
                    throw new AwsException("BadRequestException", "Invalid patch path " + path
                            + ": the path must name the API's current endpoint type, " + type
                            + ", or its index, 0", 400);
                }
                type = endpointType(Objects.toString(value, ""));
                patched = true;
            } else if (EPC_VPC_IDS_PATH.equals(path) && value != null) {
                if ("add".equals(operation)) {
                    if (!vpcEndpointIds.contains(value)) {
                        vpcEndpointIds.add(value);
                    }
                    patched = true;
                } else if ("remove".equals(operation)) {
                    vpcEndpointIds.remove(value);
                    patched = true;
                }
            }
        }
        if (type != currentType) {
            requireEndpointTypeAvailable(type.name(), region);
        }
        return patched ? endpointConfigurationOf(type, vpcEndpointIds) : null;
    }

    public synchronized ApiGatewayResource updateResource(String region, String apiId, String resourceId, List<Map<String, String>> patchOperations) {
        if (patchOperations == null) {
            throw new AwsException("BadRequestException", "Invalid patch operation", 400);
        }
        ApiGatewayResource resource = getResource(region, apiId, resourceId);
        // The store hands back live objects, so every op is validated against pending values first and
        // only applied once the whole patch (including the sibling-collision check) is known to be good.
        String newParentId = resource.getParentId();
        String newPathPart = resource.getPathPart();
        for (Map<String, String> op : patchOperations) {
            if (op == null || !op.containsKey("op") || !op.containsKey("path") || !op.containsKey("value")) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            String opStr = op.get("op");
            String path = op.get("path");
            String value = op.get("value");
            if (!"replace".equals(opStr)) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            if (path == null || path.isEmpty()) {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
            if ("/pathPart".equals(path)) {
                if (value == null || value.isEmpty()) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
                newPathPart = value;
            } else if ("/parentId".equals(path)) {
                if (value == null) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
                if (resourceId.equals(value)) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
                if (value.isEmpty()) {
                    if (resource.getParentId() != null) {
                        throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                    }
                } else {
                    try {
                        getResource(region, apiId, value);
                    } catch (AwsException e) {
                        // AWS reports an unknown target parent as a bad request on the patch, not as a
                        // 404 about the resource being patched.
                        throw new AwsException("BadRequestException", "Invalid parentId: " + value, 400);
                    }
                    if (isDescendant(region, apiId, resourceId, value)) {
                        throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                    }
                    newParentId = value;
                }
            } else {
                throw new AwsException("BadRequestException", "Invalid patch operation", 400);
            }
        }
        assertNoSiblingPathCollision(region, apiId, newParentId, newPathPart, resourceId);
        resource.setParentId(newParentId);
        resource.setPathPart(newPathPart);
        recomputePaths(region, apiId);
        resourceStore.put(resourceKey(region, apiId, resourceId), resource);
        return resource;
    }

    /**
     * AWS rejects two children of the same parent sharing a pathPart, because the resulting resources
     * would have identical paths and request routing would become order-dependent.
     */
    private void assertNoSiblingPathCollision(String region, String apiId, String parentId, String pathPart, String selfId) {
        if (parentId == null || pathPart == null || pathPart.isEmpty()) {
            return;
        }
        for (ApiGatewayResource sibling : getResources(region, apiId)) {
            if (selfId != null && selfId.equals(sibling.getId())) {
                continue;
            }
            if (!parentId.equals(sibling.getParentId())) {
                continue;
            }
            if (pathPart.equals(sibling.getPathPart())) {
                throw new AwsException("ConflictException",
                        "Another resource with the same parent already has this name: " + pathPart, 409);
            }
        }
    }

    private boolean isDescendant(String region, String apiId, String resourceId, String parentId) {
        String currentId = parentId;
        while (currentId != null) {
            if (currentId.equals(resourceId)) {
                return true;
            }
            ApiGatewayResource parent = getResource(region, apiId, currentId);
            if (parent == null || parent.getParentId() == null) {
                break;
            }
            currentId = parent.getParentId();
        }
        return false;
    }

    private void recomputePaths(String region, String apiId) {
        List<ApiGatewayResource> allResources = getResources(region, apiId);
        Map<String, ApiGatewayResource> resourceMap = new HashMap<>();
        for (ApiGatewayResource r : allResources) {
            resourceMap.put(r.getId(), r);
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (ApiGatewayResource r : allResources) {
                if (r.getParentId() == null) {
                    if (!"/".equals(r.getPath())) {
                        r.setPath("/");
                        changed = true;
                    }
                } else {
                    ApiGatewayResource parent = resourceMap.get(r.getParentId());
                    if (parent != null) {
                        String newPath = parent.getPath().equals("/") ? "/" + r.getPathPart()
                                : parent.getPath() + "/" + r.getPathPart();
                        if (!newPath.equals(r.getPath())) {
                            r.setPath(newPath);
                            changed = true;
                        }
                    }
                }
            }
        }
        for (ApiGatewayResource r : allResources) {
            resourceStore.put(resourceKey(region, apiId, r.getId()), r);
        }
    }

    // Scalar members: the first set always has a value so it cannot be removed, the second can.
    private static final Set<String> UPDATE_METHOD_REQUIRED_SCALARS = Set.of("/authorizationType", "/apiKeyRequired");
    private static final Set<String> UPDATE_METHOD_OPTIONAL_SCALARS =
            Set.of("/authorizerId", "/requestValidatorId", "/operationName");

    /**
     * The one table of what UpdateMethod patches: whether the apply loop executes this (op, path),
     * or null when the path is not patchable (httpMethod, methodResponses, methodIntegration, unknown).
     */
    private static Boolean updateMethodExecutes(String path, String op) {
        boolean add = "add".equals(op);
        boolean remove = "remove".equals(op);
        boolean replace = "replace".equals(op);
        if (path.startsWith("/requestParameters/")) {
            return add || remove || replace;
        }
        if (path.startsWith("/requestModels/")) {
            return add || remove || replace;
        }
        if (path.startsWith("/authorizationScopes/") && path.length() > "/authorizationScopes/".length()) {
            return add || remove;
        }
        if ("/authorizationScopes".equals(path)) {
            return add || remove || replace;
        }
        if (UPDATE_METHOD_REQUIRED_SCALARS.contains(path)) {
            return add || replace;
        }
        if (UPDATE_METHOD_OPTIONAL_SCALARS.contains(path)) {
            return add || remove || replace;
        }
        return null;
    }

    private List<String> parseAuthorizationScopes(String value) {
        try {
            return value == null || value.isBlank() ? List.of() : JSON.readerFor(new TypeReference<List<String>>() {})
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(value);
        } catch (Exception e) {
            throw new AwsException("BadRequestException", "Invalid authorizationScopes", 400);
        }
    }

    /**
     * Drops a parameter the method stops declaring from its integration's cache keys, every listing of it, as AWS
     * drops it; a mapping of it stays (measured, us-east-1).
     */
    private static void dropCacheKey(MethodConfig method, String parameter) {
        Integration integration = method.getMethodIntegration();
        if (integration != null && integration.getCacheKeyParameters().contains(parameter)) {
            List<String> keys = new ArrayList<>(integration.getCacheKeyParameters());
            keys.removeIf(parameter::equals);
            integration.setCacheKeyParameters(keys);
        }
    }

    public synchronized MethodConfig updateMethod(String region, String apiId, String resourceId, String httpMethod, List<Map<String, String>> patchOperations) {
        MethodConfig method = getMethod(region, apiId, resourceId, httpMethod);
        if (patchOperations != null) {
            String nextAuthType = method.getAuthorizationType();
            String nextAuthorizerId = method.getAuthorizerId();
            boolean touchesAuth = false;
            for (Map<String, String> op : patchOperations) {
                String path = op.get("path") == null ? "" : op.get("path");
                String opType = op.get("op");
                String value = op.get("value");
                touchesAuth |= "/authorizationType".equals(path) || "/authorizerId".equals(path);
                Boolean executed = updateMethodExecutes(path, opType);
                if (executed == null) {
                    throw new AwsException("BadRequestException", "Invalid patch path " + path, 400);
                }
                // Refuse every (op, path) the apply loop below would skip, so nothing is half applied.
                if (!executed) {
                    throw new AwsException("BadRequestException",
                            "Invalid patch operation specified. Must be 'add'|'remove'|'replace'", 400);
                }
                boolean sets = "add".equals(opType) || "replace".equals(opType);
                if (sets && value == null && ("/authorizationType".equals(path) || "/apiKeyRequired".equals(path)
                        || path.startsWith("/requestModels/"))) {
                    throw new AwsException("BadRequestException",
                            "a " + opType + " of " + path + " requires a value", 400);
                }
                if (sets && "/authorizationType".equals(path) && value.isEmpty()) {
                    throw new AwsException("BadRequestException", path + " must not be empty", 400);
                }
                if (sets && "/authorizationType".equals(path)) {
                    requireMethodAuthorizationType(value);
                }
                if (sets) {
                    if ("/authorizationType".equals(path)) {
                        nextAuthType = value;
                    } else if ("/authorizerId".equals(path)) {
                        nextAuthorizerId = value;
                    }
                } else if ("remove".equals(opType) && "/authorizerId".equals(path)) {
                    nextAuthorizerId = null;
                }
                if ("replace".equals(opType) && "/authorizationScopes".equals(path)) {
                    parseAuthorizationScopes(value);
                }
                if ("/authorizationScopes".equals(path) && ("add".equals(opType) || "remove".equals(opType))
                        && (value == null || value.isBlank())) {
                    throw new AwsException("BadRequestException",
                            "a " + opType + " of " + path + " requires a value", 400);
                }
                if (sets && "/requestValidatorId".equals(path) && value != null && !value.isEmpty()) {
                    requireMethodValidator(region, apiId, value, method);
                }
                if ("/apiKeyRequired".equals(path)) {
                    if (value == null || (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value))) {
                        throw new AwsException("BadRequestException", "Invalid boolean value '" + value + "' for apiKeyRequired. Must be 'true' or 'false'", 400);
                    }
                }
                // Checked here, before anything is applied: the method is the live stored object,
                // so a failure halfway through the apply loop would leave earlier ops in place.
                if (path.startsWith("/requestParameters/") && ("add".equals(opType) || "replace".equals(opType))) {
                    validateRequestParameterNames(
                            Map.of(unescapeJsonPointer(path.substring("/requestParameters/".length())), Boolean.TRUE));
                }
            }
            if (touchesAuth && ("CUSTOM".equals(nextAuthType) || "COGNITO_USER_POOLS".equals(nextAuthType))
                    && (nextAuthorizerId == null || nextAuthorizerId.isBlank())) {
                throw new AwsException("BadRequestException", "Invalid authorizer ID specified. Setting the "
                        + "authorization type to CUSTOM or COGNITO_USER_POOLS requires a valid authorizer.", 400);
            }
            for (Map<String, String> op : patchOperations) {
                String opType = op.get("op");
                String path = op.getOrDefault("path", "");
                String value = op.get("value");
                // Terraform patches request parameters and models one entry at a time with
                // add/replace/remove, so those maps are handled before the replace-only members.
                if (path.startsWith("/requestParameters/")) {
                    String name = unescapeJsonPointer(path.substring("/requestParameters/".length()));
                    if ("remove".equals(opType)) {
                        method.getRequestParameters().remove(name);
                        dropCacheKey(method, name);
                    } else if ("add".equals(opType) || "replace".equals(opType)) {
                        method.getRequestParameters().put(name, Boolean.parseBoolean(value));
                    }
                    continue;
                }
                if (path.startsWith("/requestModels/")) {
                    String contentType = unescapeJsonPointer(path.substring("/requestModels/".length()));
                    if ("remove".equals(opType)) {
                        method.getRequestModels().remove(contentType);
                    } else {
                        method.getRequestModels().put(contentType, value);
                    }
                    continue;
                }
                // One scope is addressed either in the path or, as terraform-provider-aws sends it, in value.
                boolean bareScope = "/authorizationScopes".equals(path) && value != null
                        && ("add".equals(opType) || "remove".equals(opType));
                if (bareScope || path.startsWith("/authorizationScopes/")) {
                    String scope = bareScope ? value
                            : unescapeJsonPointer(path.substring("/authorizationScopes/".length()));
                    List<String> scopes = new ArrayList<>(method.getAuthorizationScopes() == null
                            ? List.of() : method.getAuthorizationScopes());
                    if ("remove".equals(opType)) {
                        scopes.remove(scope);
                    } else if ("add".equals(opType) && !scopes.contains(scope)) {
                        scopes.add(scope);
                    }
                    method.setAuthorizationScopes(scopes);
                    continue;
                }
                // add acts as replace on a scalar, and remove clears an optional one.
                String scalar = "remove".equals(opType) ? null : value;
                if ("/authorizationScopes".equals(path)) {
                    if ("replace".equals(opType)) {
                        method.setAuthorizationScopes(parseAuthorizationScopes(value));
                    }
                } else if ("/authorizationType".equals(path)) {
                    method.setAuthorizationType(value);
                } else if ("/apiKeyRequired".equals(path)) {
                    method.setApiKeyRequired(Boolean.parseBoolean(value));
                } else if ("/authorizerId".equals(path)) {
                    method.setAuthorizerId(scalar);
                } else if ("/operationName".equals(path)) {
                    method.setOperationName(scalar == null || scalar.isEmpty() ? null : scalar);
                } else if ("/requestValidatorId".equals(path)) {
                    method.setRequestValidatorId(scalar == null || scalar.isEmpty() ? null : scalar);
                }
            }
        }
        resourceStore.put(resourceKey(region, apiId, resourceId), getResource(region, apiId, resourceId));
        return method;
    }

    public synchronized Integration updateIntegration(String region, String apiId, String resourceId, String httpMethod, List<Map<String, String>> patchOperations) {
        Integration integration = methodIntegration(region, apiId, resourceId, httpMethod);
        if (patchOperations != null) {
            String nextType = integration.getType();
            String nextTransferMode = integration.getResponseTransferMode();
            String nextConnectionType = integration.getConnectionType();
            String nextConnectionId = integration.getConnectionId();
            boolean connectionPatched = false;
            boolean connectionIdPatched = false;
            Map<String, String> nextParameters = new LinkedHashMap<>(integration.getRequestParameters());
            List<String> nextCacheKeys = new ArrayList<>(integration.getCacheKeyParameters());
            boolean mappingsPatched = false;
            List<Map<String, String>> fieldPatches = new ArrayList<>();
            for (Map<String, String> op : patchOperations) {
                String opType = op.get("op");
                String path = op.get("path");
                String value = op.get("value");
                if (path != null && path.startsWith(REQUEST_PARAMETERS_PATH)) {
                    patchRequestParameter(nextParameters, nextCacheKeys, opType,
                            unescapeJsonPointer(path.substring(REQUEST_PARAMETERS_PATH.length())), value);
                    mappingsPatched = true;
                    continue;
                }
                if (path != null && path.startsWith(CACHE_KEY_PARAMETERS_PATH)) {
                    patchCacheKeyParameter(nextCacheKeys, opType,
                            unescapeJsonPointer(path.substring(CACHE_KEY_PARAMETERS_PATH.length())));
                    mappingsPatched = true;
                    continue;
                }
                if (!"add".equals(opType) && !"replace".equals(opType)) {
                    throw new AwsException("BadRequestException", "Invalid operation", 400);
                }
                if (path == null || value == null) {
                    throw new AwsException("BadRequestException", "Path and value must be non-null", 400);
                }
                switch (path) {
                    case "/type":
                        nextType = value;
                        break;
                    case "/httpMethod":
                    case "/uri":
                    case "/passthroughBehavior":
                        break;
                    case "/timeoutInMillis":
                        parseIntegrationTimeout(value);
                        break;
                    case "/responseTransferMode":
                        nextTransferMode = transferMode(value);
                        break;
                    case "/connectionType":
                        if (!"replace".equals(opType)) {
                            throw new AwsException("BadRequestException", "Invalid operation", 400);
                        }
                        nextConnectionType = value;
                        connectionPatched = true;
                        break;
                    case "/connectionId":
                        if (!"replace".equals(opType)) {
                            throw new AwsException("BadRequestException", "Invalid operation", 400);
                        }
                        nextConnectionId = value;
                        connectionPatched = true;
                        connectionIdPatched = true;
                        break;
                    default:
                        throw new AwsException("BadRequestException", "Unsupported path: " + path, 400);
                }
                fieldPatches.add(op);
            }
            // AWS checks every mapping an update leaves, so one whose method parameter UpdateMethod has
            // since removed fails any later update until it is fixed or removed (measured).
            String mappingError = integrationMappingError(getMethod(region, apiId, resourceId, httpMethod),
                    nextParameters, nextCacheKeys);
            if (mappingError != null) {
                throw new AwsException("BadRequestException", mappingError, 400);
            }
            validateTransferMode(nextTransferMode, nextType);
            if (connectionPatched) {
                if ("VPC_LINK".equals(nextConnectionType)) {
                    if (nextConnectionId == null || nextConnectionId.isBlank()
                            || (!VPC_LINK_STAGE_VARIABLE.matcher(nextConnectionId).matches()
                                    && vpcLinkStore.get(vpcLinkKey(region, nextConnectionId)).isEmpty()
                                    && !apiGatewayV2Service.hasVpcLink(region, nextConnectionId))) {
                        throw new AwsException("BadRequestException",
                                "Invalid VPC link identifier specified: " + nextConnectionId, 400);
                    }
                } else if ("INTERNET".equals(nextConnectionType)) {
                    if (connectionIdPatched) {
                        throw new AwsException("BadRequestException",
                                "Connection ID requires VPC_LINK", 400);
                    }
                    nextConnectionId = null;
                } else {
                    throw new AwsException("BadRequestException",
                            "Invalid connection type: " + nextConnectionType, 400);
                }
            }
            for (Map<String, String> op : fieldPatches) {
                String path = op.get("path");
                String value = op.get("value");
                switch (path) {
                    case "/type":
                        integration.setType(value);
                        break;
                    case "/httpMethod":
                        integration.setHttpMethod(value);
                        break;
                    case "/uri":
                        integration.setUri(value);
                        break;
                    case "/passthroughBehavior":
                        integration.setPassthroughBehavior(value);
                        break;
                    case "/timeoutInMillis":
                        integration.setTimeoutInMillis(parseIntegrationTimeout(value));
                        break;
                    case "/responseTransferMode":
                        integration.setResponseTransferMode(transferMode(value));
                        break;
                    case "/connectionType":
                    case "/connectionId":
                        break;
                    default:
                        throw new IllegalStateException("Unreachable: validated above");
                }
            }
            if (connectionPatched) {
                integration.setConnectionType(nextConnectionType);
                integration.setConnectionId(nextConnectionId);
            }
            if (mappingsPatched) {
                integration.setRequestParameters(nextParameters);
                integration.setCacheKeyParameters(nextCacheKeys);
            }
        }
        resourceStore.put(resourceKey(region, apiId, resourceId), getResource(region, apiId, resourceId));
        return integration;
    }

    /**
     * Applies an UpdateIntegration operation to one of the integration's request parameter mappings, as
     * AWS answers it (measured, us-east-1, 2026-12-11): {@code add} sets the mapping whether or not it
     * exists, while {@code replace} and {@code remove} need one to exist. Removing a mapping also drops a cache
     * key that names it, as AWS does.
     */
    private static void patchRequestParameter(Map<String, String> parameters, List<String> cacheKeys, String op,
                                              String name, String value) {
        switch (Objects.requireNonNullElse(op, "")) {
            case "add", "replace" -> {
                if ("replace".equals(op) && !parameters.containsKey(name)) {
                    throw parameterNotFound();
                }
                if (value == null) {
                    throw new AwsException("BadRequestException",
                            invalidMappingExpression("Mapping expression missing source or destination"), 400);
                }
                parameters.put(name, value);
            }
            case "remove" -> {
                if (!parameters.containsKey(name)) {
                    throw parameterNotFound();
                }
                parameters.remove(name);
                cacheKeys.removeIf(name::equals);
            }
            default -> throw new AwsException("BadRequestException", "Invalid operation", 400);
        }
    }

    /**
     * Applies an UpdateIntegration operation to the integration's cache key parameters, as AWS answers it
     * (measured): {@code add} appends the key whatever value comes with it, even one already listed,
     * {@code remove} drops one listing of a key that is there, and {@code replace} is refused.
     */
    private static void patchCacheKeyParameter(List<String> cacheKeys, String op, String name) {
        switch (Objects.requireNonNullElse(op, "")) {
            case "add" -> cacheKeys.add(name);
            case "remove" -> {
                if (!cacheKeys.remove(name)) {
                    throw parameterNotFound();
                }
            }
            case "replace" -> throw new AwsException("BadRequestException", INVALID_CACHE_KEY_PARAMETER, 400);
            default -> throw new AwsException("BadRequestException", "Invalid operation", 400);
        }
    }

    private static AwsException parameterNotFound() {
        return new AwsException("NotFoundException", "Invalid parameter name specified", 404);
    }

    private int parseIntegrationTimeout(Object value) {
        try {
            int timeout = Integer.parseInt(String.valueOf(value));
            if (timeout >= 50) {
                return timeout;
            }
        } catch (NumberFormatException ignored) {
            // Return the same AWS-style error for non-numeric and out-of-range values.
        }
        throw new AwsException("BadRequestException", "Invalid timeout value: " + value, 400);
    }

    private String transferMode(Object value) {
        if (value == null) {
            return "BUFFERED";
        }
        if ("BUFFERED".equals(value) || "STREAM".equals(value)) {
            return (String) value;
        }
        throw new AwsException("BadRequestException", "Invalid response transfer mode: " + value, 400);
    }

    private void validateTransferMode(String mode, String type) {
        if ("STREAM".equals(mode) && !"HTTP_PROXY".equalsIgnoreCase(type)
                && !"AWS_PROXY".equalsIgnoreCase(type)) {
            throw new AwsException("BadRequestException",
                    "Response transfer mode STREAM requires HTTP_PROXY or AWS_PROXY integration type", 400);
        }
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Map<String, String> getTags(String region, String apiId) {
        return getRestApi(region, apiId).getTags();
    }

    /**
     * Both REST API tag writes hold the service's monitor and replace the API's tag map instead of changing it in
     * place, so {@link #storedTags} and a {@code GetTags} in flight copy a map no writer changes.
     */
    public synchronized void tagResource(String region, String apiId, Map<String, String> tags) {
        RestApi api = getRestApi(region, apiId);
        ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags, apiId);
        Map<String, String> merged = new HashMap<>(api.getTags());
        merged.putAll(ReservedTags.stripApiGatewayReservedTags(tags));
        api.setTags(merged);
        apiStore.put(apiKey(region, apiId), api);
    }

    public synchronized void untagResource(String region, String apiId, List<String> tagKeys) {
        RestApi api = getRestApi(region, apiId);
        Map<String, String> remaining = new HashMap<>(api.getTags());
        tagKeys.forEach(remaining::remove);
        api.setTags(remaining);
        apiStore.put(apiKey(region, apiId), api);
    }

    /**
     * The tags API Gateway holds on the caller's REST API, stage, custom domain name, API key, usage plan, client
     * certificate or VPC link the ARN names, in the ARN's Region, the ones its tag operations read; none for an ARN of
     * another account, of no such resource, or naming nothing this service holds. The kind is the first segment of the
     * ARN's resource path, as its format names it. Read in place from each store, no legacy entry moved, under the
     * monitor the REST API's and the stage's tag writes hold; the other kinds' writes replace their maps rather than
     * change them.
     */
    public synchronized Map<String, String> storedTags(String arn) {
        String account = regionResolver.getAccountId();
        return ApiGatewayResourcePath.of(arn, account).flatMap(named -> storedTags(account, named))
                .<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    private Optional<Map<String, String>> storedTags(String account, ApiGatewayResourcePath named) {
        String region = named.region();
        String id = named.id();
        if (named.kind() == ApiGatewayResourceType.REST_API && !named.endsThere()) {
            return AccountAwareStorageBackend.readInAccount(apiStore, account, apiKey(region, id))
                    .flatMap(api -> named.below(ApiGatewayResourceType.STAGE))
                    .flatMap(stage -> stageStore.getForAccount(account, stageKey(region, id, stage)))
                    .map(Stage::getTags);
        }
        if (!named.endsThere()) {
            return Optional.empty();
        }
        return switch (named.kind()) {
            case REST_API -> AccountAwareStorageBackend.readInAccount(apiStore, account, apiKey(region, id))
                    .map(RestApi::getTags);
            case DOMAIN_NAME -> AccountAwareStorageBackend.readInAccount(domainStore, account, domainKey(region, id))
                    .map(CustomDomain::getTags);
            case API_KEY -> AccountAwareStorageBackend.readInAccount(apiKeyStore, account, apiKeyGlobalKey(region, id))
                    .map(ApiKey::getTags);
            case USAGE_PLAN -> AccountAwareStorageBackend.readInAccount(usagePlanStore, account,
                    usagePlanKey(region, id)).map(UsagePlan::getTags);
            case VPC_LINK -> AccountAwareStorageBackend.readInAccount(vpcLinkStore, account, vpcLinkKey(region, id))
                    .map(VpcLink::getTags);
            case CLIENT_CERTIFICATE -> Optional.of(clientCertificates.storedTags(account, region, id));
            case null, default -> Optional.empty();
        };
    }

    /**
     * What the caller's REST API, its stage, authorizer or method, or the custom domain name the ARN names has, named
     * as botocore names the members GetRestApi, GetStage, GetAuthorizer, GetMethod and GetDomainName answer with; empty
     * as {@link #storedTags} is, and read as it reads.
     */
    public synchronized Optional<Object> storedRecord(String arn) {
        String account = regionResolver.getAccountId();
        return ApiGatewayResourcePath.of(arn, account).flatMap(named -> storedRecord(account, named));
    }

    private Optional<Object> storedRecord(String account, ApiGatewayResourcePath named) {
        String region = named.region();
        String id = named.id();
        if (named.kind() == ApiGatewayResourceType.DOMAIN_NAME && named.endsThere()) {
            return AccountAwareStorageBackend.readInAccount(domainStore, account, domainKey(region, id))
                    .map(ApiGatewayService::recordOf);
        }
        Optional<RestApi> api = named.kind() == ApiGatewayResourceType.REST_API
                ? AccountAwareStorageBackend.readInAccount(apiStore, account, apiKey(region, id)) : Optional.empty();
        if (api.isEmpty() || named.endsThere()) {
            return api.map(ApiGatewayService::recordOf);
        }
        Optional<String> stage = named.below(ApiGatewayResourceType.STAGE);
        if (stage.isPresent()) {
            return stageStore.getForAccount(account, stageKey(region, id, stage.get())).map(Object.class::cast);
        }
        Optional<String> authorizer = named.below(ApiGatewayResourceType.AUTHORIZER);
        if (authorizer.isPresent()) {
            return AccountAwareStorageBackend.readInAccount(authorizerStore, account,
                    authorizerKey(region, id, authorizer.get())).map(Object.class::cast);
        }
        List<String> path = named.segments();
        return path.size() == 6 && "resources".equals(path.get(2)) && "methods".equals(path.get(4))
                ? AccountAwareStorageBackend.readInAccount(resourceStore, account, resourceKey(region, id, path.get(3)))
                        .map(resource -> resource.getResourceMethods().get(path.get(5).toUpperCase(Locale.ROOT)))
                : Optional.empty();
    }

    private static Map<String, Object> recordOf(RestApi api) {
        Map<String, Object> record = new HashMap<>();
        record.put("name", api.getName());
        record.put("disableExecuteApiEndpoint", api.isDisableExecuteApiEndpoint());
        record.put("endpointConfiguration", endpointConfigurationOf(api));
        record.put("securityPolicy", api.getSecurityPolicy());
        return record;
    }

    private static Map<String, Object> recordOf(CustomDomain domain) {
        Map<String, Object> truststore = new HashMap<>();
        truststore.put("truststoreUri", domain.getMutualTlsTruststoreUri());
        truststore.put("truststoreVersion", domain.getMutualTlsTruststoreVersion());
        Map<String, Object> record = new HashMap<>();
        record.put("endpointConfiguration",
                Map.of("types", Stream.ofNullable(domain.getEndpointConfigurationType()).toList()));
        record.put("mutualTlsAuthentication", truststore);
        record.put("routingMode", domain.getRoutingMode());
        record.put("securityPolicy", domain.getSecurityPolicy());
        return record;
    }

    /** The endpoint configuration {@code api} is answered with: {@code REGIONAL} where its creation gave none. */
    static EndpointConfiguration endpointConfigurationOf(RestApi api) {
        if (api.getEndpointConfiguration() != null) {
            return api.getEndpointConfiguration();
        }
        EndpointConfiguration regional = new EndpointConfiguration();
        regional.setTypes(List.of(EndpointType.REGIONAL));
        return regional;
    }

    public Map<String, String> getStageTags(String region, String apiId, String stageName) {
        return getStage(region, apiId, stageName).getTags();
    }

    public synchronized void tagStage(String region, String apiId, String stageName, Map<String, String> tags) {
        Stage stage = getStage(region, apiId, stageName);
        stage.getTags().putAll(tags);
        stageStore.put(stageKey(region, apiId, stageName), stage);
    }

    public synchronized void untagStage(String region, String apiId, String stageName, List<String> tagKeys) {
        Stage stage = getStage(region, apiId, stageName);
        tagKeys.forEach(stage.getTags()::remove);
        stageStore.put(stageKey(region, apiId, stageName), stage);
    }

    public Map<String, String> getDomainNameTags(String region, String domainName) {
        synchronized (domainNameLock) {
            Map<String, String> tags = getDomainName(region, domainName).getTags();
            return tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
        }
    }

    /**
     * Both tag writes replace the domain's tag map instead of changing it in place: the store hands
     * out the live object, and a GetDomainName in flight on another thread may be iterating the map
     * it was handed. The lock orders the writers; the fresh map keeps the readers safe.
     */
    public void tagDomainName(String region, String domainName, Map<String, String> tags) {
        ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags);
        synchronized (domainNameLock) {
            CustomDomain domain = getDomainName(region, domainName);
            Map<String, String> merged = domain.getTags() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(domain.getTags());
            merged.putAll(tags);
            domain.setTags(merged);
            domainStore.put(domainKey(region, domainName), domain);
        }
    }

    public void untagDomainName(String region, String domainName, List<String> tagKeys) {
        synchronized (domainNameLock) {
            CustomDomain domain = getDomainName(region, domainName);
            if (domain.getTags() != null) {
                Map<String, String> remaining = new LinkedHashMap<>(domain.getTags());
                tagKeys.forEach(remaining::remove);
                domain.setTags(remaining);
                domainStore.put(domainKey(region, domainName), domain);
            }
        }
    }

    // ──────────────────────────── Resource Explorer 2 ────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        String account = regionResolver.getAccountId();
        List<ExplorerResource> resources = new ArrayList<>();
        for (String key : apiStore.keys()) {
            apiStore.get(key).ifPresent(api -> resources.add(explorerResource(key, account,
                    ApiGatewayResourceType.REST_API.prefix() + api.getId(),
                    "apigateway:restapis", api.getCreatedDate(), api.getTags())));
        }
        for (String key : stageStore.keys()) {
            String[] parts = key.split("::", 3);
            if (parts.length == 3) {
                stageStore.get(key).ifPresent(stage -> resources.add(explorerResource(key, account,
                        ApiGatewayResourceType.REST_API.prefix() + parts[1]
                                + ApiGatewayResourceType.STAGE.prefix() + stage.getStageName(),
                        "apigateway:restapis/stages",
                        stage.getCreatedDate(), stage.getTags())));
            }
        }
        for (String key : apiKeyStore.keys()) {
            apiKeyStore.get(key).ifPresent(apiKey -> resources.add(explorerResource(key, account,
                    ApiGatewayResourceType.API_KEY.prefix() + apiKey.getId(),
                    "apigateway:apikeys", apiKey.getCreatedDate(), apiKey.getTags())));
        }
        for (String key : usagePlanStore.keys()) {
            usagePlanStore.get(key).ifPresent(plan -> resources.add(explorerResource(key, account,
                    ApiGatewayResourceType.USAGE_PLAN.prefix() + plan.getId(),
                    "apigateway:usageplans", 0, plan.getTags())));
        }
        for (String key : domainStore.keys()) {
            domainStore.get(key).ifPresent(domain -> resources.add(explorerResource(key, account,
                    ApiGatewayResourceType.DOMAIN_NAME.prefix() + domain.getDomainName(),
                    "apigateway:domainnames", 0, domain.getTags())));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(
                new SupportedResourceType("apigateway:restapis", "apigateway", true),
                new SupportedResourceType("apigateway:restapis/stages", "apigateway", true),
                new SupportedResourceType("apigateway:apikeys", "apigateway", true),
                new SupportedResourceType("apigateway:usageplans", "apigateway", true),
                new SupportedResourceType("apigateway:domainnames", "apigateway", true));
    }

    /** API Gateway ARNs carry no account: {@code arn:<partition>:apigateway:<region>::<path>}. */
    private static ExplorerResource explorerResource(String storeKey, String account, String path,
                                                     String resourceType, long createdEpochSeconds,
                                                     Map<String, String> tags) {
        String region = storeKey.substring(0, storeKey.indexOf("::"));
        return new ExplorerResource(
                AwsArnUtils.Arn.of("apigateway", region, "", path).toString(),
                resourceType, "apigateway", region, account,
                createdEpochSeconds > 0 ? Instant.ofEpochSecond(createdEpochSeconds) : Instant.now(),
                tags != null ? tags : Map.of());
    }

    // ──────────────────────────── OpenAPI Import ────────────────────────────

    /** Reads only integration assignments, before the shared IAM filter permits any import mutation. */
    @Override
    public List<String> importedRestApiRoles(String document, String region) {
        OpenAPI openAPI;
        try {
            openAPI = parseOpenApiSpec(region, document, false).openAPI();
        } catch (AwsException expected) {
            // The normal import path reports invalid documents; they cannot assign credentials.
            LOG.debugv(expected, "Invalid REST API import has no role assignments");
            return List.of();
        }
        List<String> roles = new ArrayList<>();
        if (openAPI.getComponents() != null && openAPI.getComponents().getSecuritySchemes() != null) {
            for (Map.Entry<String, SecurityScheme> entry : openAPI.getComponents().getSecuritySchemes().entrySet()) {
                Map<String, Object> authorizer = importedAuthorizerDefinition(entry.getValue(), entry.getKey());
                if (authorizer != null
                        && !"cognito_user_pools".equals(importedAuthorizerType(authorizer, entry.getKey()))
                        && authorizer.get("authorizerCredentials") instanceof String credentials) {
                    roles.add(credentials);
                }
            }
        }
        if (openAPI.getPaths() == null) {
            return roles;
        }
        for (Map.Entry<String, PathItem> entry : openAPI.getPaths().entrySet()) {
            PathItem path = entry.getValue();
            for (Operation operation : path.readOperations()) {
                collectImportedIntegrationRole(operation, roles);
            }
            Object any = path.getExtensions() == null ? null
                    : path.getExtensions().get("x-amazon-apigateway-any-method");
            if (any != null) {
                collectImportedIntegrationRole(parseAnyMethodOperation(entry.getKey(), any), roles);
            }
        }
        return roles;
    }

    private static void collectImportedIntegrationRole(Operation operation, List<String> roles) {
        Object extension = operation.getExtensions() == null ? null
                : operation.getExtensions().get("x-amazon-apigateway-integration");
        if (extension instanceof Map<?, ?> integration
                && integration.get("type") instanceof String type
                && ApiGatewayIntegrationTypes.canonical(type) != null
                && integration.get("credentials") instanceof String credentials) {
            roles.add(credentials);
        }
    }

    public synchronized RestApi importRestApi(String region, String specBody) {
        return importRestApi(region, specBody, false, RestApiImportParameters.NONE);
    }

    public synchronized RestApi importRestApi(String region, String specBody, boolean failOnWarnings,
                                              RestApiImportParameters parameters) {
        ParsedOpenApi parsed = parseOpenApiSpec(region, specBody, failOnWarnings);
        OpenAPI openAPI = parsed.openAPI();
        parameters.applyBasePath(openAPI);

        String name = openAPI.getInfo() != null ? openAPI.getInfo().getTitle() : "Imported API";
        String description = openAPI.getInfo() != null ? openAPI.getInfo().getDescription() : null;

        Map<String, Object> request = new HashMap<>();
        request.put("name", name);
        request.put("description", description);
        if (parameters.endpointType() != null) {
            request.put(EPC_KEY, Map.of(EPC_TYPES_KEY, List.of(endpointType(parameters.endpointType()).name())));
        }
        RestApi api = createRestApi(region, request);

        try {
            applyOpenApiSpec(region, api.getId(), openAPI);
            importDocumentation(region, api.getId(), "merge", openAPI, parameters);
            api.setWarnings(parsed.warnings());
            apiStore.put(apiKey(region, api.getId()), api);
            keepImportedPolicyPrincipals(region, api, openAPI);
        } catch (RuntimeException e) {
            // AWS creates nothing when an import fails, and the error carries no id to clean up with.
            restoreRestApi(region, api.getId(), RestApiSnapshot.empty());
            throw e;
        }
        LOG.infov("Imported REST API from OpenAPI spec: {0} ({1})", name, api.getId());
        return api;
    }

    public synchronized RestApi putRestApi(String region, String apiId, String mode, String specBody) {
        return putRestApi(region, apiId, mode, specBody, false, RestApiImportParameters.NONE);
    }

    public synchronized RestApi putRestApi(String region, String apiId, String mode, String specBody,
                                           boolean failOnWarnings, RestApiImportParameters parameters) {
        getRestApi(region, apiId);
        if (mode != null && !"merge".equals(mode) && !"overwrite".equals(mode)) {
            // AWS PutRestApi accepts only merge (the default) and overwrite; reject anything
            // else before parsing or mutating so a typo cannot take the destructive overwrite path.
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(mode, "mode", List.of("overwrite", "merge")));
        }
        ParsedOpenApi parsed = parseOpenApiSpec(region, specBody, failOnWarnings);
        parameters.applyBasePath(parsed.openAPI());
        RestApiSnapshot snapshot = snapshotRestApi(region, apiId);
        try {
            RestApi api = mode == null || "merge".equals(mode)
                    ? updateRestApiFromOpenApi(region, apiId, parsed.openAPI())
                    : overwriteRestApi(region, apiId, parsed.openAPI());
            // Last, as it writes all of them or none, and a failure before it has to leave them as they were.
            importDocumentation(region, apiId, mode == null ? "merge" : mode, parsed.openAPI(), parameters);
            api.setWarnings(parsed.warnings());
            apiStore.put(apiKey(region, apiId), api);
            keepImportedPolicyPrincipals(region, api, parsed.openAPI());
            return api;
        } catch (RuntimeException e) {
            // A failed PutRestApi leaves the API as it was, including changes made during import.
            restoreRestApi(region, apiId, snapshot);
            throw e;
        }
    }

    /**
     * Keeps whom the policy names that the import gave the API. Called last, so that an import that fails leaves them
     * as they were.
     */
    private void keepImportedPolicyPrincipals(String region, RestApi api, OpenAPI openAPI) {
        if (openAPI.getExtensions() != null && openAPI.getExtensions().get(POLICY_EXTENSION) != null) {
            keepPolicyPrincipals(region, api);
        }
    }

    /**
     * The definition an import or an overwrite reads, its whole body, its AWS variables resolved as
     * {@link #importRestApi} and {@link #putRestApi} resolve them, so the roles IAM checks are the ones the
     * integrations take.
     */
    @Override
    public List<String> openApiDefinitions(String operation, String body, String region) {
        return ("apigateway:ImportRestApi".equals(operation) || "apigateway:PutRestApi".equals(operation))
                && body != null ? List.of(resolveOpenApiAwsVariables(region, body)) : List.of();
    }

    private String resolveOpenApiAwsVariables(String region, String value) {
        if (value == null) {
            return null;
        }
        return value
                .replace("${AWS::Region}", region)
                .replace("${AWS::AccountId}", regionResolver.getAccountId())
                .replace("${AWS::Partition}", regionResolver.partitionForRegion(region));
    }

    private RestApi overwriteRestApi(String region, String apiId, OpenAPI openAPI) {
        // Delete all non-root resources
        List<ApiGatewayResource> existing = getResources(region, apiId);
        for (ApiGatewayResource r : existing) {
            if (!"/".equals(r.getPath())) {
                resourceStore.delete(resourceKey(region, apiId, r.getId()));
            }
        }
        // Clear methods on root resource
        ApiGatewayResource root = existing.stream()
                .filter(r -> "/".equals(r.getPath())).findFirst().orElse(null);
        if (root != null) {
            root.setResourceMethods(new HashMap<>());
            resourceStore.put(resourceKey(region, apiId, root.getId()), root);
        }

        // Clear existing models, validators, authorizers and gateway responses before rebuilding them from the spec.
        String prefix = region + "::" + apiId + "::";
        modelStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(modelStore::delete);
        requestValidatorStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(requestValidatorStore::delete);
        authorizerStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(authorizerStore::delete);
        gatewayResponseStore.keys().stream().filter(k -> k.startsWith(prefix)).forEach(gatewayResponseStore::delete);

        return updateRestApiFromOpenApi(region, apiId, openAPI);
    }

    private RestApi updateRestApiFromOpenApi(String region, String apiId, OpenAPI openAPI) {
        RestApi api = getRestApi(region, apiId);
        if (openAPI.getInfo() != null) {
            if (openAPI.getInfo().getTitle() != null) api.setName(openAPI.getInfo().getTitle());
            if (openAPI.getInfo().getDescription() != null) api.setDescription(openAPI.getInfo().getDescription());
            apiStore.put(apiKey(region, apiId), api);
        }

        applyOpenApiSpec(region, apiId, openAPI);
        LOG.infov("Updated REST API from OpenAPI spec: {0} ({1})", api.getName(), apiId);
        return api;
    }

    /**
     * The API-scoped state an OpenAPI import writes, deep-copied so a failed import can put it back:
     * the stores hand out live objects, and the import mutates some of them in place.
     */
    private record RestApiSnapshot(Map<String, RestApi> apis,
                                   Map<String, ApiGatewayResource> resources,
                                   Map<String, Model> models,
                                   Map<String, RequestValidator> requestValidators,
                                   Map<String, Authorizer> authorizers,
                                   Map<String, GatewayResponse> gatewayResponses) {

        static RestApiSnapshot empty() {
            return new RestApiSnapshot(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    private RestApiSnapshot snapshotRestApi(String region, String apiId) {
        String prefix = region + "::" + apiId + "::";
        String apiKey = apiKey(region, apiId);
        return new RestApiSnapshot(
                copyEntries(apiStore, apiKey::equals, RestApi.class),
                copyEntries(resourceStore, k -> k.startsWith(prefix), ApiGatewayResource.class),
                copyEntries(modelStore, k -> k.startsWith(prefix), Model.class),
                copyEntries(requestValidatorStore, k -> k.startsWith(prefix), RequestValidator.class),
                copyEntries(authorizerStore, k -> k.startsWith(prefix), Authorizer.class),
                copyEntries(gatewayResponseStore, k -> k.startsWith(prefix), GatewayResponse.class));
    }

    private void restoreRestApi(String region, String apiId, RestApiSnapshot snapshot) {
        String prefix = region + "::" + apiId + "::";
        String apiKey = apiKey(region, apiId);
        replaceEntries(apiStore, apiKey::equals, snapshot.apis());
        replaceEntries(resourceStore, k -> k.startsWith(prefix), snapshot.resources());
        replaceEntries(modelStore, k -> k.startsWith(prefix), snapshot.models());
        replaceEntries(requestValidatorStore, k -> k.startsWith(prefix), snapshot.requestValidators());
        replaceEntries(authorizerStore, k -> k.startsWith(prefix), snapshot.authorizers());
        replaceEntries(gatewayResponseStore, k -> k.startsWith(prefix), snapshot.gatewayResponses());
    }

    private static <T> Map<String, T> copyEntries(StorageBackend<String, T> store, Predicate<String> keyFilter,
                                                  Class<T> type) {
        Map<String, T> copies = new LinkedHashMap<>();
        for (String key : store.keys()) {
            if (keyFilter.test(key)) {
                store.get(key).ifPresent(value -> copies.put(key, JSON.convertValue(value, type)));
            }
        }
        return copies;
    }

    private static <T> void replaceEntries(StorageBackend<String, T> store, Predicate<String> keyFilter,
                                           Map<String, T> entries) {
        store.keys().stream().filter(keyFilter).toList().forEach(store::delete);
        entries.forEach(store::put);
    }

    private static final Pattern SWAGGER_FIRST_KEY = firstKey("swagger");

    private static final Pattern OPENAPI_FIRST_KEY = firstKey("openapi");

    /**
     * A document whose first key is {@code key}, as JSON or YAML. Skips any leading YAML
     * document marker ({@code ---}) and {@code #} comment lines, in either order, before the key.
     */
    private static Pattern firstKey(String key) {
        return Pattern.compile("\\A(?:\\s*+(?:---[ \\t]*+(?:#[^\\r\\n]*+)?(?:\\r\\n|\\r|\\n)"
                + "|#[^\\r\\n]*+(?:\\r\\n|\\r|\\n)))*+\\s*+(?:\\{\\s*+)?[\"']?" + key + "[\"']?\\s*:");
    }

    /**
     * Refuses a definition that names neither the {@code swagger} nor the {@code openapi} version it is written in,
     * as an import or a put does. Read as a definition it has no paths, so an overwrite would empty the API.
     */
    static void requireDefinitionVersion(String definition) {
        if (definition == null || SWAGGER_FIRST_KEY.matcher(definition).find()
                || OPENAPI_FIRST_KEY.matcher(definition).find()) {
            return;
        }
        Object read;
        try {
            read = Json.mapper().convertValue(DeserializationUtils.deserializeIntoTree(definition, null), Object.class);
        } catch (RuntimeException unreadable) {
            LOG.debugv("The definition cannot be read: {0}", unreadable.getMessage());
            read = null;
        }
        if (!(read instanceof Map<?, ?> root && (root.containsKey("swagger") || root.containsKey("openapi")))) {
            throw new AwsException("BadRequestException", "Unable to determine OAS/Swagger version", 400);
        }
    }

    private record ParsedOpenApi(OpenAPI openAPI, List<String> warnings) {}

    /**
     * Refuses a document whose {@code security}, on the document or on an operation, is not an array of requirements,
     * or whose requirements or scopes are not as OpenAPI gives them. The parser leaves such a member out of its
     * operation without a message, and the method would then be created with no authorizer, so it is public. AWS's
     * import page calls an invalid OpenAPI document an error, which discards the new definition; the HTTP API import
     * refuses the same documents before it changes anything.
     */
    private static void requireReadableScopes(String specBody) {
        if (!(Json.mapper().convertValue(DeserializationUtils.deserializeIntoTree(specBody, null), Object.class)
                instanceof Map<?, ?> root)) {
            return;
        }
        requireReadableScopes("the document", root);
        if (root.get("paths") instanceof Map<?, ?> paths) {
            for (Map.Entry<?, ?> path : paths.entrySet()) {
                if (!(path.getValue() instanceof Map<?, ?> items)) {
                    continue;
                }
                for (Map.Entry<?, ?> item : items.entrySet()) {
                    String method = String.valueOf(item.getKey());
                    if (item.getValue() instanceof Map<?, ?> operation
                            && (!method.startsWith("x-") || "x-amazon-apigateway-any-method".equals(method))) {
                        requireReadableScopes(method + " " + path.getKey(), operation);
                    }
                }
            }
        }
    }

    private static void requireReadableScopes(String owner, Map<?, ?> members) {
        if (!members.containsKey("security")) {
            return;
        }
        if (!(members.get("security") instanceof List<?> requirements)) {
            throw new AwsException("BadRequestException", "The security of " + owner + " must be an array of "
                    + "objects that map the name of a security scheme to an array of strings", 400);
        }
        for (Object requirement : requirements) {
            if (!(requirement instanceof Map<?, ?> schemes) || schemes.values().stream()
                    .anyMatch(scopes -> !(scopes instanceof List<?> names
                            && names.stream().allMatch(String.class::isInstance)))) {
                throw new AwsException("BadRequestException", "The security of " + owner + " must be an array of "
                        + "objects that map the name of a security scheme to an array of strings", 400);
            }
        }
    }

    private ParsedOpenApi parseOpenApiSpec(String region, String specBody, boolean failOnWarnings) {
        String resolved = resolveOpenApiAwsVariables(region, specBody);
        OpenApiLocalReferences.require(resolved);
        SwaggerParseResult result = new OpenAPIParser().readContents(resolved, null, null);
        if (result.getOpenAPI() == null) {
            // ponytail: AWS names the parser that refused the document; a leading "swagger" key tells
            // the two apart for the truncated bodies seen so far, a real version probe if that stops holding.
            throw new AwsException("BadRequestException",
                    SWAGGER_FIRST_KEY.matcher(specBody).find() ? "Invalid OpenAPI input." : "Invalid OAS input", 400);
        }
        OpenAPI openAPI = result.getOpenAPI();
        requireReadableScopes(resolved);
        validateImportedAuthorizers(openAPI);
        List<String> warnings = result.getMessages() != null ? new ArrayList<>(result.getMessages()) : new ArrayList<>();
        if (!warnings.isEmpty()) {
            warnings.removeAll(SwaggerParserMessages.withoutAwsWarning(specBody));
        }
        if (openAPI.getPaths() != null) {
            for (Map.Entry<String, PathItem> entry : openAPI.getPaths().entrySet()) {
                PathItem pathItem = entry.getValue();
                for (Map.Entry<PathItem.HttpMethod, Operation> operation : pathItem.readOperationsMap().entrySet()) {
                    addImportedIntegrationWarning(entry.getKey(), operation.getKey().name(),
                            operation.getValue(), warnings);
                }
                Object anyMethod = pathItem.getExtensions() != null
                        ? pathItem.getExtensions().get("x-amazon-apigateway-any-method") : null;
                if (anyMethod != null) {
                    OpenAPIDeserializer.ParseResult anyResult = new OpenAPIDeserializer.ParseResult();
                    Operation operation = parseAnyMethodOperation(entry.getKey(), anyMethod, anyResult);
                    warnings.addAll(anyResult.getMessages());
                    addImportedIntegrationWarning(entry.getKey(), "ANY", operation, warnings);
                }
            }
        }
        if (failOnWarnings && !warnings.isEmpty()) {
            throw new AwsException("BadRequestException",
                    "Warnings found during import:\n\t" + String.join("\n\t", warnings), 400);
        }
        return new ParsedOpenApi(openAPI, List.copyOf(warnings));
    }

    private static void addImportedIntegrationWarning(String path, String httpMethod,
                                                       Operation operation, List<String> warnings) {
        Object extension = operation.getExtensions() == null
                ? null : operation.getExtensions().get("x-amazon-apigateway-integration");
        if (extension instanceof Map<?, ?> integration
                && integration.get("type") instanceof String type
                && ApiGatewayIntegrationTypes.canonical(type) == null) {
            warnings.add("Unknown integration type '" + type + "' for '" + httpMethod + " " + path + "'. Ignoring.");
        }
    }

    private void validateImportedAuthorizers(OpenAPI openAPI) {
        if (openAPI.getComponents() == null || openAPI.getComponents().getSecuritySchemes() == null) {
            return;
        }
        Set<String> referencedSchemes = referencedSecuritySchemes(openAPI);
        for (Map.Entry<String, SecurityScheme> entry : openAPI.getComponents().getSecuritySchemes().entrySet()) {
            String schemeName = entry.getKey();
            SecurityScheme scheme = entry.getValue();
            String authorizationType = importedAuthorizationType(scheme, schemeName);
            Map<String, Object> authDef = importedAuthorizerDefinition(scheme, schemeName);
            if (authDef == null) {
                if (referencedSchemes.contains(schemeName)
                        && ("custom".equalsIgnoreCase(authorizationType)
                        || "cognito_user_pools".equalsIgnoreCase(authorizationType))) {
                    throw new AwsException("BadRequestException",
                            "Missing authorizer definition for security scheme " + schemeName
                                    + ". Export with extensions=authorizers or extensions=apigateway before importing.", 400);
                }
                continue;
            }
            String type = importedAuthorizerType(authDef, schemeName);
            importedAuthorizerUri(authDef, schemeName);
            importedProviderArns(authDef, schemeName);
            int ttl = importedAuthorizerTtl(authDef, schemeName);
            String identitySource = resolveImportedIdentitySource(scheme, authDef, type, schemeName);
            if ("request".equalsIgnoreCase(type) && ttl > 0 && identitySource == null) {
                throw new AwsException(
                        "BadRequestException",
                        "REQUEST authorizer " + schemeName
                                + " must specify identitySource when authorizer caching is enabled.",
                        400);
            }
        }
    }

    private Set<String> referencedSecuritySchemes(OpenAPI openAPI) {
        Set<String> schemes = new HashSet<>();
        if (openAPI.getPaths() == null) {
            return schemes;
        }
        for (Operation operation : importedOperations(openAPI)) {
            List<SecurityRequirement> requirements = operation.getSecurity() != null
                    ? operation.getSecurity() : openAPI.getSecurity();
            if (requirements != null) {
                requirements.forEach(requirement -> schemes.addAll(requirement.keySet()));
            }
        }
        return schemes;
    }

    /** The operations of the definition an import makes a method of each of, an ANY method's among them. */
    private List<Operation> importedOperations(OpenAPI openAPI) {
        List<Operation> operations = new ArrayList<>();
        if (openAPI.getPaths() == null) {
            return operations;
        }
        openAPI.getPaths().forEach((name, path) -> {
            operations.addAll(path.readOperations());
            Object anyMethod = path.getExtensions() == null
                    ? null : path.getExtensions().get("x-amazon-apigateway-any-method");
            if (anyMethod != null) {
                operations.add(parseAnyMethodOperation(name, anyMethod));
            }
        });
        return operations;
    }

    /**
     * What the security schemes of a definition are for the methods that name them.
     *
     * @param authorizationTypes the method authorization type of each scheme, NONE for one that authorizes nobody
     * @param apiKeySchemes      the schemes that ask for an API key
     * @param authorizerTypes    the type of each authorizer the definition makes
     */
    private record ImportedSecurity(Map<String, String> authorizationTypes, Set<String> apiKeySchemes,
                                    List<String> authorizerTypes) {
    }

    /** @param retained the authorizers of the API the definition is merged into, whose names its methods may use */
    private ImportedSecurity importedSecurity(OpenAPI openAPI, List<Authorizer> retained) {
        ImportedSecurity security = new ImportedSecurity(new HashMap<>(), new HashSet<>(), new ArrayList<>());
        for (Authorizer authorizer : retained) {
            String methodType = methodAuthorizationType(authorizer.getType());
            if (authorizer.getName() != null && methodType != null) {
                security.authorizationTypes().putIfAbsent(authorizer.getName(), methodType);
            }
        }
        if (openAPI.getComponents() == null || openAPI.getComponents().getSecuritySchemes() == null) {
            return security;
        }
        openAPI.getComponents().getSecuritySchemes().forEach((name, scheme) -> {
            Map<String, Object> authorizer = importedAuthorizerDefinition(scheme, name);
            if (authorizer != null) {
                String type = importedAuthorizerType(authorizer, name).toUpperCase(Locale.ROOT);
                security.authorizerTypes().add(type);
                security.authorizationTypes().put(name, methodAuthorizationType(type));
                return;
            }
            security.authorizationTypes().put(name,
                    "awsSigv4".equalsIgnoreCase(importedAuthorizationType(scheme, name)) ? "AWS_IAM" : "NONE");
            if (scheme != null && SecurityScheme.Type.APIKEY.equals(scheme.getType())
                    && scheme.getIn() != null && "header".equalsIgnoreCase(scheme.getIn().toString())
                    && "x-api-key".equalsIgnoreCase(scheme.getName())) {
                security.apiKeySchemes().add(name);
            }
        });
        return security;
    }

    /** How an imported method authorizes its callers, {@code scheme} the one it does so by, null for NONE. */
    private record MethodSecurity(String authorizationType, String scheme, List<String> scopes,
                                  boolean apiKeyRequired) {
    }

    /** What the security requirements of the operation, or else of the whole definition, ask of its method. */
    private static MethodSecurity methodSecurity(Operation operation, OpenAPI openAPI, ImportedSecurity security) {
        List<SecurityRequirement> requirements = operation.getSecurity() != null
                ? operation.getSecurity() : openAPI.getSecurity();
        String authorizedBy = null;
        List<String> scopes = List.of();
        boolean apiKeyRequired = false;
        for (SecurityRequirement requirement : requirements == null ? List.<SecurityRequirement>of() : requirements) {
            for (Map.Entry<String, List<String>> scheme : requirement.entrySet()) {
                apiKeyRequired |= security.apiKeySchemes().contains(scheme.getKey());
                if ("NONE".equals(security.authorizationTypes().getOrDefault(scheme.getKey(), "NONE"))) {
                    continue;
                }
                if (authorizedBy != null) {
                    throw new AwsException("BadRequestException",
                            "Only one Authorizer or IAM authorization is allowed per operation", 400);
                }
                authorizedBy = scheme.getKey();
                scopes = scheme.getValue() == null ? List.of() : scheme.getValue();
            }
        }
        return new MethodSecurity(authorizedBy == null ? "NONE" : security.authorizationTypes().get(authorizedBy),
                authorizedBy, scopes, apiKeyRequired);
    }

    /**
     * Each key AWS says an import or a reimport holds as a collection has a value for each method or authorizer the
     * definition makes, and an import says whether it disables the default endpoint even where the definition does not.
     * A definition merged into an API may use the authorizers the API has.
     */
    @Override
    public Map<String, List<String>> importConditions(String operation, Supplier<String> body, String region,
                                                      UnaryOperator<String> parameter) {
        boolean makes = "apigateway:ImportRestApi".equals(operation);
        String document = makes || "apigateway:PutRestApi".equals(operation) ? body.get() : null;
        if (document == null) {
            return Map.of();
        }
        Map<String, List<String>> conditions = new HashMap<>();
        try {
            OpenAPI openAPI = parseOpenApiSpec(region, document, false).openAPI();
            importedEndpointDisabled(openAPI).or(() -> makes ? Optional.of(false) : Optional.empty())
                    .ifPresent(disabled -> conditions.put("apigateway:Request/DisableExecuteApiEndpoint",
                            List.of(disabled.toString())));
            ImportedSecurity security = importedSecurity(openAPI, makes || "overwrite".equals(parameter.apply("mode"))
                    ? List.of() : storedAuthorizers(region, parameter.apply("restapi_id")));
            List<MethodSecurity> methods = importedOperations(openAPI).stream()
                    .map(method -> methodSecurity(method, openAPI, security)).toList();
            conditions.put("apigateway:Request/AuthorizerType",
                    security.authorizerTypes().stream().distinct().toList());
            conditions.put("apigateway:Request/RouteAuthorizationType",
                    methods.stream().map(MethodSecurity::authorizationType).distinct().toList());
            conditions.put("apigateway:Request/ApiKeyRequired",
                    methods.stream().map(method -> Boolean.toString(method.apiKeyRequired())).distinct().toList());
        } catch (AwsException refused) {
            LOG.debugv(refused, "A REST API definition the import refuses gives no condition keys");
            return Map.of();
        }
        conditions.values().removeIf(List::isEmpty);
        return conditions;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> importedAuthorizerDefinition(SecurityScheme scheme, String schemeName) {
        if (scheme == null || scheme.getExtensions() == null) {
            return null;
        }
        Object definition = scheme.getExtensions().get("x-amazon-apigateway-authorizer");
        if (definition == null) {
            return null;
        }
        if (definition instanceof Map<?, ?>) {
            return (Map<String, Object>) definition;
        }
        throw invalidImportedAuthorizerProperty(
                "x-amazon-apigateway-authorizer", schemeName, "an object");
    }

    private String importedAuthorizerType(Map<String, Object> authDef, String schemeName) {
        String type = importedAuthorizerString(authDef, "type", schemeName);
        if (type != null) {
            String normalizedType = type.toLowerCase(Locale.ROOT);
            if ("token".equals(normalizedType)
                    || "request".equals(normalizedType)
                    || "cognito_user_pools".equals(normalizedType)) {
                return normalizedType;
            }
        }
        throw invalidImportedAuthorizerProperty(
                "x-amazon-apigateway-authorizer.type",
                schemeName,
                "one of token, request, or cognito_user_pools");
    }

    private String importedAuthorizerUri(Map<String, Object> authDef, String schemeName) {
        return importedAuthorizerString(authDef, "authorizerUri", schemeName);
    }

    private String importedAuthorizerString(
            Map<String, Object> authDef, String propertyName, String schemeName) {
        Object value = authDef.get(propertyName);
        if (value == null) {
            return null;
        }
        if (value instanceof String stringValue) {
            return stringValue;
        }
        throw invalidImportedAuthorizerProperty(
                "x-amazon-apigateway-authorizer." + propertyName, schemeName, "a string");
    }

    private List<String> importedProviderArns(Map<String, Object> authDef, String schemeName) {
        Object value = authDef.get("providerARNs");
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> rawArns)) {
            throw invalidImportedAuthorizerProperty(
                    "x-amazon-apigateway-authorizer.providerARNs",
                    schemeName,
                    "an array of strings");
        }
        List<String> providerArns = new ArrayList<>();
        for (Object rawArn : rawArns) {
            if (!(rawArn instanceof String arn)) {
                throw invalidImportedAuthorizerProperty(
                        "x-amazon-apigateway-authorizer.providerARNs",
                        schemeName,
                        "an array of strings");
            }
            providerArns.add(arn);
        }
        return providerArns;
    }

    private AwsException invalidImportedAuthorizerProperty(
            String propertyName, String schemeName, String expectedType) {
        return new AwsException(
                "BadRequestException",
                propertyName + " for security scheme " + schemeName + " must be " + expectedType + ".",
                400);
    }

    private String importedAuthorizationType(SecurityScheme scheme, String schemeName) {
        if (scheme == null || scheme.getExtensions() == null) {
            return null;
        }
        Object value = scheme.getExtensions().get("x-amazon-apigateway-authtype");
        if (value == null) {
            return null;
        }
        if (value instanceof String authorizationType) {
            return authorizationType;
        }
        throw new AwsException(
                "BadRequestException",
                "x-amazon-apigateway-authtype for security scheme " + schemeName + " must be a string.",
                400);
    }

    private String resolveImportedIdentitySource(
            SecurityScheme scheme,
            Map<String, Object> authDef,
            String authorizerType,
            String schemeName) {
        String configured = importedAuthorizerString(authDef, "identitySource", schemeName);
        String identitySource = configured != null ? configured.trim() : null;
        if (identitySource != null && identitySource.isEmpty()) {
            identitySource = null;
        }
        boolean derivesIdentityFromScheme = authorizerType == null
                || "token".equalsIgnoreCase(authorizerType)
                || "cognito_user_pools".equalsIgnoreCase(authorizerType);
        if (identitySource == null && derivesIdentityFromScheme
                && scheme.getName() != null && scheme.getIn() != null
                && "header".equalsIgnoreCase(scheme.getIn().toString())) {
            identitySource = "method.request.header." + scheme.getName();
        }
        if (identitySource == null
                && (authorizerType == null || "token".equalsIgnoreCase(authorizerType))) {
            identitySource = "method.request.header.Authorization";
        }
        return identitySource;
    }

    private int importedAuthorizerTtl(Map<String, Object> authDef, String schemeName) {
        Object configured = authDef.get("authorizerResultTtlInSeconds");
        if (configured == null) {
            return 300;
        }
        String value = configured.toString();
        if (!value.matches("\\d+")) {
            throw invalidImportedAuthorizerTtl(schemeName);
        }
        try {
            int ttl = Integer.parseInt(value);
            if (ttl > 3600) {
                throw invalidImportedAuthorizerTtl(schemeName);
            }
            return ttl;
        } catch (NumberFormatException e) {
            throw invalidImportedAuthorizerTtl(schemeName);
        }
    }

    private AwsException invalidImportedAuthorizerTtl(String schemeName) {
        return new AwsException(
                "BadRequestException",
                "authorizerResultTtlInSeconds for authorizer " + schemeName
                        + " must be an integer between 0 and 3600.",
                400);
    }

    /** Gives the API what the definition says of its endpoint; what it does not say stays as it is. */
    private void importEndpoint(String region, String apiId, OpenAPI openAPI) {
        RestApi api = getRestApi(region, apiId);
        importedEndpointDisabled(openAPI).ifPresent(api::setDisableExecuteApiEndpoint);
        List<String> vpcEndpointIds = importedEndpointConfigurations(openAPI)
                .map(configuration -> configuration.get(EPC_VPC_IDS_KEY)).filter(List.class::isInstance)
                .flatMap(ids -> ((List<?>) ids).stream()).map(String::valueOf).distinct().toList();
        if (!vpcEndpointIds.isEmpty()) {
            api.setEndpointConfiguration(endpointConfigurationOf(
                    endpointConfigurationOf(api).getTypes().getFirst(), vpcEndpointIds));
        }
        apiStore.put(apiKey(region, apiId), api);
    }

    /** Whether the definition disables the default endpoint, as one that disables it anywhere does; empty if unsaid. */
    private static Optional<Boolean> importedEndpointDisabled(OpenAPI openAPI) {
        return importedEndpointConfigurations(openAPI)
                .map(configuration -> configuration.get("disableExecuteApiEndpoint")).filter(Objects::nonNull)
                .map(disabled -> booleanValue("disableExecuteApiEndpoint", String.valueOf(disabled)))
                .reduce(Boolean::logicalOr);
    }

    /** What the definition says of the endpoint, at its top as Swagger 2.0 does or at its servers as OpenAPI 3.0. */
    private static Stream<Map<?, ?>> importedEndpointConfigurations(OpenAPI openAPI) {
        List<Server> servers = openAPI.getServers() == null ? List.of() : openAPI.getServers();
        return Stream.concat(Stream.ofNullable(openAPI.getExtensions()),
                        servers.stream().map(Server::getExtensions).filter(Objects::nonNull))
                .map(extensions -> extensions.get(EPC_EXTENSION))
                .flatMap(value -> value instanceof Map<?, ?> configuration ? Stream.of(configuration) : Stream.empty());
    }

    @SuppressWarnings("unchecked")
    private void applyOpenApiSpec(String region, String apiId, OpenAPI openAPI) {
        // Import schemas as Models
        if (openAPI.getComponents() != null && openAPI.getComponents().getSchemas() != null) {
            for (Map.Entry<String, Schema> schemaEntry : openAPI.getComponents().getSchemas().entrySet()) {
                String schemaName = schemaEntry.getKey();
                Schema schema = schemaEntry.getValue();
                Map<String, Object> modelReq = new HashMap<>();
                modelReq.put("name", schemaName);
                modelReq.put("contentType", "application/json");
                try {
                    // Use swagger's own JSON serializer to produce clean JSON Schema
                    modelReq.put("schema", Json.mapper().writeValueAsString(schema));
                } catch (JsonProcessingException e) {
                    modelReq.put("schema", "{}");
                }
                storeModel(region, apiId, modelReq);
            }
        }

        importEndpoint(region, apiId, openAPI);

        // Import x-amazon-apigateway-request-validators as RequestValidators
        Map<String, String> validatorNameToId = new HashMap<>();
        for (RequestValidator validator : getRequestValidators(region, apiId)) {
            if (validator.getName() != null) {
                validatorNameToId.putIfAbsent(validator.getName(), validator.getId());
            }
        }
        String defaultValidatorId = null;
        Map<String, Object> topExtensions = openAPI.getExtensions();
        if (topExtensions != null) {
            RestApi api = getRestApi(region, apiId);
            Object binaryTypes = topExtensions.get("x-amazon-apigateway-binary-media-types");
            if (binaryTypes instanceof List<?> types) {
                api.setBinaryMediaTypes(types.stream().filter(String.class::isInstance).map(String.class::cast).toList());
            }
            Object policy = topExtensions.get(POLICY_EXTENSION);
            if (policy != null) {
                api.setPolicy(resourcePolicy(JSON.valueToTree(policy).toString()));
            }
            Object keySource = topExtensions.get("x-amazon-apigateway-api-key-source");
            if (keySource != null) {
                api.setApiKeySource(apiKeySource(keySource));
            }
            Object compression = topExtensions.get("x-amazon-apigateway-minimum-compression-size");
            if (compression != null) {
                api.setMinimumCompressionSize(minimumCompressionSize(compression));
            }
            Object securityPolicy = topExtensions.get("x-amazon-apigateway-security-policy");
            if (securityPolicy != null) {
                api.setSecurityPolicy(securityPolicy(securityPolicy));
            }
            Object accessMode = topExtensions.get("x-amazon-apigateway-endpoint-access-mode");
            if (accessMode != null) {
                api.setEndpointAccessMode(requireEndpointAccessMode(String.valueOf(accessMode)));
            }
            apiStore.put(apiKey(region, apiId), api);
            Map<String, Object> validators = (Map<String, Object>) topExtensions
                    .get("x-amazon-apigateway-request-validators");
            if (validators != null) {
                for (Map.Entry<String, Object> entry : validators.entrySet()) {
                    String validatorName = entry.getKey();
                    Map<String, Object> validatorDef = (Map<String, Object>) entry.getValue();
                    Map<String, Object> valReq = new HashMap<>();
                    valReq.put("name", validatorName);
                    valReq.put("validateRequestBody",
                            Boolean.TRUE.equals(validatorDef.get("validateRequestBody")));
                    valReq.put("validateRequestParameters",
                            Boolean.TRUE.equals(validatorDef.get("validateRequestParameters")));
                    String existingId = validatorNameToId.get(validatorName);
                    RequestValidator rv = existingId == null
                            ? createRequestValidator(region, apiId, valReq)
                            : saveRequestValidator(region, apiId, existingId, valReq);
                    validatorNameToId.put(validatorName, rv.getId());
                }
            }

            // API-level default validator
            String defaultValidator = (String) topExtensions.get("x-amazon-apigateway-request-validator");
            if (defaultValidator != null) {
                defaultValidatorId = validatorNameToId.get(defaultValidator);
            }

            importGatewayResponses(region, apiId, topExtensions.get("x-amazon-apigateway-gateway-responses"));
        }

        // Import security schemes: upsert an Authorizer for each x-amazon-apigateway-authorizer scheme
        // and record how each scheme name maps to a method authorizationType, so per-operation/root
        // `security` requirements can be applied to methods below. Without this, imported APIs with a
        // Lambda authorizer land as authorizationType=NONE and are silently open at runtime.
        List<Authorizer> retained = getAuthorizers(region, apiId);
        ImportedSecurity security = importedSecurity(openAPI, retained);
        Map<String, String> schemeToAuthorizerId = new HashMap<>();
        Map<String, String> authorizerNameToId = new HashMap<>();
        for (Authorizer authorizer : retained) {
            if (authorizer.getName() != null) {
                authorizerNameToId.putIfAbsent(authorizer.getName(), authorizer.getId());
                if (methodAuthorizationType(authorizer.getType()) != null) {
                    schemeToAuthorizerId.putIfAbsent(authorizer.getName(), authorizer.getId());
                }
            }
        }
        if (openAPI.getComponents() != null && openAPI.getComponents().getSecuritySchemes() != null) {
            for (Map.Entry<String, SecurityScheme> schemeEntry : openAPI.getComponents().getSecuritySchemes().entrySet()) {
                String schemeName = schemeEntry.getKey();
                SecurityScheme scheme = schemeEntry.getValue();
                Map<String, Object> authDef = importedAuthorizerDefinition(scheme, schemeName);
                if (authDef != null) {
                    String t = importedAuthorizerType(authDef, schemeName); // token | request | cognito_user_pools
                    Map<String, Object> req = new HashMap<>();
                    req.put("name", schemeName);
                    String authorizerUri = importedAuthorizerUri(authDef, schemeName);
                    String existingId = authorizerNameToId.get(schemeName);
                    Authorizer existing = existingId == null ? null : getAuthorizer(region, apiId, existingId);
                    if (existing != null && "COGNITO_USER_POOLS".equals(existing.getType())
                            && ("token".equals(t) || "request".equals(t))
                            && (authorizerUri == null || authorizerUri.isBlank())) {
                        throw new AwsException("BadRequestException",
                                "Lambda authorizer " + schemeName
                                        + " must specify authorizerUri when replacing a Cognito authorizer.",
                                400);
                    }
                    if (authorizerUri == null && existing != null
                            && ("token".equals(t) || "request".equals(t))) {
                        if ("TOKEN".equals(existing.getType()) || "REQUEST".equals(existing.getType())) {
                            authorizerUri = existing.getAuthorizerUri();
                        }
                    }
                    req.put("authorizerUri", authorizerUri);
                    String credentials = importedAuthorizerString(authDef, "authorizerCredentials", schemeName);
                    if (!authDef.containsKey("authorizerCredentials") && existing != null
                            && ("token".equals(t) || "request".equals(t))) {
                        credentials = existing.getAuthorizerCredentials();
                    }
                    req.put("authorizerCredentials", credentials);
                    String validation = importedAuthorizerString(authDef, "identityValidationExpression", schemeName);
                    if (!authDef.containsKey("identityValidationExpression") && existing != null
                            && t.equalsIgnoreCase(existing.getType())) {
                        validation = existing.getIdentityValidationExpression();
                    }
                    req.put("identityValidationExpression", validation);
                    req.put("authorizerResultTtlInSeconds", importedAuthorizerTtl(authDef, schemeName));
                    String identitySource = resolveImportedIdentitySource(scheme, authDef, t, schemeName);
                    if (identitySource != null) {
                        req.put("identitySource", identitySource);
                    }
                    if ("cognito_user_pools".equalsIgnoreCase(t)) {
                        req.put("type", "COGNITO_USER_POOLS");
                        // Cognito user-pool authorizers carry the pool ARNs in the authorizer extension.
                        List<String> providerArns = importedProviderArns(authDef, schemeName);
                        if (providerArns == null && existing != null
                                && "COGNITO_USER_POOLS".equals(existing.getType())) {
                            providerArns = existing.getProviderARNs();
                        }
                        if (providerArns != null) {
                            req.put("providerARNs", providerArns);
                        }
                    } else {
                        req.put("type", t.toUpperCase(Locale.ROOT));
                    }
                    Authorizer created = existingId == null
                            ? createAuthorizer(region, apiId, req)
                            : saveAuthorizer(region, apiId, existingId, req);
                    authorizerNameToId.put(schemeName, created.getId());
                    schemeToAuthorizerId.put(schemeName, created.getId());
                    if (existing != null) {
                        String oldMethodType = methodAuthorizationType(existing.getType());
                        String newMethodType = security.authorizationTypes().get(schemeName);
                        if (oldMethodType != null && !oldMethodType.equals(newMethodType)) {
                            alignRetainedAuthorizerMethods(region, apiId, existingId,
                                    oldMethodType, newMethodType);
                        }
                    }
                } else {
                    schemeToAuthorizerId.remove(schemeName);
                }
            }
        }

        if (openAPI.getPaths() == null) return;

        // Find the root resource
        List<ApiGatewayResource> resources = getResources(region, apiId);
        ApiGatewayResource rootResource = resources.stream()
                .filter(r -> "/".equals(r.getPath())).findFirst().orElse(null);
        if (rootResource == null) return;

        // Reuse existing paths when importing into an API; overwrite has already removed them.
        Map<String, String> pathToResourceId = new HashMap<>();
        for (ApiGatewayResource resource : resources) {
            pathToResourceId.put(resource.getPath(), resource.getId());
        }

        for (Map.Entry<String, PathItem> pathEntry : openAPI.getPaths().entrySet()) {
            String path = pathEntry.getKey();
            PathItem pathItem = pathEntry.getValue();

            // Ensure all intermediate path segments exist
            String resourceId = ensureResourcePath(region, apiId, path, pathToResourceId);

            // Create methods for each operation on this path
            Map<PathItem.HttpMethod, Operation> operations = pathItem.readOperationsMap();
            if (operations != null) {
                for (Map.Entry<PathItem.HttpMethod, Operation> opEntry : operations.entrySet()) {
                    String httpMethod = opEntry.getKey().name().toUpperCase();
                    try {
                        applyOperation(region, apiId, resourceId, path, httpMethod, opEntry.getValue(),
                                pathItem.getParameters(), openAPI, schemeToAuthorizerId, security,
                                validatorNameToId, defaultValidatorId);
                    } catch (AwsException e) {
                        if (PARAMETER_NAME_ERROR.equals(e.getMessage())) {
                            throw importParameterNameFailure(httpMethod, path, e);
                        }
                        throw e;
                    }
                }
            }

            // "x-amazon-apigateway-any-method" is AWS's vendor extension for a pseudo-operation that
            // matches every HTTP verb (ANY). It is not a real OpenAPI operation keyword, so the swagger
            // parser never surfaces it via pathItem.readOperationsMap() above. It only ends up in the
            // PathItem's raw extensions map, as an untyped Map rather than a typed Operation. Convert it
            // and process it the same way as a normal operation so imported ANY methods are created.
            if (pathItem.getExtensions() != null) {
                Object anyMethodExt = pathItem.getExtensions().get("x-amazon-apigateway-any-method");
                if (anyMethodExt != null) {
                    Operation anyOperation = parseAnyMethodOperation(path, anyMethodExt);
                    try {
                        applyOperation(region, apiId, resourceId, path, "ANY", anyOperation, null, openAPI,
                                schemeToAuthorizerId, security, validatorNameToId, defaultValidatorId);
                    } catch (AwsException e) {
                        if (PARAMETER_NAME_ERROR.equals(e.getMessage())) {
                            throw importParameterNameFailure("ANY", path, e);
                        }
                        throw e;
                    }
                }
            }
        }
    }

    private static String methodAuthorizationType(String authorizerType) {
        if ("TOKEN".equals(authorizerType) || "REQUEST".equals(authorizerType)) {
            return "CUSTOM";
        }
        return "COGNITO_USER_POOLS".equals(authorizerType) ? "COGNITO_USER_POOLS" : null;
    }

    private void alignRetainedAuthorizerMethods(String region, String apiId, String authorizerId,
                                                 String oldType, String newType) {
        for (ApiGatewayResource resource : getResources(region, apiId)) {
            boolean changed = false;
            for (MethodConfig method : resource.getResourceMethods().values()) {
                if (authorizerId.equals(method.getAuthorizerId())
                        && oldType.equals(method.getAuthorizationType())) {
                    method.setAuthorizationType(newType);
                    changed = true;
                }
            }
            if (changed) {
                resourceStore.put(resourceKey(region, apiId, resource.getId()), resource);
            }
        }
    }

    /**
     * Builds the typed Operation for an ANY pseudo-operation with the swagger parser's own
     * Operation reader, the one that already parses the real verbs. Binding the untyped extension
     * map with Jackson bean deserialization instead needs reflection metadata for the whole
     * swagger model graph, which the native image does not have.
     */
    private Operation parseAnyMethodOperation(String path, Object anyMethodExt) {
        return parseAnyMethodOperation(path, anyMethodExt, new OpenAPIDeserializer.ParseResult());
    }

    private Operation parseAnyMethodOperation(String path, Object anyMethodExt,
                                               OpenAPIDeserializer.ParseResult result) {
        // swagger-parser's deserializer reads Jackson 2 trees, built with its own mapper.
        // Swagger uses Jackson 2; the service JSON node types use Jackson 3.
        com.fasterxml.jackson.databind.JsonNode node = Json.mapper().valueToTree(anyMethodExt);
        if (!(node instanceof com.fasterxml.jackson.databind.node.ObjectNode operationNode)) {
            throw new AwsException("BadRequestException",
                    "Invalid x-amazon-apigateway-any-method definition for path " + path
                            + ": expected an Operation object",
                    400);
        }
        convertBodyParameter(operationNode);
        return new OpenAPIDeserializer().getOperation(operationNode,
                "paths.'" + path + "'.x-amazon-apigateway-any-method", result);
    }

    /** Turns the body parameter of a Swagger 2.0 operation into a request body, as the parser does for real verbs. */
    private static void convertBodyParameter(com.fasterxml.jackson.databind.node.ObjectNode operation) {
        Iterator<com.fasterxml.jackson.databind.JsonNode> parameters = operation.path("parameters").elements();
        while (parameters.hasNext()) {
            com.fasterxml.jackson.databind.JsonNode parameter = parameters.next();
            if ("body".equals(parameter.path("in").asText()) && !operation.has("requestBody")) {
                parameters.remove();
                com.fasterxml.jackson.databind.node.ObjectNode content =
                        operation.putObject("requestBody").putObject("content");
                List<String> mediaTypes = new ArrayList<>();
                operation.path("consumes").forEach(mediaType -> mediaTypes.add(mediaType.asText()));
                for (String mediaType : mediaTypes.isEmpty() ? List.of("application/json") : mediaTypes) {
                    content.putObject(mediaType).set("schema", parameter.path("schema"));
                }
                return;
            }
        }
    }

    private void applyOperation(String region, String apiId, String resourceId, String path, String httpMethod,
            Operation operation, List<Parameter> pathParameters, OpenAPI openAPI,
            Map<String, String> schemeToAuthorizerId,
            ImportedSecurity importedSecurity,
            Map<String, String> validatorNameToId,
            String defaultValidatorId) {
        // Create the method
        Map<String, Object> methodRequest = new HashMap<>();
        // Apply the operation's (or the API root's) security requirement, resolving the scheme
        // to a method authorizationType (CUSTOM/AWS_IAM/COGNITO_USER_POOLS) + authorizerId.
        MethodSecurity security = methodSecurity(operation, openAPI, importedSecurity);
        String authorizerId = schemeToAuthorizerId.get(security.scheme());
        methodRequest.put("authorizationType", security.authorizationType());
        methodRequest.put("apiKeyRequired", security.apiKeyRequired());
        if (authorizerId != null) {
            methodRequest.put("authorizerId", authorizerId);
        }
        if (!security.scopes().isEmpty()) {
            methodRequest.put("authorizationScopes", security.scopes());
        }

        // Link request models from operation requestBody
        if (operation.getRequestBody() != null && operation.getRequestBody().getContent() != null) {
            Map<String, String> requestModels = new HashMap<>();
            for (Map.Entry<String, MediaType> contentEntry : operation.getRequestBody().getContent().entrySet()) {
                String contentType = contentEntry.getKey();
                MediaType mediaType = contentEntry.getValue();
                if (mediaType.getSchema() != null && mediaType.getSchema().get$ref() != null) {
                    String ref = mediaType.getSchema().get$ref();
                    // Extract model name from #/components/schemas/ModelName
                    String modelName = ref.substring(ref.lastIndexOf('/') + 1);
                    // What the parser makes of a Swagger body without "consumes", which is a JSON body.
                    requestModels.put("*/*".equals(contentType) ? "application/json" : contentType, modelName);
                }
            }
            if (!requestModels.isEmpty()) {
                methodRequest.put("requestModels", requestModels);
            }
        }

        // Declare the request parameters an AWS import declares, measured against real AWS: each
        // variable of the path, the path's own parameters on an operation (an ANY method takes none of
        // them), then the operation's parameters, which override them.
        Map<String, Boolean> requestParameters = new HashMap<>();
        for (String variable : ResourcePaths.variables(path)) {
            requestParameters.put("method.request.path." + variable, true);
        }
        List<Parameter> declaredParameters = new ArrayList<>();
        if (pathParameters != null) {
            declaredParameters.addAll(pathParameters);
        }
        if (operation.getParameters() != null) {
            declaredParameters.addAll(operation.getParameters());
        }
        for (Parameter declared : declaredParameters) {
            Parameter param = resolveParameter(declared, openAPI);
            if (param == null) {
                continue;
            }
            String location = switch (param.getIn()) {
                case "query" -> "method.request.querystring." + param.getName();
                case "header" -> "method.request.header." + param.getName();
                case "path" -> "method.request.path." + pathParameterName(param.getName(), path);
                default -> null;
            };
            if (location != null) {
                requestParameters.put(location, param.getRequired() != null && param.getRequired());
            }
        }
        if (!requestParameters.isEmpty()) {
            methodRequest.put("requestParameters", requestParameters);
        }

        // Link request validator (operation-level overrides API-level default)
        String opValidator = null;
        if (operation.getExtensions() != null) {
            opValidator = (String) operation.getExtensions()
                    .get("x-amazon-apigateway-request-validator");
        }
        if (opValidator != null && validatorNameToId.containsKey(opValidator)) {
            methodRequest.put("requestValidatorId", validatorNameToId.get(opValidator));
        } else if (defaultValidatorId != null) {
            methodRequest.put("requestValidatorId", defaultValidatorId);
        }

        MethodConfig method = putMethodReplacing(region, apiId, resourceId, httpMethod, methodRequest);

        // Extract x-amazon-apigateway-integration extension
        Map<String, Object> integrationExt = null;
        Object rawIntegrationExt = operation.getExtensions() == null
                ? null
                : operation.getExtensions().get("x-amazon-apigateway-integration");
        if (rawIntegrationExt != null) {
            if (rawIntegrationExt instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) map;
                integrationExt = typed;
            } else {
                throw new AwsException("BadRequestException",
                        "Invalid x-amazon-apigateway-integration definition for method " + httpMethod
                                + ": expected an object",
                        400);
            }
        }

        if (integrationExt != null) {
            applyIntegration(region, apiId, resourceId, httpMethod, path, method, integrationExt);
        }
        if (operation.getResponses() != null) {
            operation.getResponses().forEach((status, response) -> {
                if (!status.matches("[1-5][0-9]{2}")) {
                    return;
                }
                Map<String, Boolean> headers = new HashMap<>();
                if (response.getHeaders() != null) {
                    response.getHeaders().forEach((name, header) ->
                            headers.put("method.response.header." + name, Boolean.TRUE.equals(header.getRequired())));
                }
                putMethodResponse(region, apiId, resourceId, httpMethod, status, Map.of("responseParameters", headers));
            });
        }
    }

    /**
     * The name a path parameter is stored under. A greedy path variable {@code {proxy+}} is filled
     * as {@code proxy}, and a definition that declares it by its template spelling, {@code proxy+},
     * imports as {@code method.request.path.proxy}, measured against real AWS. AWS's own examples
     * declare it as {@code proxy}. Only a name spelled like the greedy variable that ends {@code path},
     * the one place AWS allows one, is read that way; any other name is kept, and a {@code +} in it
     * fails the parameter-name check.
     */
    private static String pathParameterName(String declared, String path) {
        if (declared != null && declared.length() > 1 && declared.endsWith("+")
                && path.endsWith("/{" + declared + "}")) {
            return declared.substring(0, declared.length() - 1);
        }
        return declared;
    }

    private static final String PARAMETER_REF_PREFIX = "#/components/parameters/";
    private static final String SWAGGER2_PARAMETER_REF_PREFIX = "#/parameters/";

    /**
     * Returns the parameter a local {@code #/components/parameters/} reference names, following a
     * component that is itself a reference. The document is parsed without reference resolution, so
     * a referenced parameter arrives carrying only its {@code $ref}. A Swagger 2 document is converted
     * to OpenAPI 3, but an ANY method is read from its raw vendor extension, so its references keep
     * the Swagger 2 form {@code #/parameters/}; they name the same converted components. A Swagger 2
     * body or form data reference returns null, because the converter files it as a request body or a
     * {@code formData_} schema, and is skipped like the in-place form.
     *
     * @throws AwsException if the reference names no component, or the references form a cycle
     */
    private static Parameter resolveParameter(Parameter param, OpenAPI openAPI) {
        Map<String, Parameter> components = openAPI.getComponents() == null
                ? null : openAPI.getComponents().getParameters();
        Set<String> seen = new HashSet<>();
        Parameter current = param;
        while (current.get$ref() != null) {
            String ref = current.get$ref();
            String prefix = ref.startsWith(SWAGGER2_PARAMETER_REF_PREFIX)
                    ? SWAGGER2_PARAMETER_REF_PREFIX : PARAMETER_REF_PREFIX;
            Parameter target = components != null && ref.startsWith(prefix) && seen.add(ref)
                    ? components.get(unescapeJsonPointer(ref.substring(prefix.length()))) : null;
            if (target == null) {
                if (ref.startsWith(SWAGGER2_PARAMETER_REF_PREFIX) && isSwagger2BodyOrFormDataParameter(openAPI,
                        unescapeJsonPointer(ref.substring(SWAGGER2_PARAMETER_REF_PREFIX.length())))) {
                    return null;
                }
                throw new AwsException("BadRequestException",
                        "Unable to resolve parameter reference: " + ref, 400);
            }
            current = target;
        }
        return current;
    }

    private static boolean isSwagger2BodyOrFormDataParameter(OpenAPI openAPI, String name) {
        if (openAPI.getComponents() == null) {
            return false;
        }
        boolean body = openAPI.getComponents().getRequestBodies() != null
                && openAPI.getComponents().getRequestBodies().containsKey(name);
        // The converter keys a form data parameter's schema as formData_<name> so it cannot overwrite a model.
        boolean formData = openAPI.getComponents().getSchemas() != null
                && openAPI.getComponents().getSchemas().containsKey("formData_" + name);
        return body || formData;
    }

    private String ensureResourcePath(String region, String apiId, String path,
                                      Map<String, String> pathToResourceId) {
        if (pathToResourceId.containsKey(path)) {
            return pathToResourceId.get(path);
        }

        // Split path into segments and create each one
        String[] segments = path.split("/");
        StringBuilder currentPath = new StringBuilder();
        String parentId = pathToResourceId.get("/");

        for (int i = 1; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.isEmpty()) continue;
            currentPath.append("/").append(segment);
            String fullPath = currentPath.toString();

            if (!pathToResourceId.containsKey(fullPath)) {
                Map<String, Object> request = new HashMap<>();
                request.put("pathPart", segment);
                ApiGatewayResource resource = createResource(region, apiId, parentId, request);
                pathToResourceId.put(fullPath, resource.getId());
            }
            parentId = pathToResourceId.get(fullPath);
        }

        return parentId;
    }

    /**
     * Imports an operation's integration. An unknown type is skipped before its sources are checked: AWS
     * ignores it with only the warning, whatever it maps (measured, us-east-1).
     */
    @SuppressWarnings("unchecked")
    private void applyIntegration(String region, String apiId, String resourceId, String httpMethod,
                                  String path, MethodConfig method, Map<String, Object> integrationExt) {
        Map<String, Object> integrationRequest = new HashMap<>();
        Object integrationType = integrationExt.get("type");
        if (integrationType instanceof String type) {
            integrationType = ApiGatewayIntegrationTypes.canonical(type);
            if (integrationType == null) {
                return;
            }
        }
        String mappingError = integrationMappingError(method,
                integrationExt.get("requestParameters") instanceof Map<?, ?> parameters ? parameters : null,
                integrationExt.get("cacheKeyParameters") instanceof List<?> keys ? keys : null);
        if (mappingError != null) {
            throw new AwsException("BadRequestException", "Errors found during import:\n\tUnable to put "
                    + "integration on '" + httpMethod + "' for resource at path '" + path + "': " + mappingError,
                    400);
        }
        integrationRequest.put("type", integrationType);
        integrationRequest.put("httpMethod", integrationExt.get("httpMethod"));
        integrationRequest.put("uri", integrationExt.get("uri"));
        Object passthrough = integrationExt.get("passthroughBehavior");
        integrationRequest.put("passthroughBehavior", passthrough instanceof String behavior ? behavior.toUpperCase(Locale.ROOT) : passthrough);
        for (String field : List.of("contentHandling", "timeoutInMillis", "connectionType",
                "connectionId", "credentials", "cacheNamespace", "cacheKeyParameters", "tlsConfig",
                "responseTransferMode")) {
            if (integrationExt.get(field) != null) {
                integrationRequest.put(field, integrationExt.get(field));
            }
        }

        Map<String, String> reqParams = (Map<String, String>) integrationExt.get("requestParameters");
        if (reqParams != null) integrationRequest.put("requestParameters", reqParams);

        Map<String, String> reqTemplates = (Map<String, String>) integrationExt.get("requestTemplates");
        if (reqTemplates != null) integrationRequest.put("requestTemplates", reqTemplates);

        putIntegration(region, apiId, resourceId, httpMethod, integrationRequest);

        // Process integration responses
        Map<String, Object> responses = (Map<String, Object>) integrationExt.get("responses");
        if (responses != null) {
            for (Map.Entry<String, Object> respEntry : responses.entrySet()) {
                String selectionPattern = respEntry.getKey();
                Map<String, Object> respDef = (Map<String, Object>) respEntry.getValue();

                String statusCode = String.valueOf(respDef.getOrDefault("statusCode", "200"));
                String pattern = "default".equals(selectionPattern) ? "" : selectionPattern;

                Map<String, Object> irRequest = new HashMap<>();
                irRequest.put("selectionPattern", pattern);
                irRequest.put("responseParameters", respDef.get("responseParameters"));
                irRequest.put("responseTemplates", respDef.get("responseTemplates"));
                irRequest.put("contentHandling", respDef.get("contentHandling"));

                putIntegrationResponse(region, apiId, resourceId, httpMethod, statusCode, irRequest);

                // Ensure method response exists for this status code
                putMethodResponse(region, apiId, resourceId, httpMethod, statusCode, new HashMap<>());
            }
        }
    }

    // ──────────────────────────── Key helpers ────────────────────────────

    private String apiKey(String region, String apiId) {
        return region + "::" + apiId;
    }

    private String resourceKey(String region, String apiId, String resourceId) {
        return region + "::" + apiId + "::" + resourceId;
    }

    private String deploymentKey(String region, String apiId, String deploymentId) {
        return region + "::" + apiId + "::" + deploymentId;
    }

    private String stageKey(String region, String apiId, String stageName) {
        return region + "::" + apiId + "::" + stageName;
    }

    private String authorizerKey(String region, String apiId, String authorizerId) {
        return region + "::" + apiId + "::" + authorizerId;
    }

    private String requestValidatorKey(String region, String apiId, String validatorId) {
        return region + "::" + apiId + "::" + validatorId;
    }

    private String gatewayResponseKey(String region, String apiId, GatewayResponseType type) {
        return region + "::" + apiId + "::" + type.name();
    }

    private String modelKey(String region, String apiId, String modelName) {
        return region + "::" + apiId + "::" + modelName;
    }

    private String documentationPartKey(String region, String apiId, String partId) {
        return region + "::" + apiId + "::" + partId;
    }

    private String accountKey(String region) {
        return region + "::account";
    }

    private String apiKeyGlobalKey(String region, String apiKeyId) {
        return region + "::" + apiKeyId;
    }

    private String usagePlanKey(String region, String usagePlanId) {
        return region + "::" + usagePlanId;
    }

    private String usagePlanKeyPathKey(String region, String usagePlanId, String keyId) {
        return region + "::" + usagePlanId + "::" + keyId;
    }

    private String domainKey(String region, String domainName) {
        return region + "::" + domainName;
    }

    private String mappingKey(String region, String domainName, String basePath) {
        return region + "::" + domainName + "::" + basePath;
    }

    // ──────────────────────────── VPC Links (v1) ────────────────────────────

    public VpcLink createVpcLink(String region, Map<String, Object> request) {
        String name = (String) request.get("name");
        if (name == null || name.isBlank()) {
            throw new AwsException("BadRequestException", "Vpc link name must be specified", 400);
        }

        @SuppressWarnings("unchecked")
        List<String> targetArns = request.get("targetArns") instanceof List<?> arns
                ? (List<String>) arns : List.of();
        if (targetArns.isEmpty()) {
            throw new AwsException("BadRequestException",
                    "Need at least one target arn to create a vpc link", 400);
        }
        for (String targetArn : targetArns) {
            if (!AwsArnUtils.isArn(targetArn)) {
                throw new AwsException("BadRequestException", "Invalid ARN. ARN is not well formed " + targetArn, 400);
            }
        }

        VpcLink link = new VpcLink();
        link.setId(shortId(10));
        link.setName(name);
        link.setDescription((String) request.get("description"));
        link.setTargetArns(targetArns);
        // Floci has no real VPC to provision against, so the link is immediately usable rather
        // than transitioning PENDING → AVAILABLE as it does in AWS.
        link.setStatus("AVAILABLE");

        link.setTags(requestTags(request));

        vpcLinkStore.put(vpcLinkKey(region, link.getId()), link);
        LOG.infov("Created VPC Link: {0} ({1}) in {2}", link.getName(), link.getId(), region);
        return link;
    }

    public VpcLink getVpcLink(String region, String vpcLinkId) {
        return vpcLinkStore.get(vpcLinkKey(region, vpcLinkId))
                .orElseThrow(() -> ApiGatewayErrors.notFound("Vpc Link"));
    }

    /**
     * Serialize tag writers and replace the map so readers and persistence can safely iterate
     * previously returned maps, as with custom-domain tags.
     */
    public void tagVpcLink(String region, String vpcLinkId, Map<String, String> tags) {
        ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags);
        synchronized (vpcLinkTagLock) {
            VpcLink link = getVpcLink(region, vpcLinkId);
            Map<String, String> merged = new LinkedHashMap<>(link.getTags());
            merged.putAll(tags);
            link.setTags(merged);
            vpcLinkStore.put(vpcLinkKey(region, vpcLinkId), link);
        }
    }

    public void untagVpcLink(String region, String vpcLinkId, List<String> tagKeys) {
        synchronized (vpcLinkTagLock) {
            VpcLink link = getVpcLink(region, vpcLinkId);
            Map<String, String> remaining = new LinkedHashMap<>(link.getTags());
            tagKeys.forEach(remaining::remove);
            link.setTags(remaining);
            vpcLinkStore.put(vpcLinkKey(region, vpcLinkId), link);
        }
    }

    public List<VpcLink> getVpcLinks(String region) {
        return vpcLinkStore.scan(k -> k.startsWith(region + "::"));
    }

    public PaginatedResult<VpcLink> getVpcLinkPage(String region, Integer limit, String position) {
        return pageById(getVpcLinks(region), VpcLink::getId, limit, position);
    }

    /**
     * AWS's patch-operation table for a VPC link supports only {@code replace}, and only on
     * {@code /name} and {@code /description}. Applying anything else is an error rather than a
     * no-op: silently accepting {@code op=remove,path=/name} would have set the name to the
     * supplied value, and silently ignoring an unknown path would report success for a change that
     * never happened.
     */
    public VpcLink updateVpcLink(String region, String vpcLinkId, List<Map<String, String>> patchOperations) {
        VpcLink link = getVpcLink(region, vpcLinkId);
        if (patchOperations != null) {
            for (Map<String, String> op : patchOperations) {
                String operation = op.get("op");
                String path = op.get("path");
                String value = op.get("value");
                if (!"replace".equals(operation)) {
                    throw new AwsException("BadRequestException", "Unsupported operation", 400);
                }
                if (path == null) {
                    throw new AwsException("BadRequestException", "Missing path", 400);
                }
                switch (path) {
                    case "/name" -> link.setName(value);
                    case "/description" -> link.setDescription(value);
                    default -> throw new AwsException("BadRequestException",
                            "Invalid patch path  '" + path + "' specified for op 'replace'. "
                                    + "Must be one of: [/name, /description]", 400);
                }
            }
        }
        vpcLinkStore.put(vpcLinkKey(region, vpcLinkId), link);
        return link;
    }

    public synchronized void deleteVpcLink(String region, String vpcLinkId) {
        getVpcLink(region, vpcLinkId);
        for (RestApi api : getRestApis(region)) {
            firstUse(region, api.getId(), method -> method.getMethodIntegration() != null
                    && vpcLinkId.equals(method.getMethodIntegration().getConnectionId())).ifPresent(use -> {
                throw new AwsException("BadRequestException", "Cannot delete vpc link. Vpc link '" + vpcLinkId
                        + "', is referenced in [" + api.getId() + ":" + use.method().getHttpMethod() + ":"
                        + use.resourceId() + "] in format of [RESTApiId:Method:Resource].", 400);
            });
        }
        vpcLinkStore.delete(vpcLinkKey(region, vpcLinkId));
    }

    private String vpcLinkKey(String region, String vpcLinkId) {
        return region + "::" + vpcLinkId;
    }

    private static String shortId(int length) {
        return UUID.randomUUID().toString().replace("-", "").substring(0, length);
    }


}
