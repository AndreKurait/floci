package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.CustomResourceLiveness;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ec2.VpcEncryptionBlocker;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.VpcEncryptionExclusion;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.efs.EfsResourceType;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.PolicyPrincipalIds;
import io.floci.aws.services.iam.StoredPolicyForm;
import io.floci.aws.services.lambda.DestinationConfigurationAccess.Setting;
import io.floci.aws.services.lambda.EventSourceMappingKeyAuthorizer.Encryption;
import io.floci.aws.services.lambda.EventSourceMappingKeyAuthorizer.FilterCriteriaError;
import io.floci.aws.services.lambda.LambdaEnvironmentKeyAuthorizer.EnvironmentKeyAccess;
import io.floci.aws.services.lambda.durable.DurableExecutionService;
import io.floci.aws.services.lambda.durable.DurableWire;
import io.floci.aws.services.lambda.durable.model.DurableErrorObject;
import io.floci.aws.services.lambda.durable.model.DurableExecution;
import io.floci.aws.services.lambda.durable.model.DurableExecutionStatus;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyRefusedException;
import io.floci.aws.services.lambda.launcher.LambdaInitException;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.FunctionEventInvokeConfig;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.KafkaEventSourceConfig;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFileSystemConfig;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import io.floci.aws.services.lambda.model.MetricsConfig;
import io.floci.aws.services.lambda.model.ProvisionedPollerConfig;
import io.floci.aws.services.lambda.model.ResponseStreamListener;
import io.floci.aws.services.lambda.model.ScalingConfig;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.DeploymentPackage;
import io.floci.aws.services.lambda.zip.SharedPackages;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.lambdaweb.LambdaWebService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3ObjectUpdatedEvent;
import io.floci.aws.services.sqs.SqsService;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Business logic for Lambda function management and invocation.
 */
@ApplicationScoped
public class LambdaService implements ResourceProvider, VpcDependencyProvider {

    private static final Logger LOG = Logger.getLogger(LambdaService.class);
    static final String RECURSIVE_LOOP_ALLOW = "Allow";
    public static final String DEFAULT_UPDATE_RUNTIME_ON = "Auto";
    static final String UPDATE_RUNTIME_ON_MANUAL = "Manual";
    private static final List<String> UPDATE_RUNTIME_ON_VALUES =
            List.of("FunctionUpdate", UPDATE_RUNTIME_ON_MANUAL, DEFAULT_UPDATE_RUNTIME_ON);
    private static final String RUNTIME_VERSION_ARN_PATTERN =
            "((arn:(aws[a-zA-Z-]*):lambda:(eusc-)?[a-z]{2}((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1}::runtime:.+)" // partition-literal[arn-regex]: Lambda model RuntimeVersionArn
            + "|(arn:(aws[a-zA-Z-]*):lambda:(eusc-)?[a-z]{2}((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1}:\\d{12}" // partition-literal[arn-regex]: Lambda model RuntimeVersionArn
            + ":runtime/[A-Za-z0-9_.-]{1,128}/version/[A-Za-z0-9_.-]{1,128}))";
    private static final Pattern RUNTIME_VERSION_ARN = Pattern.compile(RUNTIME_VERSION_ARN_PATTERN);
    private static final int RUNTIME_VERSION_ARN_MIN_LENGTH = 26;
    private static final int RUNTIME_VERSION_ARN_MAX_LENGTH = 2048;

    /**
     * Qualifier constraint the live service enforces, taken from its own ValidationException
     * rather than the API reference, which publishes a laxer pattern. Notably it is ASCII-only,
     * so a non-ASCII digit is rejected here rather than being read as a version number.
     */
    private static final String QUALIFIER_PATTERN = "\\$(LATEST(\\.PUBLISHED)?)|[a-zA-Z0-9-_$]+";
    private static final Pattern QUALIFIER = Pattern.compile(QUALIFIER_PATTERN);
    private static final List<String> INVOKE_LOG_TYPES = List.of("Tail", "None");
    private static final List<String> INVOKE_INVOCATION_TYPES = List.of("DryRun", "RequestResponse", "Event");
    private static final Pattern EFS_ACCESS_POINT_ARN = Pattern.compile(
            "^arn:" + AwsArnUtils.PARTITION_REGEX + ":elasticfilesystem:(?:eusc-)?[a-z]{2}"
                    + "(?:(?:-gov)|(?:-iso[a-z]?))?-[a-z]+-\\d:"
                    + "\\d{12}:" + EfsResourceType.ACCESS_POINT.prefix() + "fsap-[a-f0-9]{17}$");
    private static final Pattern FILE_SYSTEM_LOCAL_MOUNT_PATH = Pattern.compile("^/mnt/[A-Za-z0-9._-]+$");
    private static final Pattern LOG_GROUP_PATTERN = Pattern.compile("[.\\-_/#A-Za-z0-9]+");
    // The model's Topic shape: 1-249 characters, pattern [^.]([a-zA-Z0-9\-_.]+); Topics holds at most 1.
    private static final Pattern TOPIC_PATTERN = Pattern.compile("[^.]([a-zA-Z0-9\\-_.]+)");
    private static final int MAX_TOPIC_LENGTH = 249;
    private static final int MAX_TOPICS = 1;
    private static final int MAX_SOURCE_ACCESS_CONFIGURATIONS = 23;
    // In the order AWS's answer to another value lists them.
    private static final List<String> SOURCE_ACCESS_TYPES = List.of("CLIENT_CERTIFICATE_TLS_AUTH",
            "OAUTHBEARER_AUDIENCE", "OAUTHBEARER_SCOPE", "OAUTHBEARER_AUTH", "IAM_AUTH", "VPC_SUBNET",
            "OAUTHBEARER_IDENTITY_POOL", "VPC_SECURITY_GROUP", "SERVER_ROOT_CA_CERTIFICATE", "IAM_OAUTHBEARER_AUTH",
            "BASIC_AUTH", "SASL_SCRAM_512_AUTH", "VIRTUAL_HOST", "OAUTHBEARER_LOGICAL_CLUSTER", "SASL_SCRAM_256_AUTH");
    private static final int LIST_FUNCTIONS_PAGE_SIZE = 50;
    private static final int FUNCTION_URL_CONFIGS_PAGE_SIZE = 50;
    private static final int MAX_LIST_FUNCTIONS_ITEMS = 10_000;
    private static final String LIST_ALL_FUNCTION_VERSIONS = "ALL";
    private static final int LIST_ESM_PAGE_SIZE = 100;
    private static final int MAX_LIST_ESM_ITEMS = 10_000;
    private static final int MAX_ENVIRONMENT_BYTES = 4096;
    private static final int MAX_ENVIRONMENT_DIAGNOSTIC_BYTES = 5120;
    // UpdateFunctionCode S3Bucket (3-63 characters, [0-9A-Za-z\.\-_]*(?<!\.)) and S3Key (1-1024) shapes.
    private static final Pattern S3_BUCKET_PATTERN = Pattern.compile("[0-9A-Za-z\\.\\-_]*(?<!\\.)");
    // Create/UpdateAlias FunctionVersion (VersionWithLatestPublished: 1-1024, pattern below) and Description (max 256).
    private static final Pattern ALIAS_FUNCTION_VERSION_PATTERN = Pattern.compile("(\\$LATEST(\\.PUBLISHED)?|[0-9]+)");
    // Create/UpdateAlias RoutingConfig: AdditionalVersion, the key of AdditionalVersionWeights.
    private static final Pattern ADDITIONAL_VERSION = Pattern.compile("[0-9]+");
    private static final int DEFAULT_SQS_BATCH_SIZE = 10;
    private static final int DEFAULT_STREAM_BATCH_SIZE = 100;
    private static final int MAX_BATCH_SIZE = 10_000;
    // The model's own Role pattern, which AWS quotes verbatim in its validation message; it
    // already accepts every partition.
    private static final Pattern ROLE_ARN_PATTERN = Pattern.compile(
            "^arn:(aws[a-zA-Z-]*)?:iam::\\d{12}:" + IamResourceType.ROLE.prefix() // partition-literal[arn-regex]: accepts every partition id (aws plus any suffix)
                    + "?[a-zA-Z_0-9+=,.@\\-_/]+$");
    private static final Pattern HANDLER_PATTERN = Pattern.compile("^[^\\s]+$");
    private static final int MAX_HANDLER_LENGTH = 128;
    private static final Pattern TAG_KEY_PATTERN = Pattern.compile("([\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*)");
    private static final int MAX_TAG_KEY_LENGTH = 128;
    private static final Pattern KMS_KEY_ARN_PATTERN = Pattern.compile(
            "^(arn:(aws[a-zA-Z-]*)?:[a-z0-9-.]+:.*)?$"); // partition-literal[arn-regex]: accepts every partition id (aws plus any suffix)
    /**
     * The members of a DurableConfig and an event source mapping have their own pattern text, which AWS prints in the
     * validation message.
     */
    private static final Pattern MODEL_KMS_KEY_ARN_PATTERN = Pattern.compile(
            "(arn:(aws[a-zA-Z-]*)?:[a-z0-9-.]+:.*)|()"); // partition-literal[arn-regex]: accepts every partition id (aws plus any suffix)
    private static final int MAX_DURABLE_EXECUTION_TIMEOUT_SECONDS = 31622400;
    private static final int MAX_DURABLE_RETENTION_DAYS = 90;
    private static final int DEFAULT_DURABLE_RETENTION_DAYS = 14;
    private static final int MAX_FUNCTION_TIMEOUT_SECONDS = 900;
    private static final int SYNC_DURABLE_GRACE_SECONDS = 5;
    private static final int SNAP_START_MAX_EPHEMERAL_STORAGE_MB = 512;
    private static final Pattern SNAP_START_JAVA_RUNTIME = Pattern.compile("java(\\d+)(?:\\.al2023)?");
    private static final Pattern SNAP_START_PYTHON_RUNTIME = Pattern.compile("python3\\.(\\d+)");
    private static final Pattern SNAP_START_DOTNET_RUNTIME = Pattern.compile("dotnet(\\d+)");
    /** A SnapStart init may run this long, or as long as the function's timeout when that is longer. */
    private static final int SNAP_START_MIN_INIT_WAIT_SECONDS = 130;
    private static final String STATE_PENDING = "Pending";
    private static final String STATE_ACTIVE = "Active";
    private static final String STATE_FAILED = "Failed";
    private static final Pattern DURABLE_EXECUTION_NAME_PATTERN = Pattern.compile("[a-zA-Z0-9-_]+");
    private static final Pattern LAYER_VERSION_ARN_PATTERN = Pattern.compile(
            "^" + LambdaArnUtils.LAYER_VERSION_ARN_PATTERN + "$");
    private static final Pattern ALIAS_NAME_PATTERN = Pattern.compile("^(?!^[0-9]+$)([a-zA-Z0-9-_]+)$");
    private static final Pattern FUNCTION_URL_QUALIFIER_PATTERN = Pattern.compile("^(?!^\\d+$)[0-9a-zA-Z-_]+$");
    private static final Pattern EVENT_SOURCE_ARN_PATTERN = Pattern.compile(
            "^arn:(aws[a-zA-Z0-9-]*):([a-zA-Z0-9-])+:((eusc-)?[a-z]{2}((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1})?:(\\d{12})?:(.*)$"); // partition-literal[arn-regex]: accepts every partition id (aws plus any suffix)
    private static final Pattern LIST_ESM_FUNCTION_NAME_PATTERN =
            LambdaArnUtils.NAMESPACED_FUNCTION_NAME_PATTERN;
    // AddPermission members: botocore's PrincipalOrgID, SourceOwner and EventSourceToken shapes.
    private static final Pattern PRINCIPAL_ORG_ID_PATTERN = Pattern.compile("o-[a-z0-9]{10,32}");
    private static final Pattern ACCOUNT_ID_PATTERN = Pattern.compile("\\d{12}");
    // The ResourceArn of PutResourcePolicy and DeleteResourcePolicy: the Lambda model's PolicyResourceArn pattern, which
    // Lambda's refusal quotes (measured on AWS: REP5). A full ARN only, though the CloudFormation schema also
    // allows a short name.
    private static final String RESOURCE_POLICY_ARN_REGEX = "arn:(aws[a-zA-Z-]*)?:lambda:(eusc-)?[a-z]{2}" // partition-literal[arn-regex]: Lambda model PolicyResourceArn
            + "((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1}:\\d{12}:(function:[a-zA-Z0-9-_]+(:(\\$LATEST(\\.PUBLISHED)?"
            + "|[a-zA-Z0-9-_])+)?|runtime/[a-zA-Z0-9-_./]+)";
    private static final Pattern RESOURCE_POLICY_ARN = Pattern.compile(RESOURCE_POLICY_ARN_REGEX);
    private static final Pattern EVENT_SOURCE_TOKEN_PATTERN = Pattern.compile("[a-zA-Z0-9._\\-]+");
    private static final int MAX_EVENT_SOURCE_TOKEN_LENGTH = 256;

    /** botocore lambda/2015-03-31 Runtime shape enum, kept in sync with service-2.json. */
    static final List<String> RUNTIME_VALUES = List.of(
            "nodejs", "nodejs4.3", "nodejs6.10", "nodejs8.10", "nodejs10.x", "nodejs12.x", "nodejs14.x",
            "nodejs16.x", "nodejs18.x", "nodejs20.x", "nodejs22.x", "nodejs24.x", "nodejs26.x",
            "java8", "java8.al2", "java11", "java17", "java21", "java25",
            "python2.7", "python3.6", "python3.7", "python3.8", "python3.9", "python3.10", "python3.11",
            "python3.12", "python3.13", "python3.14", "python3.15",
            "dotnetcore1.0", "dotnetcore2.0", "dotnetcore2.1", "dotnetcore3.1", "dotnet6", "dotnet8", "dotnet10",
            "nodejs4.3-edge", "go1.x", "ruby2.5", "ruby2.7", "ruby3.2", "ruby3.3", "ruby3.4", "ruby4.0",
            "provided", "provided.al2", "provided.al2023",
            "java8.al2023", "java11.al2023", "java17.al2023");
    static final List<String> ARCHITECTURE_VALUES = List.of("x86_64", "arm64");
    private static final List<String> FUNCTION_URL_AUTH_TYPE_VALUES = List.of("NONE", "AWS_IAM");
    private static final List<String> INVOKE_MODE_VALUES = List.of("BUFFERED", "RESPONSE_STREAM");
    private static final List<String> FUNCTION_ARCHITECTURES = List.of("x86_64", "arm64");
    private static final List<String> FUNCTION_RESPONSE_TYPES = List.of("ReportBatchItemFailures");
    private static final List<String> EVENT_SOURCE_MAPPING_METRICS = List.of("EventCount");

    /**
     * Structure members {@code UpdateFunctionConfiguration} accepts. Shape-checked before the
     * function lookup so a malformed member reports SerializationException rather than 404 (#3051),
     * which is why the list is named here rather than left implicit in the extraction below.
     */
    private static final List<String> CONFIG_STRUCTURE_MEMBERS = List.of(
            "Environment", "EphemeralStorage", "TracingConfig", "DeadLetterConfig",
            "VpcConfig", "SnapStart", "LoggingConfig", "ImageConfig", "DurableConfig");

    private static final Executor REACTIVE_SYNC_THREADS =
            task -> Thread.ofVirtual().name("lambda-reactive-s3-sync").start(task);

    private static final Executor SNAP_START_INIT_THREADS =
            task -> Thread.ofVirtual().name("lambda-snapstart-init").start(task);

    private final LambdaFunctionStore functionStore;
    private final LambdaExecutorService executorService;
    private final LambdaConcurrencyLimiter concurrencyLimiter;
    private final WarmPool warmPool;
    private final CodeStore codeStore;
    private final ZipExtractor zipExtractor;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final EsmStore esmStore;
    private final LambdaAliasStore aliasStore;
    private final LambdaTargetResolver targetResolver;
    private final S3Service s3Service;
    private final SharedPackages sharedPackages;
    private final SqsService sqsService;
    private final SqsEventSourcePoller poller;
    private final KinesisEventSourcePoller kinesisPoller;
    private final DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller;
    private final StorageFactory storageFactory;
    private final LambdaLayerService layerService;
    private final LambdaCodeSigningConfigService codeSigningConfigService;
    private final Map<String, PendingReactiveSync> pendingReactiveSyncs = new ConcurrentHashMap<>();
    private final Map<String, Integer> runningReactiveSyncs = new ConcurrentHashMap<>();
    private final Map<String, String> failedReactiveSyncs = new ConcurrentHashMap<>();
    private final Ec2Service ec2Service;
    /** Null in the constructors tests use, exactly as the other optional collaborators above are. */
    private final CustomResourceLiveness customResourceLiveness;
    private final DurableExecutionService durableExecutionService;
    private final ObjectMapper objectMapper;
    /** Holds the principals resource policies name; null where nothing does, as in tests of the functions alone. */
    private IamService iamService;
    // Floci's ECR, which an image function's tag is resolved to a digest through; null in a test without it.
    private final EcrService ecrService;
    // null in unit tests, which check no execution role
    private final EventSourceReadAccess readAccess;
    // null in unit tests, which check no execution role's trust policy
    private final LambdaExecutionRoleTrust executionRoleTrust;
    /** Null where the service is built without IAM, as in unit tests. */
    private final DestinationConfigurationAccess destinationAccess;
    private final FunctionNetworkAccess networkAccess;
    // null in unit tests, which check no key the variables of a function are kept under
    private final LambdaEnvironmentKeyAuthorizer environmentKeys;
    // null in unit tests, which read no code from S3
    private final LambdaPackageAccess packageAccess;
    // null in unit tests, where naming a key for filter criteria then fails
    private final EventSourceMappingKeyAuthorizer filterKeys;
    // null in unit tests, which map sources nothing holds; it decides no permission
    private final EventSourceLookup sourceLookup;
    // Held from the look for another mapping of the same source and function until the new one is stored.
    private final Object mappingCreation = new Object();
    private Map<String, Integer> versionCounters = new ConcurrentHashMap<>();
    private Map<String, FunctionEventInvokeConfig> eventInvokeConfigs = new ConcurrentHashMap<>();
    private final Set<String> creatingFunctions = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Object> policyMutationLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> versionCounterLocks = new ConcurrentHashMap<>();
    private final SignedMarkers listFunctionMarkers = new SignedMarkers();
    private final SignedMarkers codeSigningFunctionMarkers = new SignedMarkers();
    private final SignedMarkers functionUrlMarkers = new SignedMarkers();
    private final SignedMarkers eventSourceMappingMarkers = new SignedMarkers();

    /**
     * Package-private constructor for testing without CDI. Config defaults
     * (timeout=3, memory=128) apply. A real {@link LambdaConcurrencyLimiter}
     * with AWS-default limits is wired so concurrency operations exercise
     * the same validation and bookkeeping as production rather than
     * silently no-op'ing past null checks.
     */
    LambdaService(LambdaFunctionStore functionStore,
                  WarmPool warmPool,
                  CodeStore codeStore,
                  ZipExtractor zipExtractor,
                  RegionResolver regionResolver) {
        this(functionStore, warmPool, codeStore, zipExtractor, null, regionResolver);
    }

    /** Package-private constructor for testing with a supplied config (e.g. for hot-reload tests). */
    LambdaService(LambdaFunctionStore functionStore,
                  WarmPool warmPool,
                  CodeStore codeStore,
                  ZipExtractor zipExtractor,
                  EmulatorConfig config,
                  RegionResolver regionResolver) {
        this(functionStore, warmPool, codeStore, zipExtractor, config, regionResolver, null);
    }

    /** Package-private constructor for persistence tests: supplies a real storage factory. */
    LambdaService(LambdaFunctionStore functionStore,
                  WarmPool warmPool,
                  CodeStore codeStore,
                  ZipExtractor zipExtractor,
                  EmulatorConfig config,
                  RegionResolver regionResolver,
                  StorageFactory storageFactory) {
        this(functionStore, warmPool, codeStore, zipExtractor, config, regionResolver, storageFactory, null);
    }

    /** Package-private constructor for tests that attach functions to EC2 resources. */
    LambdaService(LambdaFunctionStore functionStore,
                  WarmPool warmPool,
                  CodeStore codeStore,
                  ZipExtractor zipExtractor,
                  EmulatorConfig config,
                  RegionResolver regionResolver,
                  StorageFactory storageFactory,
                  Ec2Service ec2Service) {
        this(functionStore, warmPool, codeStore, zipExtractor, config, regionResolver, storageFactory, ec2Service,
                null);
    }

    /** Package-private constructor for tests that resolve an image function's digest through a supplied ECR. */
    LambdaService(LambdaFunctionStore functionStore,
                  WarmPool warmPool,
                  CodeStore codeStore,
                  ZipExtractor zipExtractor,
                  EmulatorConfig config,
                  RegionResolver regionResolver,
                  StorageFactory storageFactory,
                  Ec2Service ec2Service,
                  EcrService ecrService) {
        this.ecrService = ecrService;
        this.readAccess = null;
        this.executionRoleTrust = null;
        this.destinationAccess = null;
        this.networkAccess = null;
        this.environmentKeys = null;
        this.packageAccess = null;
        this.filterKeys = null;
        this.sourceLookup = null;
        this.functionStore = functionStore;
        this.executorService = null;
        this.concurrencyLimiter = new LambdaConcurrencyLimiter();
        this.warmPool = warmPool;
        this.codeStore = codeStore;
        this.zipExtractor = zipExtractor;
        this.config = config;
        this.regionResolver = regionResolver;
        this.esmStore = storageFactory != null ? new EsmStore(storageFactory) : null;
        this.aliasStore = storageFactory != null ? new LambdaAliasStore(storageFactory) : null;
        this.targetResolver = new LambdaTargetResolver(functionStore, aliasStore);
        this.s3Service = null;
        this.sharedPackages = new SharedPackages(null, codeStore);
        this.sqsService = null;
        this.poller = null;
        this.kinesisPoller = null;
        this.dynamodbStreamsPoller = null;
        this.storageFactory = storageFactory;
        this.layerService = null;
        this.ec2Service = ec2Service;
        this.customResourceLiveness = null;
        this.durableExecutionService = null;
        this.codeSigningConfigService = storageFactory == null
                ? null : new LambdaCodeSigningConfigService(storageFactory, regionResolver);
        this.objectMapper = JacksonConfig.jsonMapper();
    }

    LambdaService(LambdaFunctionStore functionStore,
                  LambdaExecutorService executorService,
                  LambdaConcurrencyLimiter concurrencyLimiter,
                  WarmPool warmPool,
                  CodeStore codeStore,
                  ZipExtractor zipExtractor,
                  EmulatorConfig config,
                  RegionResolver regionResolver,
                  EsmStore esmStore,
                  LambdaAliasStore aliasStore,
                  LambdaTargetResolver targetResolver,
                  S3Service s3Service,
                  SqsService sqsService,
                  SqsEventSourcePoller poller,
                  KinesisEventSourcePoller kinesisPoller,
                  DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller,
                  StorageFactory storageFactory,
                  LambdaLayerService layerService,
                  Ec2Service ec2Service,
                  CustomResourceLiveness customResourceLiveness,
                  DurableExecutionService durableExecutionService,
                  ObjectMapper objectMapper) {
        this(functionStore, executorService, concurrencyLimiter, warmPool, codeStore, zipExtractor, config,
                regionResolver, esmStore, aliasStore, targetResolver, s3Service, sqsService, poller,
                kinesisPoller, dynamodbStreamsPoller, storageFactory, layerService, ec2Service,
                customResourceLiveness, durableExecutionService, objectMapper, null);
    }

    public LambdaService(LambdaFunctionStore functionStore,
                         LambdaExecutorService executorService,
                         LambdaConcurrencyLimiter concurrencyLimiter,
                         WarmPool warmPool,
                         CodeStore codeStore,
                         ZipExtractor zipExtractor,
                         EmulatorConfig config,
                         RegionResolver regionResolver,
                         EsmStore esmStore,
                         LambdaAliasStore aliasStore,
                         LambdaTargetResolver targetResolver,
                         S3Service s3Service,
                         SqsService sqsService,
                         SqsEventSourcePoller poller,
                         KinesisEventSourcePoller kinesisPoller,
                         DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller,
                         StorageFactory storageFactory,
                         LambdaLayerService layerService,
                         Ec2Service ec2Service,
                         CustomResourceLiveness customResourceLiveness,
                         DurableExecutionService durableExecutionService,
                         ObjectMapper objectMapper,
                         LambdaCodeSigningConfigService codeSigningConfigService) {
        this(functionStore, executorService, concurrencyLimiter, warmPool, codeStore, zipExtractor, config,
                regionResolver, esmStore, aliasStore, targetResolver, s3Service, sqsService, poller,
                kinesisPoller, dynamodbStreamsPoller, storageFactory, layerService, ec2Service,
                customResourceLiveness, durableExecutionService, objectMapper, codeSigningConfigService, null);
    }

    public LambdaService(LambdaFunctionStore functionStore,
                         LambdaExecutorService executorService,
                         LambdaConcurrencyLimiter concurrencyLimiter,
                         WarmPool warmPool,
                         CodeStore codeStore,
                         ZipExtractor zipExtractor,
                         EmulatorConfig config,
                         RegionResolver regionResolver,
                         EsmStore esmStore,
                         LambdaAliasStore aliasStore,
                         LambdaTargetResolver targetResolver,
                         S3Service s3Service,
                         SqsService sqsService,
                         SqsEventSourcePoller poller,
                         KinesisEventSourcePoller kinesisPoller,
                         DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller,
                         StorageFactory storageFactory,
                         LambdaLayerService layerService,
                         Ec2Service ec2Service,
                         CustomResourceLiveness customResourceLiveness,
                         DurableExecutionService durableExecutionService,
                         ObjectMapper objectMapper,
                         LambdaCodeSigningConfigService codeSigningConfigService,
                         EcrService ecrService) {
        this(functionStore, executorService, concurrencyLimiter, warmPool, codeStore, zipExtractor, config,
                regionResolver, esmStore, aliasStore, targetResolver, s3Service, sqsService, poller,
                kinesisPoller, dynamodbStreamsPoller, storageFactory, layerService, ec2Service,
                customResourceLiveness, durableExecutionService, objectMapper, codeSigningConfigService, ecrService,
                null);
    }

    public LambdaService(LambdaFunctionStore functionStore,
                         LambdaExecutorService executorService,
                         LambdaConcurrencyLimiter concurrencyLimiter,
                         WarmPool warmPool,
                         CodeStore codeStore,
                         ZipExtractor zipExtractor,
                         EmulatorConfig config,
                         RegionResolver regionResolver,
                         EsmStore esmStore,
                         LambdaAliasStore aliasStore,
                         LambdaTargetResolver targetResolver,
                         S3Service s3Service,
                         SqsService sqsService,
                         SqsEventSourcePoller poller,
                         KinesisEventSourcePoller kinesisPoller,
                         DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller,
                         StorageFactory storageFactory,
                         LambdaLayerService layerService,
                         Ec2Service ec2Service,
                         CustomResourceLiveness customResourceLiveness,
                         DurableExecutionService durableExecutionService,
                         ObjectMapper objectMapper,
                         LambdaCodeSigningConfigService codeSigningConfigService,
                         EcrService ecrService,
                         EventSourceReadAccess readAccess) {
        this(functionStore, executorService, concurrencyLimiter, warmPool, codeStore, zipExtractor, config,
                regionResolver, esmStore, aliasStore, targetResolver, s3Service, sqsService, poller,
                kinesisPoller, dynamodbStreamsPoller, storageFactory, layerService, ec2Service,
                customResourceLiveness, durableExecutionService, objectMapper, codeSigningConfigService, ecrService,
                readAccess, null);
    }

    public LambdaService(LambdaFunctionStore functionStore,
                         LambdaExecutorService executorService,
                         LambdaConcurrencyLimiter concurrencyLimiter,
                         WarmPool warmPool,
                         CodeStore codeStore,
                         ZipExtractor zipExtractor,
                         EmulatorConfig config,
                         RegionResolver regionResolver,
                         EsmStore esmStore,
                         LambdaAliasStore aliasStore,
                         LambdaTargetResolver targetResolver,
                         S3Service s3Service,
                         SqsService sqsService,
                         SqsEventSourcePoller poller,
                         KinesisEventSourcePoller kinesisPoller,
                         DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller,
                         StorageFactory storageFactory,
                         LambdaLayerService layerService,
                         Ec2Service ec2Service,
                         CustomResourceLiveness customResourceLiveness,
                         DurableExecutionService durableExecutionService,
                         ObjectMapper objectMapper,
                         LambdaCodeSigningConfigService codeSigningConfigService,
                         EcrService ecrService,
                         EventSourceReadAccess readAccess,
                         LambdaExecutionRoleTrust executionRoleTrust) {
        this(functionStore, executorService, concurrencyLimiter, warmPool, codeStore, zipExtractor, config,
                regionResolver, esmStore, aliasStore, targetResolver, s3Service, sqsService, poller,
                kinesisPoller, dynamodbStreamsPoller, storageFactory, layerService, ec2Service,
                customResourceLiveness, durableExecutionService, objectMapper, codeSigningConfigService, ecrService,
                readAccess, executionRoleTrust, null, null, null, null, null, null);
    }

    @Inject
    public LambdaService(LambdaFunctionStore functionStore,
                         LambdaExecutorService executorService,
                         LambdaConcurrencyLimiter concurrencyLimiter,
                         WarmPool warmPool,
                         CodeStore codeStore,
                         ZipExtractor zipExtractor,
                         EmulatorConfig config,
                         RegionResolver regionResolver,
                         EsmStore esmStore,
                         LambdaAliasStore aliasStore,
                         LambdaTargetResolver targetResolver,
                         S3Service s3Service,
                         SqsService sqsService,
                         SqsEventSourcePoller poller,
                         KinesisEventSourcePoller kinesisPoller,
                         DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller,
                         StorageFactory storageFactory,
                         LambdaLayerService layerService,
                         Ec2Service ec2Service,
                         CustomResourceLiveness customResourceLiveness,
                         DurableExecutionService durableExecutionService,
                         ObjectMapper objectMapper,
                         LambdaCodeSigningConfigService codeSigningConfigService,
                         EcrService ecrService,
                         EventSourceReadAccess readAccess,
                         LambdaExecutionRoleTrust executionRoleTrust,
                         LambdaEnvironmentKeyAuthorizer environmentKeys,
                         LambdaPackageAccess packageAccess,
                         EventSourceMappingKeyAuthorizer filterKeys,
                         EventSourceLookup sourceLookup,
                         DestinationConfigurationAccess destinationAccess,
                         FunctionNetworkAccess networkAccess) {
        this.destinationAccess = destinationAccess;
        this.networkAccess = networkAccess;
        this.readAccess = readAccess;
        this.executionRoleTrust = executionRoleTrust;
        this.environmentKeys = environmentKeys;
        this.packageAccess = packageAccess;
        this.filterKeys = filterKeys;
        this.sourceLookup = sourceLookup;
        this.ecrService = ecrService;
        this.customResourceLiveness = customResourceLiveness;
        this.durableExecutionService = durableExecutionService;
        this.functionStore = functionStore;
        this.executorService = executorService;
        this.concurrencyLimiter = concurrencyLimiter;
        this.warmPool = warmPool;
        this.codeStore = codeStore;
        this.zipExtractor = zipExtractor;
        this.config = config;
        this.regionResolver = regionResolver;
        this.esmStore = esmStore;
        this.aliasStore = aliasStore;
        this.targetResolver = targetResolver;
        this.s3Service = s3Service;
        this.sharedPackages = new SharedPackages(s3Service, codeStore);
        this.sqsService = sqsService;
        this.poller = poller;
        this.kinesisPoller = kinesisPoller;
        this.dynamodbStreamsPoller = dynamodbStreamsPoller;
        this.storageFactory = storageFactory;
        this.layerService = layerService;
        this.ec2Service = ec2Service;
        this.codeSigningConfigService = codeSigningConfigService;
        this.objectMapper = objectMapper;
    }

    // Real AWS validates a function's Layers eagerly at CreateFunction/UpdateFunctionConfiguration
    // time with InvalidParameterValueException, not lazily at invoke time - resolveLayerByArn's
    // caller in ContainerLauncher only logs a warning and silently launches without the layer's
    // content mounted, which was previously the only signal at all for a bad ARN, even a typo
    // caught at attach time on real AWS. A layer deleted *after* being attached stays with the
    // functions that have it, and so does a layer another account shared with them when its owner
    // deletes it or takes the permission back (LambdaLayerService#keepForHolders).
    //
    // An ARN naming another account or another partition is answered on the live service by the
    // layer's resource policy: a public layer resolves, and everything else is
    // AccessDeniedException. Measured on CreateFunction in ap-southeast-1, a foreign-account ARN
    // and a cross-partition ARN return the same AccessDeniedException, so Floci returns that for
    // both rather than inventing a distinction the API does not make.
    //
    // Floci cannot fetch real AWS content, so it cannot tell a public layer from a private one.
    // It does hold a layer another account of this Floci published and granted to the caller with
    // AddLayerVersionPermission, and that resolves when the layer's policy allows the caller. Refusing
    // is the faithful default for every other foreign ARN: it is the answer AWS gives to every
    // foreign ARN except a public or granted layer. floci.services.lambda
    // .accept-external-layer-arns records a same-partition foreign ARN unresolved instead, which
    // is what a stack attaching Powertools or the AppConfig extension needs. Cross-partition
    // stays refused even then, because partitions are isolated and no policy can reach across
    // one, and because GetLayerVersionByArn already calls such an ARN invalid.
    //
    // A version its owner took back or deleted but keeps for the functions of the caller's account is refused
    // here whatever that flag says: those functions run with it, nothing new attaches it, and recorded
    // unresolved it would be mounted into the new function at launch like into the ones that had it.
    void validateLayersResolvable(List<String> layerArns) {
        if (layerArns == null || layerService == null) return;
        for (String arn : layerArns) {
            if (layerService.resolveLayerByArn(arn) != null) {
                continue;
            }
            if (layerService.isForeignLayerArn(arn)) {
                if (layerService.isSharedWithCaller(arn)) {
                    LOG.debugv("Layer {0} is shared with the caller by its policy; recorded on the function", arn);
                    continue;
                }
                if (!layerService.isForeignPartitionLayerArn(arn) && AwsManagedLayers.find(arn).isPresent()) {
                    // A layer AWS publishes for every account: it resolves for any caller, as on the live service.
                    LOG.debugv("Layer {0} is an AWS-managed layer; recorded on the function", arn);
                    continue;
                }
                boolean acceptable = !layerService.isForeignPartitionLayerArn(arn)
                        && !layerService.isKeptForCaller(arn)
                        && config != null
                        && config.services().lambda().acceptExternalLayerArns();
                if (!acceptable) {
                    String action = IamAuthorizedActions.actionFor("lambda", "GetLayerVersion");
                    throw new AwsException("AccessDeniedException",
                            "User is not authorized to perform: " + action + " on resource: " + arn + " "
                                    + PolicyType.RESOURCE_BASED_POLICY.noAllow(action), 403);
                }
                LOG.warnv("Layer {0} belongs to another account; recorded on the function but its"
                        + " content will not be mounted at /opt", arn);
                continue;
            }
            throw new AwsException("InvalidParameterValueException",
                    "Layer version " + arn + " does not exist.", 400);
        }
    }

    /** Package-private accessor for tests that want to assert limiter state directly. */
    LambdaConcurrencyLimiter concurrencyLimiter() {
        return concurrencyLimiter;
    }

    @PostConstruct
    void init() {
        initializeStorage();
        rehydrateConcurrency();
        settlePendingVersions();
    }

    /**
     * Version counters and event-invoke configs are durable Lambda state: a counter
     * lost on restart re-issues already-used version numbers from PublishVersion, and
     * so would one dropped with its function, which is why it outlives DeleteFunction.
     * Wrapped through the same "lambda" storage key as the function store.
     */
    void initializeStorage() {
        if (storageFactory == null) {
            return; // keeps non-CDI unit tests working
        }
        this.versionCounters = new StorageBackedMap<>(storageFactory.create("lambda",
                "lambda-version-counters.json", new TypeReference<Map<String, Integer>>() {}));
        this.eventInvokeConfigs = new StorageBackedMap<>(storageFactory.create("lambda",
                "lambda-event-invoke-configs.json",
                new TypeReference<Map<String, FunctionEventInvokeConfig>>() {}));
    }

    /**
     * Rehydrates reserved concurrency into the limiter from persisted function state.
     * Without this, restarts leave {@code totalReserved()=0} and allow validatePut /
     * unreserved-pool sizing to drift until each function is re-Put.
     */
    void rehydrateConcurrency() {
        if (concurrencyLimiter == null) {
            return;
        }
        int count = 0;
        for (LambdaFunction fn : functionStore.listAll()) {
            // Reserved concurrency is a function-level property; published
            // versions share the $LATEST record's value. Skip non-$LATEST
            // entries to avoid double-counting into totalReserved().
            if (!"$LATEST".equals(fn.getVersion())) {
                continue;
            }
            Integer reserved = fn.getReservedConcurrentExecutions();
            if (reserved != null) {
                concurrencyLimiter.setReserved(fn.getFunctionArn(), reserved);
                count++;
            }
        }
        if (count > 0) {
            LOG.infov("Restored reserved concurrency for {0} function(s)", count);
        }
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (LambdaFunction fn : functionStore.listAll()) {
            if (!"$LATEST".equals(fn.getVersion())) {
                continue;
            }
            String arn = fn.getFunctionArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "lambda:function", "lambda",
                    parsed.region(), parsed.accountId(),
                    fn.getLastModified() > 0 ? Instant.ofEpochMilli(fn.getLastModified()) : Instant.now(),
                    fn.getTags() != null ? fn.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("lambda:function", "lambda", true));
    }

    /**
     * Creates the function for another service that has checked its own caller for the customer managed key it names,
     * or has none to check. With IAM enforcement on, its code cannot be an S3 object, which is read for a caller.
     */
    public LambdaFunction createFunction(String region, Map<String, Object> request) {
        return createFunction(region, request, EnvironmentKeyAccess.UNCHECKED, packageReads(null), false);
    }

    /**
     * Creates the function for {@code caller}, which a customer managed key it names has to allow what Lambda asks of
     * KMS ({@link LambdaEnvironmentKeyAuthorizer#access}), and which has to be allowed to read the S3 object it names
     * as its code ({@link LambdaPackageAccess}).
     */
    public LambdaFunction createFunction(String region, Map<String, Object> request, Caller caller) {
        return createFunction(region, request, environmentKeyAccess(caller), packageReads(caller), false);
    }

    /**
     * As {@link #createFunction(String, Map, Caller)}, for a stack that goes back to a function it had: its image may
     * be one of another Region's registry, which an earlier version took.
     */
    public LambdaFunction restoreFunction(String region, Map<String, Object> request, Caller caller) {
        return createFunction(region, request, environmentKeyAccess(caller), packageReads(caller), true);
    }

    private LambdaFunction createFunction(String region, Map<String, Object> request, EnvironmentKeyAccess access,
                                          LambdaPackageAccess.Reads reads, boolean restores) {
        Object codeSigningConfigValue = request.get("CodeSigningConfigArn");
        if (codeSigningConfigValue == null) {
            return createFunctionInternal(region, request, access, reads, restores);
        }
        if (codeSigningConfigService == null) {
            throw new IllegalStateException("Lambda code-signing configuration service is unavailable");
        }
        String codeSigningConfigArn = codeSigningConfigValue.toString();
        // Keep the configuration alive until the function record is stored. DeleteCodeSigningConfig
        // uses the same lock while checking attached functions, so a concurrent create cannot
        // validate a configuration and then leave a dangling attachment after deletion.
        return codeSigningConfigService.withConfigLock(codeSigningConfigArn,
                () -> createFunctionInternal(region, request, access, reads, restores));
    }

    private LambdaFunction createFunctionInternal(String region, Map<String, Object> request,
                                                  EnvironmentKeyAccess access, LambdaPackageAccess.Reads reads,
                                                  boolean restores) {
        Map<String, Object> environment = structureMember(request, "Environment");
        Map<String, String> environmentVariables = environmentVariables(environment);
        Map<String, Object> ephemeralStorage = structureMember(request, "EphemeralStorage");
        Map<String, Object> tracingConfig = structureMember(request, "TracingConfig");
        Map<String, Object> deadLetterConfig = structureMember(request, "DeadLetterConfig");
        Map<String, Object> vpcConfig = structureMember(request, "VpcConfig");
        Map<String, Object> snapStart = structureMember(request, "SnapStart");
        Map<String, Object> loggingConfig = structureMember(request, "LoggingConfig");
        Map<String, Object> imageConfig = structureMember(request, "ImageConfig");
        Map<String, Object> durableConfig = structureMember(request, "DurableConfig");
        Map<String, Object> tenancyConfig = structureMember(request, "TenancyConfig");
        Map<String, Object> code = structureMember(request, "Code");

        String functionName = (String) request.get("FunctionName");
        String role = (String) request.get("Role");
        String handler = (String) request.get("Handler");
        String runtime = (String) request.get("Runtime");
        validateEnum(request.get("PackageType"), "packageType", List.of("Zip", "Image"));
        String packageType = request.getOrDefault("PackageType", "Zip").toString();
        String description = (String) request.get("Description");
        String codeSigningConfigArn = request.get("CodeSigningConfigArn") == null
                ? null : request.get("CodeSigningConfigArn").toString();
        DurableConfigRequest durable = durableConfigRequest(durableConfig);
        int defaultTimeout = config != null ? config.services().lambda().defaultTimeoutSeconds() : 3;
        if (durable != null) {
            if (durable.executionTimeout() == null) {
                throw new AwsException("InvalidParameterValueException",
                        "You cannot create a function with a durable configuration without an executionTimeout", 400);
            }
            defaultTimeout = Math.min(durable.executionTimeout(), MAX_FUNCTION_TIMEOUT_SECONDS);
        }
        int timeout = toInt(request.get("Timeout"), defaultTimeout);
        int defaultMemory = config != null ? config.services().lambda().defaultMemoryMb() : LambdaFunction.MIN_MEMORY_MB;
        int memorySize = validatedConfigurationInteger(request.getOrDefault("MemorySize", defaultMemory),
                "MemorySize", LambdaFunction.MIN_MEMORY_MB, LambdaFunction.MAX_MEMORY_MB);

        if (functionName == null || functionName.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "FunctionName is required", 400);
        }
        // Accept bare name, partial ARN, or full ARN. Normalize to the short
        // name so duplicate detection works regardless of which form the
        // caller supplies across successive calls.
        functionName = canonicalFunctionName(region, functionName);
        if (role == null || role.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "Role is required", 400);
        }
        validatePattern(role, "role", ROLE_ARN_PATTERN);
        if ("Zip".equals(packageType) && (handler == null || handler.isBlank())) {
            throw new AwsException("InvalidParameterValueException", "Handler is required", 400);
        }
        validatePattern(handler, "handler", HANDLER_PATTERN);
        validateMaxLength(handler, "handler", 128);
        if ("Zip".equals(packageType) && (runtime == null || runtime.isBlank())) {
            throw new AwsException("InvalidParameterValueException", "Runtime is required for Zip package type", 400);
        }
        validateEnum(runtime, "runtime", RUNTIME_VALUES);
        validateMaxLength(description, "description", 256);
        if (codeSigningConfigArn != null) {
            if (codeSigningConfigService == null) {
                throw new IllegalStateException("Lambda code-signing configuration service is unavailable");
            }
            codeSigningConfigService.requireForAttachment(
                    region, regionResolver.getAccountId(), codeSigningConfigArn);
        }

        @SuppressWarnings("unchecked")
        Map<String, String> tags = (Map<String, String>) request.get("Tags");
        validateTagKeys(tags);
        List<String> architectures = validateArchitectures(request.get("Architectures"));
        requireAssumableRole(role, regionResolver.buildArn("lambda", region,
                LambdaResourceType.FUNCTION.prefix() + functionName));

        LambdaFunction fn = new LambdaFunction();
        fn.setAccountId(regionResolver.getAccountId());
        fn.setFunctionName(functionName);
        fn.setFunctionArn(regionResolver.buildArn("lambda", region, LambdaResourceType.FUNCTION.prefix() + functionName));
        fn.setRuntime(runtime);
        fn.setRole(role);
        fn.setHandler(handler);
        fn.setDescription(description);
        fn.setTimeout(timeout);
        fn.setMemorySize(memorySize);
        fn.setPackageType(packageType);
        fn.setState("Active");
        fn.setLastModified(System.currentTimeMillis());
        fn.revise();
        fn.setCodeSigningConfigArn(codeSigningConfigArn);

        // Handle environment variables
        if (environment != null) {
            if (environmentVariables != null) fn.setEnvironment(environmentVariables);
        }

        // Handle tags
        if (tags != null) fn.setTags(tags);

        if (architectures != null && !architectures.isEmpty()) {
            fn.setArchitectures(new ArrayList<>(architectures));
        }

        // EphemeralStorage
        if (ephemeralStorage != null) {
            fn.setEphemeralStorageSize(toInt(ephemeralStorage.get("Size"), 512));
        }

        // TracingConfig
        if (tracingConfig != null) {
            Object mode = tracingConfig.get("Mode");
            fn.setTracingMode(mode != null ? mode.toString() : "PassThrough");
        }

        // DeadLetterConfig
        if (deadLetterConfig != null) {
            fn.setDeadLetterTargetArn((String) deadLetterConfig.get("TargetArn"));
            requireAllowedTarget(Setting.DEAD_LETTER_CONFIG, role, fn.getDeadLetterTargetArn(), fn.getFunctionArn());
        }

        // Layers
        validateArnList(request.get("Layers"), "layers", LAYER_VERSION_ARN_PATTERN, 5);
        @SuppressWarnings("unchecked")
        List<String> layers = (List<String>) request.get("Layers");
        if (layers != null) {
            validateLayersResolvable(layers);
            fn.setLayers(new ArrayList<>(layers));
        }

        if (request.containsKey("KMSKeyArn")) {
            Object kmsKeyArn = request.get("KMSKeyArn");
            validatePattern(kmsKeyArn, "kmsKeyArn", KMS_KEY_ARN_PATTERN);
            fn.setKmsKeyArn(configurableKey(access, (String) kmsKeyArn, fn.getFunctionArn()));
        }

        if (vpcConfig != null) {
            fn.setVpcConfig(vpcConfig);
            fn.setVpcId(resolveVpcId(region, vpcConfig));
            requireConnectableRole(role, fn.getFunctionArn(), vpcConfig);
        }

        fn.setTenantIsolationMode(tenantIsolationMode(tenancyConfig));
        applySnapStart(fn, snapStart);
        applyDurableConfig(fn, durable);
        applyLoggingConfig(fn, loggingConfig);

        List<LambdaFileSystemConfig> fileSystemConfigs =
                parseFileSystemConfigs(request.get("FileSystemConfigs"));
        validateFileSystemVpcConfig(fileSystemConfigs, fn.getVpcConfig());
        requireSnapStartCompatible(fn, fn.getSnapStartApplyOn(), runtime, fn.getEphemeralStorageSize(),
                fileSystemConfigs);
        fn.setFileSystemConfigs(fileSystemConfigs);

        // ImageConfig (PackageType=Image overrides)
        if (imageConfig != null) {
            if (imageConfig.get("Command") instanceof List<?> cmd) {
                fn.setImageConfigCommand(cmd.stream().map(Object::toString).toList());
            }
            if (imageConfig.get("EntryPoint") instanceof List<?> ep) {
                fn.setImageConfigEntryPoint(ep.stream().map(Object::toString).toList());
            }
            if (imageConfig.get("WorkingDirectory") instanceof String wd) {
                fn.setImageConfigWorkingDirectory(wd);
            }
        }

        // Claim the canonical ARN before touching its code directory. A competing create must
        // fail even while the first package is extracting and the store has no entry yet.
        if (!creatingFunctions.add(fn.getFunctionArn())) {
            throw functionAlreadyExists(functionName);
        }
        try {
            if (functionStore.get(region, functionName).isPresent()) {
                throw functionAlreadyExists(functionName);
            }
            deployFunctionCode(fn, code, region, reads, restores);
            saveHoldingSubnets(region, fn, vpcConfig != null, true);
        } finally {
            creatingFunctions.remove(fn.getFunctionArn());
        }
        LOG.infov("Created Lambda function: {0} in region {1}", functionName, region);
        warmPool.deployed(fn, null);
        if (Boolean.TRUE.equals(request.get("Publish"))) {
            return publishVersion(region, functionName, null);
        }
        return fn;
    }

    private static AwsException functionAlreadyExists(String functionName) {
        return new AwsException("ResourceConflictException", "Function already exist: " + functionName, 409);
    }

    private void deployFunctionCode(LambdaFunction fn, Map<String, Object> code, String region,
                                    LambdaPackageAccess.Reads reads, boolean restores) {
        if (code != null) {
            String imageUri = (String) code.get("ImageUri");
            if (imageUri != null) {
                AwsException refusal = checkSourceImage(region, imageUri, restores);
                if (refusal != null) {
                    throw refusal;
                }
                fn.setImageUri(imageUri);
                fn.setResolvedImageUri(resolveImageUri(imageUri));
            }
            String zipFileBase64 = (String) code.get("ZipFile");
            if (zipFileBase64 != null) {
                fn.setS3Bucket(null);
                fn.setS3Key(null);
                extractZipCode(fn, zipFileBase64, region);
            }
            String s3Bucket = (String) code.get("S3Bucket");
            String s3Key = (String) code.get("S3Key");
            if (s3Bucket != null && s3Key != null) {
                if ("hot-reload".equals(s3Bucket)) {
                    applyHotReload(fn, s3Key);
                } else {
                    extractZipCodeFromS3(fn, s3Bucket, s3Key, (String) code.get("S3ObjectVersion"), region, reads);
                }
            }
        }
    }

    public LambdaFunction getFunction(String region, String functionName) {
        String canonical = canonicalFunctionName(region, functionName);
        return functionStore.get(region, canonical)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Function not found: " + functionName, 404));
    }

    /**
     * The VPC a function is stored in, for an IAM read of lambda:VpcIds on a request that names no VPC configuration:
     * null when the function is in no VPC or is not there, which the handler then refuses for its own reason.
     */
    public String storedVpcId(String region, String functionName) {
        try {
            return getFunction(region, functionName).getVpcId();
        } catch (AwsException expected) {
            return null;
        }
    }

    public String getFunctionRecursionConfig(String region, String functionName) {
        String account = regionResolver.getAccountId();
        String name = recursionFunctionName(region, account, functionName);
        String arn = AwsArnUtils.Arn.of("lambda", region, account, LambdaResourceType.FUNCTION.prefix() + name).toString();
        synchronized (lockForConcurrencyOp(arn)) {
            return recursionFunction(account, region, name).getRecursiveLoop();
        }
    }

    public String putFunctionRecursionConfig(String region, String functionName, String recursiveLoop) {
        validateRecursiveLoop(recursiveLoop);
        String account = regionResolver.getAccountId();
        String name = recursionFunctionName(region, account, functionName);
        String arn = AwsArnUtils.Arn.of("lambda", region, account, LambdaResourceType.FUNCTION.prefix() + name).toString();
        synchronized (lockForConcurrencyOp(arn)) {
            LambdaFunction function = recursionFunction(account, region, name);
            String previous = function.getRecursiveLoop();
            function.setRecursiveLoop(recursiveLoop);
            try {
                functionStore.saveForAccount(account, region, function);
            } catch (RuntimeException e) {
                function.setRecursiveLoop(previous);
                throw e;
            }
            return recursiveLoop;
        }
    }

    public static void validateRecursiveLoop(String recursiveLoop) {
        if (recursiveLoop == null) {
            throw SmithyValidationErrors.validationException(
                    "Value null at 'recursiveLoop' failed to satisfy constraint: Member must not be null");
        }
        validateEnum(recursiveLoop, "recursiveLoop", List.of("Allow", "Terminate"));
    }

    private static void requireEnumMember(String value, String path, List<String> allowed) {
        if (value == null) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(path));
        }
        if (!allowed.contains(value)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notInEnum(value, path, allowed));
        }
    }

    private LambdaFunction recursionFunction(String account, String region, String name) {
        return functionStore.getForAccount(account, region, name)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Function not found: " + name, 404));
    }

    private String recursionFunctionName(String region, String account, String functionName) {
        LambdaArnUtils.ResolvedFunctionRef reference =
                LambdaArnUtils.resolveUnqualifiedFunctionName(functionName);
        if ((reference.region() != null && !region.equals(reference.region()))
                || (reference.account() != null && !account.equals(reference.account()))
                || (AwsArnUtils.isArn(functionName) && !regionResolver.partitionForRegion(region)
                        .equals(AwsArnUtils.parse(functionName).partition()))) {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + functionName, 404);
        }
        return reference.name();
    }

    /** Resolves the $LATEST record that owns the code-signing attachment. */
    public LambdaFunction getFunctionForCodeSigningConfig(String region, String functionName) {
        String name = codeSigningFunctionName(region, functionName);
        Optional<LambdaFunction> function = functionStore.getForAccount(
                regionResolver.getAccountId(), region, name);
        return function.orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "Function not found: " + functionName, 404));
    }

    private String codeSigningFunctionName(String region, String functionName) {
        // Code-signing attachment APIs use botocore's NamespacedFunctionName
        // (max 256, dots allowed), not the narrower shape used by other routes.
        LambdaArnUtils.ResolvedFunctionRef reference =
                LambdaArnUtils.resolveNamespacedFunctionName(functionName);
        if (AwsArnUtils.isArn(functionName)) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(functionName);
            if (!region.equals(arn.region())
                    || !regionResolver.getAccountId().equals(arn.accountId())
                    || !regionResolver.partitionForRegion(region).equals(arn.partition())) {
                throw new AwsException("ResourceNotFoundException", "Function not found: " + functionName, 404);
            }
            return reference.name();
        }
        // The shape matcher backtracks when a would-be prefix is actually a bare name or
        // a qualified name (for example, "us-east-1:$LATEST").
        if ((reference.region() != null && !region.equals(reference.region()))
                || (reference.account() != null && !regionResolver.getAccountId().equals(reference.account()))) {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + functionName, 404);
        }
        return reference.name();
    }

    /** Attaches or replaces a code-signing configuration on the function's {@code $LATEST}. */
    public LambdaFunction putFunctionCodeSigningConfig(String region, String functionName,
                                                       String codeSigningConfigArn) {
        return updateFunctionCodeSigningConfig(region, functionName, codeSigningConfigArn);
    }

    /**
     * Validates and attaches a code-signing configuration under the configuration's lock, as
     * PutFunctionCodeSigningConfig does.
     */
    public LambdaFunction attachFunctionCodeSigningConfig(String region, String functionName,
                                                          String codeSigningConfigArn) {
        if (codeSigningConfigService == null) {
            throw new IllegalStateException("Lambda code-signing configuration service is unavailable");
        }
        LambdaCodeSigningConfigService.validateArn(codeSigningConfigArn);
        return codeSigningConfigService.withConfigLock(codeSigningConfigArn, () -> {
            codeSigningConfigService.requireForAttachment(region, regionResolver.getAccountId(), codeSigningConfigArn);
            return putFunctionCodeSigningConfig(region, functionName, codeSigningConfigArn);
        });
    }

    /**
     * Deletes a code-signing configuration under the configuration's lock, refusing one a function
     * still uses, as DeleteCodeSigningConfig does.
     */
    public void deleteCodeSigningConfig(String region, String accountId, String codeSigningConfigArn) {
        if (codeSigningConfigService == null) {
            throw new IllegalStateException("Lambda code-signing configuration service is unavailable");
        }
        codeSigningConfigService.withConfigLock(codeSigningConfigArn, () -> {
            codeSigningConfigService.get(region, accountId, codeSigningConfigArn);
            if (!listFunctionsByCodeSigningConfig(region, accountId, codeSigningConfigArn, 1, null)
                    .items().isEmpty()) {
                throw new AwsException("ResourceConflictException",
                        "The code signing configuration is still attached to a function.", 409);
            }
            codeSigningConfigService.delete(region, codeSigningConfigArn);
            return null;
        });
    }

    /** Removes a code-signing configuration from the function's {@code $LATEST}. */
    public void deleteFunctionCodeSigningConfig(String region, String functionName) {
        updateFunctionCodeSigningConfig(region, functionName, null);
    }

    private LambdaFunction updateFunctionCodeSigningConfig(String region, String functionName,
                                                           String codeSigningConfigArn) {
        String name = codeSigningFunctionName(region, functionName);
        String functionArn = regionResolver.buildArn("lambda", region, LambdaResourceType.FUNCTION.prefix() + name);
        synchronized (lockForConcurrencyOp(functionArn)) {
            LambdaFunction function = getFunctionForCodeSigningConfig(region, functionName);
            function.setAccountId(regionResolver.getAccountId());
            function.setCodeSigningConfigArn(codeSigningConfigArn);
            function.setLastModified(System.currentTimeMillis());
            function.revise();
            // The account-aware lookup may have migrated a legacy record whose model predates
            // accountId. The lookup already proved ownership from the ARN, so keep the write in
            // the caller's partition instead of falling back to the default account.
            functionStore.saveForAccount(regionResolver.getAccountId(), region, function);
            return function;
        }
    }

    /** Lists the full function ARNs that use a configuration in the caller's account and region. */
    public PaginatedResult<String> listFunctionsByCodeSigningConfig(String region, String accountId,
                                                                    String codeSigningConfigArn,
                                                                    Integer maxItems, String marker) {
        if (maxItems != null && (maxItems < 1 || maxItems > 10_000)) {
            throw new AwsException("InvalidParameterValueException",
                    "Value '" + maxItems + "' at 'maxItems' failed to satisfy constraint: "
                            + "Member must be between 1 and 10000", 400);
        }
        String scope = accountId + "\n" + region + "\n" + codeSigningConfigArn + "\n";
        List<String> functionArns = functionStore.listForAccount(accountId, region).stream()
                .filter(function -> codeSigningConfigArn.equals(function.getCodeSigningConfigArn()))
                .map(LambdaFunction::getFunctionArn)
                .filter(Objects::nonNull)
                .toList();
        int limit = maxItems == null ? 50 : maxItems;
        return Pagination.paginate(functionArns, value -> value, limit, marker,
                codeSigningFunctionMarkers, scope,
                ignored -> new AwsException("InvalidParameterValueException",
                        "Invalid pagination key.", 400));
    }

    public boolean functionExists(String region, String functionName) {
        try {
            // The qualifier-aware read resolves an embedded alias/version and enforces the ARN's
            // region, so a qualified reference to a nonexistent version does not pass just
            // because the base function exists.
            getFunction(region, functionName, null);
            return true;
        } catch (AwsException e) {
            // Covers both a plain miss and a name/ARN the resolver rejects: the exception is
            // this predicate's negative answer, logged at debug so a surprising false stays
            // diagnosable without turning ordinary existence misses into log noise.
            LOG.debugv("functionExists({0}, {1}) is false: {2}", region, functionName, e.getMessage());
            return false;
        }
    }

    /**
     * Reads a function, honouring a {@code Qualifier} that selects a published version or an alias.
     *
     * <p>The read paths used to ignore the qualifier entirely and answer with {@code $LATEST} for
     * everything, including versions that were never published (issue #2821). That defeats the
     * point of publishing: a caller pinning version 1 silently got whatever {@code $LATEST} held at
     * the time of the call, and a typo or a stale alias read back as a live function instead of
     * failing. Resolution is delegated to the same target resolver the invoke path uses, so a
     * qualifier means the same thing whether you read it or run it.
     *
     * <p>A qualifier may also be carried on the name itself, as {@code fn:1} or a qualified ARN. An
     * explicit {@code Qualifier} and one embedded in the name must agree; AWS rejects the
     * combination when they do not.
     */
    public LambdaFunction getFunction(String region, String functionName, String qualifier) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionName);
        LambdaArnUtils.enforceRegion(region, ref);
        String effective = resolveQualifier(ref.qualifier(), qualifier);
        // A function an ARN names, full or partial, is read in the account it names, never as the caller's function
        // of that name: "you could grant access to lambda:GetFunction to let them download your function code".
        if (ref.account() != null) {
            return targetResolver.resolveReadTargetForAccount(ref.account(), region, ref.name(), effective);
        }
        if (effective == null) {
            return getFunction(region, functionName);
        }
        return targetResolver.resolveReadTarget(region, ref.name(), effective);
    }

    /**
     * Reconciles a qualifier carried on the function name with an explicit {@code Qualifier}
     * parameter. Either alone wins; both must agree.
     */
    private static String resolveQualifier(String onName, String explicit) {
        if (explicit == null || explicit.isBlank()) {
            return onName;
        }
        if (onName != null && !onName.equals(explicit)) {
            throw new AwsException("InvalidParameterValueException",
                    "Cannot provide both a qualified function name and a Qualifier: "
                            + onName + " and " + explicit, 400);
        }
        return explicit;
    }

    /** The version or alias a request names by its {@code FunctionName} or its {@code Qualifier}, null for neither. */
    private static String namedQualifier(String functionName, String qualifier) {
        return resolveQualifier(LambdaArnUtils.resolve(functionName).qualifier(), qualifier);
    }

    /** {@link LambdaArnUtils#resolve}, for an ARN of its Region's partition as {@link #requireOwnPartition} asks. */
    private LambdaArnUtils.ResolvedFunctionRef resolve(String reference) {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolve(reference);
        requireOwnPartition(reference);
        return ref;
    }

    /**
     * Refuses a function ARN whose partition is not its Region's, as one that names no function. {@link LambdaArnUtils}
     * does so for the Regions AWS has; any other Region is in the deployment's own partition.
     */
    private void requireOwnPartition(String reference) {
        if (AwsArnUtils.isArn(reference) && !regionResolver.inRegionPartition(AwsArnUtils.parse(reference))) {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + reference, 404);
        }
    }

    /**
     * Resolves a {@code FunctionName} path parameter (bare name, partial ARN,
     * or full ARN, with optional {@code :qualifier}) to its canonical short
     * name, enforcing a region match when the input is a full ARN.
     */
    String canonicalFunctionName(String region, String functionName) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionName);
        LambdaArnUtils.enforceRegion(region, ref);
        return ref.name();
    }

    /**
     * Resolves a {@code FunctionName} path parameter and reconciles any
     * embedded qualifier with an explicit {@code ?Qualifier=} query-string
     * value, enforcing region match when the input is a full ARN.
     */
    LambdaArnUtils.ResolvedFunctionRef resolveWithRegion(String region, String functionName, String queryQualifier) {
        requireOwnPartition(functionName);
        return LambdaArnUtils.resolveWithRegion(region, functionName, queryQualifier);
    }

    private record ResolvedFunctionTarget(String functionArn, String functionName, String role) {}

    /**
     * The function an event source mapping names as {@code reference}. One of another account is not found, never taken
     * for the caller's function of that name: neither CreateEventSourceMapping nor UpdateEventSourceMapping is among
     * the operations the developer guide says a function's policy can grant another account
     * ({@code tools/aws/sources/lambda-cross-account-actions.json}).
     */
    private ResolvedFunctionTarget resolveMappedFunction(String region, String reference,
                                                         LambdaArnUtils.ResolvedFunctionRef fnRef) {
        if (fnRef.account() != null && !fnRef.account().equals(regionResolver.getAccountId())) {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + reference, 404);
        }
        return resolveFunctionTarget(region, fnRef);
    }

    private ResolvedFunctionTarget resolveFunctionTarget(String region, LambdaArnUtils.ResolvedFunctionRef fnRef) {
        String name = fnRef.name();
        LambdaFunction fn = getFunction(region, name);
        String qualifier = fnRef.qualifier();
        if (qualifier == null) {
            return new ResolvedFunctionTarget(fn.getFunctionArn(), name, fn.getRole());
        }
        if ("$LATEST".equals(qualifier)) {
            return new ResolvedFunctionTarget(fn.getFunctionArn() + ":$LATEST", name, fn.getRole());
        }
        if (qualifier.chars().allMatch(Character::isDigit)) {
            LambdaFunction versionFn = functionStore.get(region, name, qualifier)
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "Function version not found: " + name + ":" + qualifier, 404));
            return new ResolvedFunctionTarget(versionFn.getFunctionArn(), name, versionFn.getRole());
        }
        LambdaAlias alias = getAlias(region, name, qualifier);
        String role = functionStore.get(region, name, alias.getFunctionVersion())
                .map(LambdaFunction::getRole).orElse(fn.getRole());
        return new ResolvedFunctionTarget(alias.getAliasArn(), name, role);
    }

    public List<LambdaFunction> listFunctions(String region) {
        return functionStore.list(region);
    }

    /**
     * ListFunctions: each function's {@code $LATEST}, or with {@code FunctionVersion} ALL every published version
     * beside it. The two listings page apart, so a marker from one is refused by the other.
     */
    public PaginatedResult<LambdaFunction> listFunctions(String region, String functionVersion, String maxItems,
                                                         String marker) {
        List<String> errors = new ArrayList<>();
        Integer requested = LambdaPagination.parseMaxItems(maxItems, MAX_LIST_FUNCTIONS_ITEMS, errors);
        if (functionVersion != null && !LIST_ALL_FUNCTION_VERSIONS.equals(functionVersion)) {
            errors.add(SmithyValidationErrors.notInEnum(functionVersion, "functionVersion",
                    List.of(LIST_ALL_FUNCTION_VERSIONS)));
        }
        if (!errors.isEmpty()) {
            throw SmithyValidationErrors.validationException(errors);
        }
        String scope = regionResolver.getAccountId() + "\n" + region + "\n";
        if (functionVersion == null) {
            return LambdaPagination.paginate(listFunctions(region), LambdaFunction::getFunctionName,
                    requested, LIST_FUNCTIONS_PAGE_SIZE, marker, listFunctionMarkers, scope);
        }
        List<LambdaFunction> versions = functionStore.listWithVersionsForAccount(regionResolver.getAccountId(), region);
        return LambdaPagination.paginate(versions, LambdaService::versionCursor, requested, LIST_FUNCTIONS_PAGE_SIZE,
                marker, listFunctionMarkers, LIST_ALL_FUNCTION_VERSIONS + "\n" + scope);
    }

    /** Orders a function's {@code $LATEST} ahead of its published versions, and those by number. */
    private static String versionCursor(LambdaFunction fn) {
        String version = fn.getVersion();
        return fn.getFunctionName() + "\n"
                + ("$LATEST".equals(version) ? "" : "%020d".formatted(Long.parseLong(version)));
    }

    /** As {@link #createFunction(String, Map)}, for no caller: S3 code is refused with IAM enforcement on. */
    public LambdaFunction updateFunctionCode(String region, String functionName, Map<String, Object> request) {
        return updateFunctionCode(region, functionName, request, packageReads(null), false);
    }

    /**
     * Updates the function for {@code caller}, which has to be allowed to read the S3 object the request names
     * ({@link LambdaPackageAccess}). A function an ARN names in another account is updated there
     * ({@link #inNamedAccount}), and the object read from the caller's.
     */
    public LambdaFunction updateFunctionCode(String region, String functionName, Map<String, Object> request,
                                             Caller caller) {
        LambdaPackageAccess.Reads reads = packageReads(caller);
        return inNamedAccount(region, functionName,
                () -> updateFunctionCode(region, functionName, request, reads, false));
    }

    /**
     * Puts the former image of a function back, for a stack that goes back. It may be one of another Region's
     * registry, which an earlier version took.
     */
    public LambdaFunction restoreFunctionImage(String region, String functionName, String imageUri) {
        return updateFunctionCode(region, functionName, Map.of("ImageUri", imageUri), packageReads(null), true);
    }

    private LambdaFunction updateFunctionCode(String region, String functionName, Map<String, Object> request,
                                              LambdaPackageAccess.Reads reads, boolean restores) {
        // Read before the lookup: AWS refuses a DryRun that isn't a boolean ahead of an unknown function.
        booleanMember(request, "DryRun");
        LambdaFunction fn = getFunction(region, functionName);
        requireUnpublished(functionName);
        // publishVersion copies roughly thirty fields off this same live object. Without the
        // updaters holding the lock it copies under, an update landing mid-copy yields a snapshot
        // that is part old code and part new configuration, carrying a sourceRevisionId that
        // identifies neither state (issue #3007). The monitor is reentrant and per function ARN, so
        // the nested acquisitions further down, and publishVersion's own when Publish is set, are
        // no-ops rather than a second lock.
        // The registry lookup can take seconds, so it runs before the lock rather than holding other updaters.
        // A dry run changes nothing, so it resolves no digest, but AWS still validates its image.
        String imageUri = (String) request.get("ImageUri");
        // Thrown inside the lock after the revision check, so a stale RevisionId still wins over a bad image.
        AwsException imageRefusal = imageUri != null
                ? checkSourceImage(region, imageUri, restores || imageUri.equals(fn.getImageUri())) : null;
        String resolvedImageUri = imageUri != null && imageRefusal == null && !booleanMember(request, "DryRun")
                ? resolveImageUri(imageUri) : null;
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            // Read again under the lock: a DeleteFunction during the lookup must not be undone by saving the old object.
            return updateFunctionCodeLocked(region, getFunction(region, functionName), request, resolvedImageUri,
                    reads, imageRefusal);
        }
    }

    /**
     * The image's repository pinned to the digest Floci's ECR holds for its tag, which is what AWS records as
     * Code.ResolvedImageUri when the image is deployed. Null where the image is not in Floci's ECR or its digest
     * cannot be read (no Docker, no such tag): GetFunction then reports the URI as given.
     */
    private String resolveImageUri(String imageUri) {
        Optional<EcrRegistryManager.EcrImage> image = EcrRegistryManager.ecrImage(imageUri);
        if (image.isEmpty() || ecrService == null) {
            return null;
        }
        String tag = image.get().tag();
        String digest;
        try {
            digest = ecrService.ownImageDigest(imageUri, regionResolver.getAccountId()).orElse(null);
        } catch (AwsException e) {
            throw new AwsException("ServiceException", "The image " + imageUri + " could not be resolved: "
                    + e.getMessage(), 500);
        }
        if (digest == null) {
            return null;
        }
        String uri = imageUri;
        int at = uri.indexOf('@');
        if (at >= 0) {
            uri = uri.substring(0, at);
        }
        if (tag != null && uri.endsWith(":" + tag)) {
            uri = uri.substring(0, uri.length() - tag.length() - 1);
        }
        return uri + "@" + digest;
    }

    /**
     * Judges an image function's source image the way AWS does: an image of another Region's registry is "not
     * valid", and one Floci's ECR holds nothing for (no repository, or no such tag or digest) "does not exist".
     * An image outside ECR, in another account's registry, built on the Docker daemon, or that Floci's ECR
     * cannot be asked about (disabled, or no Docker) shows nothing and is let through. A {@code former} image is one
     * the function has or a stack goes back to: its Region is not judged, as an earlier version took any. Returns the
     * refusal to throw, or null; UpdateFunctionCode asks before its lock and throws it inside.
     */
    private AwsException checkSourceImage(String region, String imageUri, boolean former) {
        Optional<EcrRegistryManager.EcrImage> image = EcrRegistryManager.ecrImage(imageUri);
        if (image.isEmpty()) {
            return null;
        }
        EcrRegistryManager.EcrImage ref = image.get();
        if (!former && !region.equals(ref.region())) {
            return new AwsException("InvalidParameterValueException",
                    "Source image " + imageUri + " is not valid. Provide a valid source image.", 400);
        }
        if (ecrService == null || ecrService.isDisabled()
                || !regionResolver.getAccountId().equals(ref.registryId())) {
            return null;
        }
        // Only a registry that answered "absent" refuses; one that cannot say (no Docker, an error) lets it through.
        // A daemon-built image is asked first: holdsImage starts the registry container, which that image never needs.
        if (ecrService.isLocallyBuilt(imageUri) || ecrService.holdsImage(ref).orElse(true)) {
            return null;
        }
        return new AwsException("InvalidParameterValueException",
                "Source image " + imageUri + " does not exist. Provide a valid source image.", 400);
    }

    private LambdaFunction updateFunctionCodeLocked(String region, LambdaFunction fn,
                                                    Map<String, Object> request, String resolvedImageUri,
                                                    LambdaPackageAccess.Reads reads,
                                                    AwsException imageRefusal) {
        String functionName = fn.getFunctionName();
        List<String> architectures = validateArchitectures(request.get("Architectures"));

        String zipFileBase64 = (String) request.get("ZipFile");
        String imageUri = (String) request.get("ImageUri");
        String s3Bucket = (String) request.get("S3Bucket");
        String s3Key = (String) request.get("S3Key");
        String s3ObjectVersion = (String) request.get("S3ObjectVersion");
        validateS3CodeLocation(s3Bucket, s3Key, s3ObjectVersion);

        requireMatchingRevisionId(fn, request);
        if (imageRefusal != null) {
            throw imageRefusal;
        }
        if (booleanMember(request, "DryRun")) {
            // A dry run changes nothing and publishes no version; AWS looks the function up first (measured in
            // us-east-1). The code it names must still be one the update could take, short of unpacking it.
            checkCodeSource(zipFileBase64, s3Bucket, s3Key, s3ObjectVersion, region, reads);
            return fn;
        }

        if (zipFileBase64 != null) {
            extractZipCode(fn, zipFileBase64, region);
            fn.setS3Bucket(null);
            fn.setS3Key(null);
            fn.setS3BucketAccountId(null);
        }
        if (imageUri != null) {
            synchronized (lockForImageUriPair(fn.getFunctionArn())) {
                fn.setImageUri(imageUri);
                fn.setResolvedImageUri(resolvedImageUri);
            }
        }
        if (s3Bucket != null && s3Key != null) {
            if ("hot-reload".equals(s3Bucket)) {
                applyHotReload(fn, s3Key);
            } else {
                extractZipCodeFromS3(fn, s3Bucket, s3Key, s3ObjectVersion, region, reads);
            }
        }

        if (architectures != null) {
            fn.setArchitectures(new ArrayList<>(architectures));
        }

        fn.setLastModified(System.currentTimeMillis());
        fn.revise();

        // Drain warm containers — they have stale code mounted
        warmPool.drainEnvironment(fn);
        failedReactiveSyncs.remove(fn.getFunctionArn());

        functionStore.save(region, fn);
        LOG.infov("Updated code for function: {0}", functionName);
        warmPool.deployed(fn, null);
        if (Boolean.TRUE.equals(request.get("Publish"))) {
            return publishVersion(region, functionName, null);
        }
        return fn;
    }

    /**
     * A JSON boolean member. AWS reads the strings {@code "true"} and {@code "false"} as booleans and refuses any
     * other value with {@code SerializationException} (measured in us-east-1 on {@code UpdateFunctionCode}).
     */
    static boolean booleanMember(Map<String, Object> request, String member) {
        Object raw = request.get(member);
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        if ("true".equals(raw) || "false".equals(raw)) {
            return Boolean.parseBoolean((String) raw);
        }
        String kind = raw instanceof String ? "STRING_VALUE can not be converted to an Boolean"
                : raw instanceof Number ? "NUMBER_VALUE can not be converted to a Boolean"
                : member + " can not be converted to a Boolean";
        throw new AwsException("SerializationException", kind, 400);
    }

    /**
     * Refuses an update that names a version or an alias. "You can't modify the code of a published version, only the
     * unpublished version", so it would have to change {@code $LATEST}, which the caller did not name.
     */
    private static void requireUnpublished(String functionName) {
        String qualifier = LambdaArnUtils.resolve(functionName).qualifier();
        if (qualifier != null && !"$LATEST".equals(qualifier)) {
            throw new AwsException("InvalidParameterValueException",
                    "This API only supports unqualified ARN or $LATEST.", 400);
        }
    }

    /**
     * RevisionId optimistic locking: rejects the request with 412 when it carries a RevisionId that
     * is not the function's current one. Callers hold the per-function lock and call this before
     * mutating {@code fn}.
     */
    private static void requireMatchingRevisionId(LambdaFunction fn, Map<String, Object> request) {
        requireRevision((String) request.get("RevisionId"), fn.getRevisionId(), "GetFunction/GetAlias");
    }

    /** Refuses a change the caller made for the revision {@code given} once another one is the {@code latest}. */
    private static void requireRevision(String given, String latest, String reader) {
        if (given != null && !given.equals(latest)) {
            throw new AwsException("PreconditionFailedException",
                    "The Revision Id provided does not match the latest Revision Id. Call the " + reader
                            + " API to retrieve the latest Revision Id", 412);
        }
    }

    public LambdaFunction updateFunctionConfiguration(String region, String functionName, Map<String, Object> request) {
        return updateFunctionConfiguration(region, functionName, request, EnvironmentKeyAccess.UNCHECKED);
    }

    /**
     * Updates the function on behalf of {@code caller}, which the customer managed key of the function, or the one
     * the request sets, has to allow what Lambda asks of KMS. For a service of Floci that configures functions as a
     * role it runs as.
     */
    public LambdaFunction updateFunctionConfiguration(String region, String functionName, Map<String, Object> request,
                                                      Caller caller) {
        return updateFunctionConfiguration(region, functionName, request, environmentKeyAccess(caller));
    }

    /**
     * Puts the former configuration of a function back on behalf of {@code caller}, for a stack whose update failed.
     * The role is not asked for the dead-letter target or the VPC again: the stack may not have put the role's policy
     * back yet.
     */
    public LambdaFunction restoreFunctionConfiguration(String region, String functionName, Map<String, Object> request,
                                                       Caller caller) {
        return updateFunctionConfiguration(region, functionName, request, environmentKeyAccess(caller), true);
    }

    private EnvironmentKeyAccess environmentKeyAccess(Caller caller) {
        return environmentKeys == null ? EnvironmentKeyAccess.UNCHECKED : environmentKeys.access(caller);
    }

    private LambdaPackageAccess.Reads packageReads(Caller caller) {
        return packageAccess == null ? null : packageAccess.as(caller);
    }

    /**
     * Updates the function for a caller that the customer managed key of the function, or the one the request sets,
     * has to allow what Lambda asks of KMS ({@code access}, from {@link LambdaEnvironmentKeyAuthorizer#access}). The
     * overload without one is for another service that has checked its own caller for the key, or has none to check.
     */
    public LambdaFunction updateFunctionConfiguration(String region, String functionName, Map<String, Object> request,
                                                      EnvironmentKeyAccess access) {
        return updateFunctionConfiguration(region, functionName, request, access, false);
    }

    private LambdaFunction updateFunctionConfiguration(String region, String functionName, Map<String, Object> request,
                                                       EnvironmentKeyAccess access, boolean restores) {
        // Shape-checked ahead of the lookup, which is where #3051 put these: a malformed member on
        // a function that does not exist reports SerializationException, not 404. Splitting the
        // mutation into a locked body below must not move them behind the lookup, so they stay
        // here and the locked body re-reads them. structureMember is pure, so the second read
        // cannot fail once these have passed.
        for (String member : CONFIG_STRUCTURE_MEMBERS) {
            structureMember(request, member);
        }

        LambdaFunction fn = getFunction(region, functionName);
        requireUnpublished(functionName);
        // Same reason as updateFunctionCode: publishVersion's snapshot copy must not observe a
        // half-applied configuration change (issue #3007).
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            return updateFunctionConfigurationLocked(region, fn, request, access, restores);
        }
    }

    private LambdaFunction updateFunctionConfigurationLocked(String region, LambdaFunction fn,
                                                             Map<String, Object> request,
                                                             EnvironmentKeyAccess access, boolean restores) {
        String functionName = fn.getFunctionName();
        List<String> architectures = validateArchitectures(request.get("Architectures"));
        Map<String, Object> environment = structureMember(request, "Environment");
        Map<String, String> environmentVariables = environmentVariables(environment);
        Map<String, Object> ephemeralStorage = structureMember(request, "EphemeralStorage");
        Map<String, Object> tracingConfig = structureMember(request, "TracingConfig");
        Map<String, Object> deadLetterConfig = structureMember(request, "DeadLetterConfig");
        Map<String, Object> requestedVpcConfigUpdate = structureMember(request, "VpcConfig");
        Map<String, Object> snapStart = structureMember(request, "SnapStart");
        Map<String, Object> loggingConfig = structureMember(request, "LoggingConfig");
        Map<String, Object> imageConfig = structureMember(request, "ImageConfig");
        Map<String, Object> durableConfig = structureMember(request, "DurableConfig");

        // Validated before any field mutation below, not inline where Layers is applied further
        // down - fn is the live object backing this store entry (InMemoryStorage#get returns the
        // same reference, not a copy), so validating this late would leave every
        // already-applied field (Description, Timeout, ...) live on a rejected update, since
        // nothing here is transactional and there's a single save() at the very end.
        if (request.containsKey("Layers")) {
            validateArnList(request.get("Layers"), "layers", LAYER_VERSION_ARN_PATTERN, 5);
        }
        @SuppressWarnings("unchecked")
        List<String> layerList = (List<String>) request.get("Layers");
        if (request.containsKey("Layers")) {
            validateLayersResolvable(layerList);
        }
        validateMaxLength(request.get("Description"), "description", 256);
        if (request.containsKey("Runtime")) {
            validateEnum(request.get("Runtime"), "runtime", RUNTIME_VALUES);
        }
        String kmsKeyArn = validatedOptionalString(request.get("KMSKeyArn"), "KMSKeyArn");
        String deadLetterTargetArn = deadLetterConfig == null ? null
                : validatedOptionalString(deadLetterConfig.get("TargetArn"), "DeadLetterConfig.TargetArn");
        validatePattern(kmsKeyArn, "kmsKeyArn", KMS_KEY_ARN_PATTERN);
        if (request.containsKey("SnapStart")) {
            validateSnapStart(snapStart);
        }
        if (request.containsKey("LoggingConfig")) {
            validateLoggingConfig(loggingConfig, fn.isDurable());
        }
        if (durableConfig != null && !fn.isDurable()) {
            throw new AwsException("InvalidParameterValueException",
                    "You cannot add a durable configuration to a function that was originally created "
                            + "with no durable configuration", 400);
        }
        DurableConfigRequest durable = durableConfigRequest(durableConfig);
        if (request.containsKey("Role")) {
            validateRoleArn((String) request.get("Role"));
            requireAssumableRole((String) request.get("Role"), fn.getFunctionArn());
        }
        String requestedRole = request.containsKey("Role") ? (String) request.get("Role") : fn.getRole();
        if (!restores) {
            requireAllowedTarget(Setting.DEAD_LETTER_CONFIG, requestedRole, deadLetterTargetArn, fn.getFunctionArn());
        }
        if (request.containsKey("Handler")) {
            validateHandler((String) request.get("Handler"));
        }
        int memorySize = request.containsKey("MemorySize")
                ? validatedConfigurationInteger(request.get("MemorySize"), "MemorySize",
                        LambdaFunction.MIN_MEMORY_MB, LambdaFunction.MAX_MEMORY_MB) : 0;
        int timeout = request.containsKey("Timeout")
                ? validatedConfigurationInteger(request.get("Timeout"), "Timeout", 1, 900) : 0;

        Map<String, Object> requestedVpcConfig = fn.getVpcConfig();
        String requestedVpcId = fn.getVpcId();
        if (requestedVpcConfigUpdate != null) {
            requestedVpcConfig = new HashMap<>(requestedVpcConfigUpdate);
            requestedVpcId = resolveVpcId(region, requestedVpcConfig);
        }
        if (!restores && !(Objects.equals(requestedRole, fn.getRole()) && (requestedVpcConfigUpdate == null
                || sameNetwork(requestedVpcConfig, fn.getVpcConfig())))) {
            requireConnectableRole(requestedRole, fn.getFunctionArn(), requestedVpcConfig);
        }
        List<LambdaFileSystemConfig> requestedFileSystemConfigs = fn.getFileSystemConfigs();
        if (request.containsKey("FileSystemConfigs")) {
            requestedFileSystemConfigs = parseFileSystemConfigs(request.get("FileSystemConfigs"));
        }
        if (request.containsKey("VpcConfig") || request.containsKey("FileSystemConfigs")) {
            validateFileSystemVpcConfig(requestedFileSystemConfigs, requestedVpcConfig);
        }
        if (request.containsKey("SnapStart") || request.containsKey("Runtime")
                || request.containsKey("EphemeralStorage") || request.containsKey("FileSystemConfigs")) {
            String requestedApplyOn = request.containsKey("SnapStart") && snapStart != null
                    ? snapStartApplyOn(snapStart) : fn.getSnapStartApplyOn();
            String requestedRuntime = request.containsKey("Runtime")
                    ? (String) request.get("Runtime") : fn.getRuntime();
            int requestedEphemeralStorage = request.containsKey("EphemeralStorage") && ephemeralStorage != null
                    ? toInt(ephemeralStorage.get("Size"), 512) : fn.getEphemeralStorageSize();
            requireSnapStartCompatible(fn, requestedApplyOn, requestedRuntime, requestedEphemeralStorage,
                    requestedFileSystemConfigs);
        }

        // Runs after request validation, like AWS, and before any field mutation
        requireMatchingRevisionId(fn, request);
        String recordedKmsKey = authorizedEnvironmentKey(access, fn, request, kmsKeyArn, environment);

        if (request.containsKey("Description")) {
            fn.setDescription((String) request.get("Description"));
        }
        if (request.containsKey("Handler")) {
            fn.setHandler((String) request.get("Handler"));
        }
        if (request.containsKey("MemorySize")) {
            fn.setMemorySize(memorySize);
        }
        if (request.containsKey("Role")) {
            fn.setRole((String) request.get("Role"));
        }
        if (request.containsKey("Runtime")) {
            fn.setRuntime((String) request.get("Runtime"));
        }
        if (request.containsKey("Timeout")) {
            fn.setTimeout(timeout);
        }
        if (request.containsKey("Environment")) {
            if (environment != null && environment.containsKey("Variables")) {
                fn.setEnvironment(environmentVariables != null ? environmentVariables : new HashMap<>());
            }
        }

        if (architectures != null) {
            fn.setArchitectures(new ArrayList<>(architectures));
        }

        if (request.containsKey("EphemeralStorage")) {
            if (ephemeralStorage != null) {
                fn.setEphemeralStorageSize(toInt(ephemeralStorage.get("Size"), 512));
            }
        }

        if (request.containsKey("TracingConfig")) {
            if (tracingConfig != null) {
                Object mode = tracingConfig.get("Mode");
                fn.setTracingMode(mode != null ? mode.toString() : "PassThrough");
            }
        }

        if (request.containsKey("DeadLetterConfig")) {
            if (deadLetterConfig != null) {
                fn.setDeadLetterTargetArn(deadLetterTargetArn);
            }
        }

        List<String> replacedLayers = List.of();
        if (request.containsKey("Layers")) {
            replacedLayers = fn.getLayers() == null ? List.of() : fn.getLayers();
            fn.setLayers(layerList != null ? new ArrayList<>(layerList) : new ArrayList<>());
        }

        if (request.containsKey("KMSKeyArn")) {
            fn.setKmsKeyArn(recordedKmsKey);
        }

        if (request.containsKey("VpcConfig")) {
            if (requestedVpcConfigUpdate != null) {
                fn.setVpcConfig(requestedVpcConfig);
                fn.setVpcId(requestedVpcId);
            }
        }

        if (request.containsKey("SnapStart")) {
            applySnapStart(fn, snapStart);
        }

        if (request.containsKey("LoggingConfig")) {
            applyLoggingConfig(fn, loggingConfig);
        }

        if (durable != null) {
            mergeDurableConfig(fn, durable);
        }

        if (request.containsKey("FileSystemConfigs")) {
            fn.setFileSystemConfigs(requestedFileSystemConfigs);
        }

        if (request.containsKey("ImageConfig")) {
            if (imageConfig != null) {
                if (imageConfig.containsKey("Command")) {
                    List<String> cmd = imageConfig.get("Command") instanceof List<?>
                            ? ((List<?>) imageConfig.get("Command")).stream().map(Object::toString).toList() : null;
                    fn.setImageConfigCommand(cmd);
                }
                if (imageConfig.containsKey("EntryPoint")) {
                    List<String> ep = imageConfig.get("EntryPoint") instanceof List<?>
                            ? ((List<?>) imageConfig.get("EntryPoint")).stream().map(Object::toString).toList() : null;
                    fn.setImageConfigEntryPoint(ep);
                }
                if (imageConfig.containsKey("WorkingDirectory")) {
                    fn.setImageConfigWorkingDirectory(
                            imageConfig.get("WorkingDirectory") instanceof String wd ? wd : null);
                }
            }
        }

        fn.setLastModified(System.currentTimeMillis());
        fn.revise();

        // Drain warm containers so the next invocation picks up the new configuration
        warmPool.drainEnvironment(fn);

        saveHoldingSubnets(region, fn, requestedVpcConfigUpdate != null);
        releaseLayers(fn, region, replacedLayers);
        // LastUpdateStatus reports the last update of either kind, so this one replaces a failed sync's.
        failedReactiveSyncs.remove(fn.getFunctionArn());
        LOG.infov("Updated configuration for function: {0}", functionName);
        warmPool.deployed(fn, null);
        return fn;
    }

    /**
     * The key to record for {@code requested} on the function {@code functionArn}: the key an alias names, once
     * {@code access} allows it to be set, as Lambda "uses your permissions to create a grant on the key". An empty key
     * is the default one, which needs no permission.
     */
    private String configurableKey(EnvironmentKeyAccess access, String requested, String functionArn) {
        if (environmentKeys == null || requested == null || requested.isBlank()) {
            return requested;
        }
        String key = environmentKeys.recordedKey(requested, functionArn);
        access.requireConfigurable("CreateFunction", key, functionArn);
        return key;
    }

    /**
     * Checks {@code access} for what an update asks of the key of {@code fn}, and gives the key it records. A key the
     * request sets is one to configure. Variables it sets under the key the function has are encrypted with it. A
     * request that takes the function off its key, or onto another, without giving variables of its own leaves the
     * ones it has to be read out of that key, as a caller allowed to decrypt them would. Nothing is asked of a function
     * with no key of its own, nor of an update that sets neither.
     */
    private String authorizedEnvironmentKey(EnvironmentKeyAccess access, LambdaFunction fn,
                                            Map<String, Object> request, String requestedKey,
                                            Map<String, Object> environment) {
        if (environmentKeys == null) {
            return requestedKey;
        }
        String operation = "UpdateFunctionConfiguration";
        String functionArn = fn.getFunctionArn();
        String storedKey = fn.getKmsKeyArn();
        boolean hasKey = storedKey != null && !storedKey.isBlank();
        boolean setsKey = request.containsKey("KMSKeyArn");
        boolean replacesVariables = environment != null && environment.containsKey("Variables");
        boolean setsVariables = environment != null && environment.get("Variables") instanceof Map<?, ?> variables
                && !variables.isEmpty();
        String recorded = requestedKey;
        if (setsKey && requestedKey != null && !requestedKey.isBlank()) {
            recorded = environmentKeys.recordedKey(requestedKey, functionArn);
            access.requireConfigurable(operation, recorded, functionArn);
        } else if (hasKey && !setsKey && setsVariables) {
            access.requireEncryptable(operation, storedKey, functionArn);
        }
        boolean changesKey = setsKey && !Objects.equals(recorded == null || recorded.isBlank() ? null : recorded,
                hasKey ? storedKey : null);
        boolean keepsVariables = fn.getEnvironment() != null && !fn.getEnvironment().isEmpty() && !replacesVariables;
        if (hasKey && changesKey && keepsVariables) {
            access.requireDecryptable(operation, storedKey, functionArn);
        }
        return recorded;
    }

    private static int validatedConfigurationInteger(Object value, String field, int minimum, int maximum) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
                || ((Number) value).longValue() < minimum || ((Number) value).longValue() > maximum) {
            throw new AwsException("InvalidParameterValueException",
                    field + " must be an integer between " + minimum + " and " + maximum, 400);
        }
        return ((Number) value).intValue();
    }

    private static String validatedOptionalString(Object value, String field) {
        if (value != null && !(value instanceof String)) {
            throw new AwsException("InvalidParameterValueException", field + " must be a string", 400);
        }
        return (String) value;
    }

    /**
     * DeleteFunction without a Qualifier: removes the function and every version of it.
     */
    public void deleteFunction(String region, String functionName) {
        deleteFunction(region, functionName, null);
    }

    /**
     * DeleteFunction. A Qualifier, or a version on the name itself ({@code fn:1}, a version's ARN), names a
     * single published version to remove, leaving the function and its other versions in place; without either the
     * whole function goes. The two must agree, as for any other operation taking both.
     * AWS answers 202 for a durable function and keeps it Deleting for about a minute.
     *
     * @return true when a durable function or an existing version of it was deleted
     */
    public boolean deleteFunction(String region, String functionName, String qualifier) {
        String onName = LambdaArnUtils.resolve(functionName).qualifier();
        String version = qualifier == null || qualifier.isEmpty() ? onName : qualifier;
        if (version == null) {
            return deleteWholeFunction(region, functionName);
        }
        resolveQualifier(onName, qualifier);
        return deleteFunctionVersion(region, functionName, version);
    }

    /**
     * Removes one published version. Error behaviour follows the live service: deleting
     * {@code $LATEST} or naming an alias is rejected, a version an alias points at is a
     * conflict, and a version that does not exist is a silent success rather than a 404.
     */
    private boolean deleteFunctionVersion(String region, String functionName, String qualifier) {
        if (!QUALIFIER.matcher(qualifier).matches()) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + qualifier + "' at 'qualifier' failed"
                            + " to satisfy constraint: Member must satisfy regular expression"
                            + " pattern: " + QUALIFIER_PATTERN);
        }
        LambdaFunction fn = getFunction(region, functionName);
        if ("$LATEST".equals(qualifier)) {
            throw new AwsException("InvalidParameterValueException",
                    "$LATEST version cannot be deleted without deleting the function.", 400);
        }
        if (!qualifier.chars().allMatch(c -> c >= '0' && c <= '9')) {
            // A non-numeric qualifier names an alias, which the live service refuses to
            // resolve here rather than deleting the version behind it.
            throw new AwsException("InvalidParameterValueException",
                    "Deletion of aliases is not currently supported.", 400);
        }
        String name = fn.getFunctionName();
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            List<String> referencing = aliasStore == null ? List.of()
                    : aliasStore.list(region, name).stream()
                            .filter(alias -> referencesVersion(alias, qualifier))
                            .map(LambdaAlias::getName)
                            .toList();
            if (!referencing.isEmpty()) {
                throw new AwsException("ResourceConflictException",
                        "Unable to delete version because the following aliases reference it: "
                                + referencing, 409);
            }
            Optional<LambdaFunction> version = functionStore.get(region, name, qualifier);
            if (version.isEmpty()) {
                return false;
            }
            warmPool.deleteQualifier(fn, qualifier);
            warmPool.drainEnvironment(version.get());
            synchronized (lockForPolicyMutation(fn.getFunctionArn())) {
                functionStore.deleteVersion(region, name, qualifier);
                dropQualifierStatements(region, name, qualifier);
            }
            warmPool.retireFunctionCode(List.of(version.get()));
            releaseLayersOf(List.of(version.get()), region);
            reclaimVersionCodeDirectory(region, fn, qualifier, version.get());
            // The snapshot may still share $LATEST's code directory, so this only reclaims once no
            // remaining version references it.
            reclaimLegacyCodeDirectoryIfUnused(name);
        }
        LOG.infov("Deleted version {0} of Lambda function: {1}", qualifier, name);
        return fn.isDurable();
    }

    private static boolean referencesVersion(LambdaAlias alias, String version) {
        if (version.equals(alias.getFunctionVersion())) {
            return true;
        }
        Map<String, Double> weights = alias.getRoutingConfig();
        return weights != null && weights.containsKey(version);
    }

    private boolean deleteWholeFunction(String region, String functionName) {
        LambdaFunction fn = getFunction(region, functionName); // throws 404 if not found
        functionName = fn.getFunctionName();
        String arn = fn.getFunctionArn();
        // Before the drain and anything is deleted, so no queued or running event starts a container for,
        // or reports on, a function being removed.
        if (executorService != null) {
            executorService.dropPending(fn);
        }
        warmPool.drainFunction(fn);
        // Take the same per-function lock used by Put/DeleteFunctionConcurrency
        // so a concurrent concurrency mutation cannot interleave with the
        // limiter reset and store delete and leave the two views out of sync.
        // The lock entry itself stays in the map after the delete: removing it
        // could race with another thread already synchronized on the same
        // object, letting a follow-up request allocate a fresh lock and run
        // in parallel — the very serialization this map exists to prevent.
        synchronized (lockForConcurrencyOp(arn)) {
            List<LambdaFunction> deletedVersions = functionStore.listVersions(region, functionName);
            warmPool.deleteFunction(fn);
            if (concurrencyLimiter != null) {
                concurrencyLimiter.reset(arn);
            }
            codeStore.delete(ownerAccount(fn), region, functionName);
            functionStore.delete(region, functionName);
            warmPool.retireFunctionCode(deletedVersions);
            releaseLayersOf(deletedVersions, region);
            // Again now the function is gone, for an Event invoke that read the count after the first call.
            if (executorService != null) {
                executorService.dropPending(fn);
            }
            reclaimLegacyCodeDirectoryIfUnused(functionName);
            // The version counter stays: "Lambda never reuses version numbers, even after you delete and recreate a
            // function" (Lambda Developer Guide, "Creating function versions").
            failedReactiveSyncs.remove(arn);
            eventInvokeEntries(region, arn).forEach(entry -> eventInvokeConfigs.remove(entry.getKey()));
            if (aliasStore != null) {
                for (LambdaAlias alias : aliasStore.list(region, functionName)) {
                    aliasStore.delete(region, functionName, alias.getName());
                }
            }
        }
        // Best-effort: drop the stored deployment package.
        if (s3Service != null) {
            try {
                s3Service.deleteObject(tasksBucketName(region), codeObjectKey(fn));
            } catch (Exception e) {
                LOG.warnv("Could not delete deployment package for {0}: {1}",
                        functionName, e.getMessage());
            }
        }
        LOG.infov("Deleted Lambda function: {0}", functionName);
        return fn.isDurable();
    }

    /** Lets go of the layers of {@code deleted}, a function's versions that are gone from the store. */
    private void releaseLayersOf(List<LambdaFunction> deleted, String region) {
        for (LambdaFunction version : deleted) {
            if (version.getLayers() != null) {
                releaseLayers(version, region, version.getLayers());
            }
        }
    }

    private void releaseLayers(LambdaFunction fn, String region, List<String> layers) {
        if (layerService != null && !layers.isEmpty()) {
            layerService.release(layers, ownerAccount(fn), region);
        }
    }

    /**
     * Whether a function that has been deleted still has network interfaces in its VPC. Its environments keep theirs
     * while they answer the calls that were running, and until they have been stopped.
     */
    public boolean holdsNetworkInterfaces(LambdaFunction deleted) {
        return warmPool.holdsNetworkInterfaces(deleted);
    }

    /**
     * The {@code $LATEST} record of the function {@code fn} belongs to, whichever version {@code fn} is.
     * Looked up in the account and region of its ARN rather than the caller's.
     */
    Optional<LambdaFunction> findLatest(LambdaFunction fn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(fn.getFunctionArn());
        return functionStore.getForAccount(arn.accountId(), arn.region(), fn.getFunctionName());
    }

    /** Whether the function {@code fn} belongs to is still in the store, whichever version {@code fn} is. */
    boolean isLive(LambdaFunction fn) {
        return findLatest(fn).isPresent();
    }

    /**
     * Drops the code directory a deleted version owned. Without this the only thing that ever
     * reclaimed version code was deleting the whole function, so a repeated publish/delete cycle
     * left one package on disk per version ever published.
     *
     * <p>Guarded on the version actually owning that directory rather than deleting it outright.
     * A version whose copy could not be made fell back to {@code $LATEST}'s path, and image-backed
     * and hot-reload versions never had a copy at all: for those the recorded path is the live
     * function's own directory, and removing it would delete the code {@code $LATEST} still runs.
     */
    private void reclaimVersionCodeDirectory(String region, LambdaFunction fn, String version, LambdaFunction snapshot) {
        String recorded = snapshot.getCodeLocalPath();
        if (recorded == null) {
            return;
        }
        String owned = codeStore.getVersionCodePath(ownerAccount(fn), region, fn.getFunctionName(), version)
                .toAbsolutePath().normalize().toString();
        if (owned.equals(Path.of(recorded).toAbsolutePath().normalize().toString())) {
            codeStore.deleteVersion(ownerAccount(fn), region, fn.getFunctionName(), version);
        }
    }

    /**
     * The pre-account-scoped code layout gave every account's same-named function the exact
     * same on-disk directory (CodeStore never scoped it by region either), so it is only safe
     * to reclaim once nothing at all still has {@code codeLocalPath} pointing at it. That
     * includes published versions, not just {@code $LATEST}: publishVersion snapshots
     * codeLocalPath verbatim, so a version published while $LATEST was still on the legacy path
     * keeps that directory alive on its own even after $LATEST itself migrates. Checking only
     * $LATEST (via listAllAccounts) missed this and let a later delete or code update reclaim
     * the directory out from under that version's own future invokes. listAll() has no region
     * or $LATEST filter, matching the fact that the legacy path itself carries neither.
     */
    private void reclaimLegacyCodeDirectoryIfUnused(String functionName) {
        String legacyPath = codeStore.getLegacyCodePath(functionName).toAbsolutePath().normalize().toString();
        boolean stillLive = functionStore.listAll().stream()
                .anyMatch(other -> functionName.equals(other.getFunctionName())
                        && legacyPath.equals(other.getCodeLocalPath()));
        if (!stillLive) {
            codeStore.deleteLegacy(functionName);
        }
    }

    public InvokeResult invoke(String region, String functionName, byte[] payload, InvocationType type) {
        return invoke(region, functionName, null, payload, type);
    }

    /**
     * Invokes a function, reconciling a qualifier carried on the name with Invoke's {@code Qualifier} query parameter.
     */
    public InvokeResult invoke(String region, String functionName, String queryQualifier, byte[] payload,
                               InvocationType type) {
        return invoke(region, functionName, queryQualifier, payload, type, null);
    }

    /**
     * Invokes a function, handing {@code clientContext} (the decoded {@code X-Amz-Client-Context} JSON) to a
     * synchronous invocation. AWS passes it to synchronous invocations only.
     */
    public InvokeResult invoke(String region, String functionName, String queryQualifier, byte[] payload,
                               InvocationType type, String clientContext) {
        return invoke(region, functionName, queryQualifier, payload, type, clientContext, null);
    }

    /**
     * Invokes a function. A durable function starts, or re-attaches to, the durable execution named
     * by the {@code X-Amz-Durable-Execution-Name} header. A plain function ignores the name, as on AWS.
     */
    public InvokeResult invoke(String region, String functionName, String queryQualifier, byte[] payload,
                               InvocationType type, String clientContext, String durableExecutionName) {
        return invoke(region, functionName, queryQualifier, payload, type, clientContext, durableExecutionName, null);
    }

    public InvokeResult invoke(String region, String functionName, String queryQualifier, byte[] payload,
                               InvocationType type, String clientContext, String durableExecutionName,
                               String traceHeader) {
        return invoke(region, functionName, queryQualifier, payload, type, clientContext, durableExecutionName,
                traceHeader, false);
    }

    public InvokeResult invoke(String region, String functionName, String queryQualifier, byte[] payload,
                               InvocationType type, String clientContext, String durableExecutionName,
                               String traceHeader, boolean logTail) {
        return invoke(region, functionName, queryQualifier, payload, type, clientContext, durableExecutionName,
                traceHeader, logTail, null);
    }

    /** As above, for the tenant {@code tenantId}: a function with tenant isolation needs one, any other refuses it. */
    public InvokeResult invoke(String region, String functionName, String queryQualifier, byte[] payload,
                               InvocationType type, String clientContext, String durableExecutionName,
                               String traceHeader, boolean logTail, String tenantId) {
        InvokeTarget target = resolveInvokeTarget(region, functionName, queryQualifier);
        LambdaFunction fn = target.function();
        String qualifier = target.qualifier();
        LambdaTenancy.requireTenant(fn, tenantId);
        requireDecryptableEnvironment(fn, type);
        reportCustomResourceLiveness(payload);
        InvokeResult durable = invokeIfDurable(fn, region, qualifier, durableExecutionName, payload, type,
                traceHeader, logTail, tenantId);
        if (durable != null) {
            return durable;
        }
        InvokeResult result = tenantId != null
                ? executorService.invoke(fn, payload, type,
                        LambdaInvocationChain.currentDepth(), qualifier, clientContext, logTail, tenantId)
                : logTail
                ? executorService.invoke(fn, payload, type,
                        LambdaInvocationChain.currentDepth(), qualifier, clientContext, true)
                : executorService.invoke(fn, payload, type,
                        LambdaInvocationChain.currentDepth(), qualifier, clientContext);
        result.setExecutedVersion(fn.getVersion());
        return result;
    }

    /**
     * Invokes a function asynchronously, with the retries such an invocation gets, for a caller that waits for how it ends:
     * the future gets the result of the last attempt. A durable function's execution has retries of its own, so it is waited
     * for here.
     */
    public CompletableFuture<InvokeResult> invokeEvent(String region, String functionName, byte[] payload) {
        InvokeTarget target = resolveInvokeTarget(region, functionName, null);
        if (target.function().isDurable()) {
            return CompletableFuture.completedFuture(
                    invoke(region, functionName, payload, InvocationType.RequestResponse));
        }
        reportCustomResourceLiveness(payload);
        return executorService.invokeEvent(target.function(), payload, target.qualifier());
    }

    /**
     * An invocation that waits for the result is refused, with the 502 error of Invoke, when Lambda cannot decrypt the
     * variables of a function that has a customer managed key. A DryRun runs nothing, and an Event is answered before
     * the function starts.
     */
    private void requireDecryptableEnvironment(LambdaFunction fn, InvocationType type) {
        if (type == InvocationType.RequestResponse) {
            environmentRefusal(fn).ifPresent(error -> {
                throw error;
            });
        }
    }

    /**
     * The 502 error of Invoke for a function whose variables Lambda cannot decrypt, empty when it can. The executor asks
     * it before every run it starts, so an Event, an event source mapping and a state machine's task are refused as
     * an Invoke is.
     */
    Optional<AwsException> environmentRefusal(LambdaFunction fn) {
        return environmentKeys == null ? Optional.empty() : environmentKeys.invocationRefusal(fn);
    }

    /** The function an Invoke runs, and the qualifier it was invoked through. */
    record InvokeTarget(LambdaFunction function, String qualifier) {
    }

    InvokeTarget resolveInvokeTarget(String region, String functionName, String queryQualifier) {
        validateInvokeQualifier(queryQualifier);
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, queryQualifier);
        String name = ref.name();
        String qualifier = ref.qualifier();
        LambdaFunction fn;
        // A full or partial ARN names its account, which is where the function runs and what IAM
        // enforcement authorized the call against.
        if (ref.account() != null) {
            fn = targetResolver.resolveInvokeTargetForAccount(ref.account(), region, name, qualifier);
        } else {
            fn = targetResolver.resolveInvokeTarget(region, name, qualifier);
        }
        return new InvokeTarget(fn, qualifier);
    }

    /**
     * Runs a resolved target synchronously, handing a response the runtime streams to {@code listener}
     * as it arrives. Every invocation type runs, as on {@code InvokeWithResponseStream}.
     */
    InvokeResult invokeStreaming(InvokeTarget target, String region, byte[] payload, String clientContext,
                                 String traceHeader, boolean logTail, ResponseStreamListener listener,
                                 String tenantId) {
        LambdaFunction fn = target.function();
        LambdaTenancy.requireTenant(fn, tenantId);
        requireDecryptableEnvironment(fn, InvocationType.RequestResponse);
        reportCustomResourceLiveness(payload);
        InvokeResult durable = invokeIfDurable(fn, region, target.qualifier(), null, payload,
                InvocationType.RequestResponse, traceHeader, logTail, tenantId);
        if (durable != null) {
            return durable;
        }
        InvokeResult result = tenantId == null
                ? executorService.invokeStreaming(fn, payload, LambdaInvocationChain.currentDepth(),
                        target.qualifier(), clientContext, logTail, listener)
                : executorService.invokeStreaming(fn, payload, LambdaInvocationChain.currentDepth(),
                        target.qualifier(), clientContext, logTail, listener, tenantId);
        result.setExecutedVersion(fn.getVersion());
        return result;
    }

    /** Null for a plain function, and for a DryRun, which only checks the qualifier. */
    private InvokeResult invokeIfDurable(LambdaFunction fn, String region, String qualifier,
                                         String durableExecutionName, byte[] payload, InvocationType type,
                                         String traceHeader, boolean logTail, String tenantId) {
        if (!fn.isDurable()) {
            return null;
        }
        if (qualifier == null) {
            throw new AwsException("InvalidParameterValueException",
                    "You cannot invoke a durable function using an unqualified ARN.", 400);
        }
        if (type == InvocationType.DryRun) {
            return null;
        }
        InvokeResult result = invokeDurable(fn, region, durableExecutionName, payload, type, traceHeader, logTail,
                tenantId);
        result.setExecutedVersion(fn.getVersion());
        return result;
    }

    /**
     * RequestResponse waits for the whole execution, waits included, up to the 15 minute invocation
     * limit. Event answers 202 as soon as the execution exists.
     */
    private InvokeResult invokeDurable(LambdaFunction fn, String region, String executionName, byte[] payload,
                                       InvocationType type, String traceHeader, boolean logTail, String tenantId) {
        boolean synchronous = type == InvocationType.RequestResponse;
        if (synchronous && fn.getDurableExecutionTimeout() > MAX_FUNCTION_TIMEOUT_SECONDS) {
            throw new AwsException("InvalidParameterValueException",
                    "You cannot synchronously invoke a durable function with an executionTimeout greater than "
                            + "15 minutes.", 400);
        }
        if (executionName != null) {
            validateNonEmpty(executionName, "durableExecutionName", false);
            validateMaxLength(executionName, "durableExecutionName", 64);
            validatePattern(executionName, "durableExecutionName", DURABLE_EXECUTION_NAME_PATTERN);
        }
        String input = payload == null || payload.length == 0 ? "{}" : new String(payload, StandardCharsets.UTF_8);
        DurableExecution execution = durableExecutionService.start(new DurableExecutionService.StartRequest(
                fn.getAccountId(), region, fn.getFunctionName(), fn.getVersion(), executionName, input, synchronous,
                traceHeader, logTail, tenantId));
        String requestId = UUID.randomUUID().toString();
        InvokeResult result;
        if (!synchronous) {
            result = new InvokeResult(202, null, new byte[0], null, requestId);
        } else {
            try {
                result = awaitDurableResult(execution.getExecutionArn(), requestId, logTail);
            } finally {
                if (logTail) {
                    durableExecutionService.releaseInvocationLogs(execution.getExecutionArn());
                }
            }
        }
        result.setDurableExecutionArn(execution.getExecutionArn());
        return result;
    }

    private InvokeResult awaitDurableResult(String executionArn, String requestId, boolean logTail) {
        try {
            // A little past the limit, so an execution that times out at 900 s reports its own error.
            return durableExecutionService.awaitCompletion(executionArn)
                    .thenCompose(finished -> {
                        InvokeResult result = durableResult(finished, requestId);
                        return logTail ? durableExecutionService.invocationLogs(executionArn).thenApply(logs -> {
                            result.setLogResult(logs);
                            return result;
                        }) : CompletableFuture.completedFuture(result);
                    })
                    .get(MAX_FUNCTION_TIMEOUT_SECONDS + SYNC_DURABLE_GRACE_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return unhandledDurableResult(DurableErrorObject.of(
                    "Durable execution " + executionArn + " did not finish within 15 minutes",
                    "DurableExecution.InvocationTimedOut"), requestId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unhandledDurableResult(DurableErrorObject.of("Invocation interrupted", "Interrupted"), requestId);
        } catch (ExecutionException e) {
            return unhandledDurableResult(DurableErrorObject.of(
                    e.getCause() != null ? e.getCause().getMessage() : e.getMessage(), "InvocationError"), requestId);
        }
    }

    private InvokeResult durableResult(DurableExecution finished, String requestId) {
        if (finished.getStatus() == DurableExecutionStatus.SUCCEEDED) {
            byte[] body = finished.getResult() == null ? new byte[0]
                    : finished.getResult().getBytes(StandardCharsets.UTF_8);
            return new InvokeResult(200, null, body, null, requestId);
        }
        return unhandledDurableResult(finished.getError(), requestId);
    }

    private static InvokeResult unhandledDurableResult(DurableErrorObject error, String requestId) {
        return new InvokeResult(200, "Unhandled", DurableWire.functionErrorPayload(error), null, requestId);
    }

    /** Service integrations use the target's region; direct Invoke requests must match their endpoint region. */
    public InvokeResult invokeTarget(String defaultRegion, String functionReference, byte[] payload, InvocationType type) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionReference);
        return invoke(ref.region() == null ? defaultRegion : ref.region(), functionReference, payload, type);
    }

    /** As above, for the tenant {@code tenantId} that the integration names. */
    public InvokeResult invokeTarget(String defaultRegion, String functionReference, byte[] payload,
                                     InvocationType type, String tenantId) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionReference);
        return invoke(ref.region() == null ? defaultRegion : ref.region(), functionReference, null, payload, type, null,
                null, null, false, tenantId);
    }

    /**
     * Invokes a Lambda target ARN using the account encoded in that ARN.
     *
     * <p>The chain position comes from the calling thread, so a delivery that arrives here through
     * an EventBridge target or an SNS subscription keeps counting from where it was rather than
     * starting a fresh chain.
     */
    public InvokeResult invokeArn(String functionArn, byte[] payload, InvocationType type) {
        return invokeArn(functionArn, payload, type, LambdaInvocationChain.currentDepth());
    }

    /**
     * Invokes a Lambda destination at the position in the chain the delivery reached, so that a
     * chain leading back into a function already in it is stopped at the bound.
     */
    InvokeResult invokeArnFromDestination(String functionArn, byte[] payload, int chainDepth) {
        return invokeArn(functionArn, payload, InvocationType.Event, chainDepth);
    }

    /**
     * Invokes a Lambda target ARN synchronously, handing a response the runtime streams to
     * {@code listener} as it arrives.
     */
    public InvokeResult invokeArnStreaming(String functionArn, byte[] payload, ResponseStreamListener listener) {
        return invokeArn(functionArn, payload, InvocationType.RequestResponse,
                LambdaInvocationChain.currentDepth(), listener);
    }

    private InvokeResult invokeArn(String functionArn, byte[] payload, InvocationType type, int chainDepth) {
        return invokeArn(functionArn, payload, type, chainDepth, null);
    }

    private InvokeResult invokeArn(String functionArn, byte[] payload, InvocationType type, int chainDepth,
                                   ResponseStreamListener listener) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionArn);
        LambdaFunction fn = targetResolver.resolveInvokeTargetForAccount(
                arn.accountId(), arn.region(), ref.name(), ref.qualifier());
        requireDecryptableEnvironment(fn, type);
        LambdaTenancy.requireTenant(fn, null);
        InvokeResult durable = invokeIfDurable(fn, arn.region(), ref.qualifier(), null, payload, type, null, false,
                null);
        if (durable != null) {
            return durable;
        }
        InvokeResult result = listener == null
                ? executorService.invoke(fn, payload, type, chainDepth, ref.qualifier())
                : executorService.invokeStreaming(fn, payload, chainDepth, ref.qualifier(), listener);
        result.setExecutedVersion(fn.getVersion());
        return result;
    }

    /**
     * Reports that a pending custom resource is still making progress, if this payload belongs to
     * one. A CDK provider-framework waiter re-invokes {@code framework.isComplete} on a cadence and
     * echoes the original event -- including its ResponseURL -- into every poll, so a poll landing
     * here is proof of liveness for that resource's callback token. Resetting the idle budget on it
     * keeps a long-but-progressing resource (12 org accounts at one per poll) from being cut off
     * mid-success, without CloudFormation needing to know how much work is left.
     */
    private void reportCustomResourceLiveness(byte[] payload) {
        if (customResourceLiveness == null) {
            return;
        }
        CustomResourceLiveness.tokenIn(payload).ifPresent(customResourceLiveness::touch);
    }

    // ──────────────────────────── Event Source Mapping (SQS) ────────────────────────────

    /** The batch size a mapping gets when none is given: 10 for an SQS queue, 100 for every other source. */
    public static int defaultEventSourceBatchSize(String eventSourceArn) {
        return AwsArnUtils.isArnFor(eventSourceArn, "sqs") ? DEFAULT_SQS_BATCH_SIZE : DEFAULT_STREAM_BATCH_SIZE;
    }

    /** Creates the mapping for nobody known, whom a key of its filter criteria refuses with IAM enforcement on. */
    public EventSourceMapping createEventSourceMapping(String region, Map<String, Object> request) {
        return createEventSourceMapping(region, request, null);
    }

    /**
     * Creates the mapping for {@code caller}, whom the customer managed key it names for its filter criteria has to
     * allow what Lambda asks of KMS ({@link EventSourceMappingKeyAuthorizer}).
     */
    public EventSourceMapping createEventSourceMapping(String region, Map<String, Object> request, Caller caller) {
        validateEventSourceMappingStructures(request);

        String functionName = (String) request.get("FunctionName");
        if (functionName == null || functionName.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "FunctionName is required", 400);
        }

        // Resolve function — supports bare name, partial ARN, or full ARN
        LambdaArnUtils.ResolvedFunctionRef fnRef = resolve(functionName);
        String resolvedName = fnRef.name();

        boolean hasKafkaSource = request.containsKey("SelfManagedEventSource") && request.get("SelfManagedEventSource") != null;
        boolean hasTopics = request.containsKey("Topics") && request.get("Topics") != null;
        boolean hasEventSourceArn = request.containsKey("EventSourceArn") && request.get("EventSourceArn") != null;
        boolean isManagedKafka = !hasKafkaSource && request.get("EventSourceArn") instanceof String arn
                && AwsArnUtils.isArnFor(arn, "kafka");
        boolean isSelfManagedKafka = hasKafkaSource || hasTopics && !isManagedKafka;

        // The limits on SourceAccessConfigurations apply to every source type, not only self-managed Kafka
        if (request.get("SourceAccessConfigurations") instanceof List<?> sourceAccess) {
            validateSourceAccess(sourceAccess);
        }
        List<String> requestedQueues = EventSourceMappingSettings.requestedQueues(request);
        validateBatchSize(request);

        String eventSourceArn;
        String resolvedRegion;
        Map<String, Object> selfManagedEventSource = null;
        List<String> topics = null;
        List<Map<String, Object>> sourceAccessConfigurations = null;

        if (isSelfManagedKafka) {
            if (hasEventSourceArn) {
                throw new AwsException("InvalidParameterValueException",
                        "Cannot specify both EventSourceArn and SelfManagedEventSource/Topics", 400);
            }
            if (!hasKafkaSource) {
                throw new AwsException("InvalidParameterValueException",
                        "SelfManagedEventSource is required for self-managed Apache Kafka event sources", 400);
            }
            if (!hasTopics) {
                throw new AwsException("InvalidParameterValueException",
                        "Topics is required for self-managed Apache Kafka event sources", 400);
            }
            eventSourceArn = null;

            LambdaArnUtils.enforceRegion(region, fnRef);
            resolvedRegion = region;

            Object rawSource = request.get("SelfManagedEventSource");
            if (!(rawSource instanceof Map<?, ?> sourceMap)) {
                throw new AwsException("InvalidParameterValueException",
                        "SelfManagedEventSource must be a JSON object", 400);
            }
            Object rawEndpoints = sourceMap.get("Endpoints");
            if (!(rawEndpoints instanceof Map<?, ?> endpointsMap)) {
                throw new AwsException("InvalidParameterValueException",
                        "SelfManagedEventSource must contain Endpoints", 400);
            }
            Object rawServers = endpointsMap.get("KAFKA_BOOTSTRAP_SERVERS");
            if (!(rawServers instanceof List<?> serverList) || serverList.isEmpty()) {
                throw new AwsException("InvalidParameterValueException",
                        "SelfManagedEventSource must contain KAFKA_BOOTSTRAP_SERVERS", 400);
            }
            for (Object server : serverList) {
                if (!(server instanceof String s) || s.isBlank()) {
                    throw new AwsException("InvalidParameterValueException",
                            "KAFKA_BOOTSTRAP_SERVERS elements must be non-blank strings", 400);
                }
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> typedSource = (Map<String, Object>) rawSource;
            selfManagedEventSource = typedSource;

            topics = requestedTopics(request);
            sourceAccessConfigurations = requestedSourceAccess(request);
        } else {
            eventSourceArn = (String) request.get("EventSourceArn");
            if (eventSourceArn == null || eventSourceArn.isBlank()) {
                throw new AwsException("InvalidParameterValueException", "Unrecognized event source.", 400);
            }
            validatePattern(eventSourceArn, "eventSourceArn", EVENT_SOURCE_ARN_PATTERN);
            EventSourceMappingSettings.requireKnownSource(eventSourceArn);
            if (isManagedKafka) {
                if (!hasTopics) {
                    throw new AwsException("InvalidParameterValueException",
                            "Topics is required for Amazon MSK event sources", 400);
                }
                topics = requestedTopics(request);
            }
            if (EventSourceMappingSettings.takesSourceAccess(eventSourceArn)) {
                sourceAccessConfigurations = requestedSourceAccess(request);
            }

            // Extract region from the event source ARN (parts[3] for all supported ARN formats)
            if (AwsArnUtils.isArnFor(eventSourceArn, "sqs")) {
                resolvedRegion = AwsArnUtils.parse(eventSourceArn).region();
            } else {
                // arn:aws:kinesis:region:... or arn:aws:dynamodb:region:...
                resolvedRegion = AwsArnUtils.regionOrDefault(eventSourceArn, region);
            }

            // The function is the one the request names, in the request's region, and never one of the same name in
            // the event source's region: a mapping is of the region it is made in, where the request was checked.
            LambdaArnUtils.enforceRegion(region, fnRef);
            if (!region.equals(resolvedRegion)) {
                throw new AwsException("InvalidParameterValueException",
                        "Function ARN region '" + region + "' does not match event source region '" + resolvedRegion + "'", 400);
            }
        }

        ResolvedFunctionTarget target = resolveMappedFunction(resolvedRegion, functionName, fnRef);

        Integer requestedBatchSize = parseBatchSize("CreateEventSourceMapping", request);
        int batchSize = requestedBatchSize != null
                ? requestedBatchSize : defaultEventSourceBatchSize(eventSourceArn);
        Integer maximumBatchingWindowInSeconds = parseMaximumBatchingWindow(request);
        boolean enabled = !Boolean.FALSE.equals(request.get("Enabled"));

        List<String> functionResponseTypes = parseFunctionResponseTypes(request);

        ScalingConfig scalingConfig = parseScalingConfig(request, eventSourceArn);
        MetricsConfig metricsConfig = parseMetricsConfig(request);
        ProvisionedPollerConfig provisionedPollers =
                EventSourceMappingSettings.provisionedPollers(request, eventSourceArn);
        EventSourceMappingSettings.requireOneWayToScale(scalingConfig, provisionedPollers);
        String systemLogLevel = EventSourceMappingSettings.systemLogLevel(request, eventSourceArn);
        KafkaEventSourceConfig kafkaConfig = KafkaEventSourceSettings.created(request, eventSourceArn);
        KafkaEventSourceSettings.requireProvisionedForSchemas(kafkaConfig, provisionedPollers);
        KafkaEventSourceSettings.requireSupportedInMode(request, kafkaConfig);
        Map<String, String> documentDb = EventSourceMappingSettings.createdDocumentDb(request, eventSourceArn);
        List<String> queues = EventSourceMappingSettings.queues(requestedQueues, eventSourceArn);

        Boolean bisectBatchOnFunctionError = request.get("BisectBatchOnFunctionError") instanceof Boolean b
                ? b
                : null;

        Integer maximumRetryAttempts =
                KafkaEventSourceSettings.retryAttempts(parseMaximumRetryAttempts(request), kafkaConfig);
        Integer maximumRecordAgeInSeconds = parseMaximumRecordAgeInSeconds(request);
        Integer parallelizationFactor = parseParallelizationFactor(request, eventSourceArn);
        Integer tumblingWindowInSeconds = parseTumblingWindow(request, eventSourceArn);

        EventSourceMapping.DestinationConfig destinationConfig = parseDestinationConfig(request);

        EventSourceMapping.FilterCriteria filterCriteria = parseFilterCriteria(request, objectMapper);

        StartingPositionSpec startingPosition = parseStartingPosition(request, eventSourceArn);

        String queueUrl = AwsArnUtils.isArnFor(eventSourceArn, "sqs")
                ? AwsArnUtils.arnToQueueUrl(eventSourceArn, config != null ? config.effectiveBaseUrl() : null)
                : null;
        if (queueUrl != null && sourceLookup != null) {
            sourceLookup.requireQueue(target.functionArn(), eventSourceArn, queueUrl);
        }
        if (eventSourceArn != null) {
            List<String> secrets = secretsOf(sourceAccessConfigurations);
            requireReadableSource(target, eventSourceArn, secrets);
            if (sourceLookup != null) {
                sourceLookup.requireSource(target.functionArn(), eventSourceArn, secrets);
            }
        }
        if (destinationConfig != null) {
            requireAllowedTarget(Setting.EVENT_SOURCE_MAPPING, target.role(),
                    destinationConfig.getOnFailure().getDestination(), target.functionArn());
        }
        String filterKey = requestedFilterKey(request, target.functionArn());
        if (filterKey != null) {
            filterKeys.requireEncryptable(caller, "CreateEventSourceMapping",
                    new Encryption(filterKey, target.functionArn(), eventSourceArn));
        }

        EventSourceMapping esm = new EventSourceMapping();
        esm.setUuid(UUID.randomUUID().toString());
        esm.setAccountId(regionResolver.getAccountId());
        esm.setFunctionArn(target.functionArn());
        esm.setFunctionName(target.functionName());
        esm.setEventSourceArn(eventSourceArn);
        esm.setQueueUrl(queueUrl);
        esm.setRegion(resolvedRegion);
        esm.setBatchSize(batchSize);
        esm.setMaximumBatchingWindowInSeconds(maximumBatchingWindowInSeconds);
        esm.setEnabled(enabled);
        esm.setState(enabled ? "Enabled" : "Disabled");
        esm.setScalingConfig(scalingConfig);
        esm.setMetricsConfig(metricsConfig);
        esm.setProvisionedPollerConfig(provisionedPollers);
        esm.setSystemLogLevel(systemLogLevel);
        esm.setKafkaConfig(kafkaConfig);
        esm.setDocumentDbConfig(documentDb);
        esm.setQueues(queues);
        esm.setFunctionResponseTypes(functionResponseTypes);
        esm.setBisectBatchOnFunctionError(bisectBatchOnFunctionError);
        esm.setMaximumRetryAttempts(maximumRetryAttempts);
        esm.setMaximumRecordAgeInSeconds(maximumRecordAgeInSeconds);
        esm.setParallelizationFactor(parallelizationFactor);
        esm.setTumblingWindowInSeconds(tumblingWindowInSeconds);
        esm.setDestinationConfig(destinationConfig);
        esm.setFilterCriteria(filterCriteria);
        esm.setKmsKeyArn(filterKey);
        esm.setStartingPosition(startingPosition.position());
        esm.setStartingPositionTimestamp(startingPosition.timestampMillis());
        esm.setSelfManagedEventSource(selfManagedEventSource);
        esm.setTopics(topics);
        esm.setSourceAccessConfigurations(sourceAccessConfigurations);
        esm.setTags(requestTags(request));
        esm.setLastModified(System.currentTimeMillis());

        if (AwsArnUtils.isArnFor(eventSourceArn, "dynamodb")) {
            dynamodbStreamsPoller.initializeStartingPosition(esm);
        }
        if (queueUrl != null || isSelfManagedKafka) {
            saveUnlessMapped(esm);
        } else {
            esmStore.save(esm);
        }
        if (enabled) {
            startPollingHelper(esm);
        }
        LOG.infov("Created ESM {0}: {1} → {2}", esm.getUuid(), eventSourceArn, resolvedName);
        return esm;
    }

    /**
     * Stores the new mapping of a queue or of a self-managed Kafka topic unless the function has another of it, which
     * AWS's evaluation suite records as refused (https://github.com/aws/aws-emulator-evaluation-suite). Two that are
     * stored already stay.
     */
    private void saveUnlessMapped(EventSourceMapping esm) {
        boolean ofQueue = esm.getEventSourceArn() != null;
        synchronized (mappingCreation) {
            for (EventSourceMapping existing : esmStore.list()) {
                if (esm.getFunctionArn().equals(existing.getFunctionArn())
                        && (ofQueue ? esm.getEventSourceArn().equals(existing.getEventSourceArn())
                                : KafkaEventSourceSettings.readTheSameTopics(esm, existing))) {
                    String mapped = ofQueue
                            ? "SQS arn (\" " + esm.getEventSourceArn() + " \") and function (\" "
                                    + esm.getFunctionName() + " \")"
                            : KafkaEventSourceSettings.describe(esm);
                    throw new AwsException("ResourceConflictException", "An event source mapping with " + mapped
                            + " already exists. Please update or delete the existing mapping with UUID "
                            + existing.getUuid(), 409);
                }
            }
            esmStore.save(esm);
        }
    }

    private EventSourceMapping.DestinationConfig parseDestinationConfig(Map<String, Object> request) {
        Map<String, Object> destinationConfigMember = structureMember(request, "DestinationConfig");
        if (destinationConfigMember == null) {
            return null;
        }

        Map<String, Object> onFailureMap = structureValue(
                destinationConfigMember.get("OnFailure"), "DestinationConfig.OnFailure");
        if (onFailureMap == null) {
            return null;
        }

        Object destination = onFailureMap.get("Destination");
        if (destination == null) {
            return null;
        }

        EventSourceMapping.OnFailure onFailure = new EventSourceMapping.OnFailure();
        onFailure.setDestination(String.valueOf(destination));

        EventSourceMapping.DestinationConfig destinationConfig = new EventSourceMapping.DestinationConfig();
        destinationConfig.setOnFailure(onFailure);
        return destinationConfig;
    }

    static List<String> parseFunctionResponseTypes(Map<String, Object> request) {
        Object raw = request.get("FunctionResponseTypes");
        if (raw == null) {
            return new ArrayList<>();
        }
        if (!(raw instanceof List<?> types)) {
            throw new AwsException("SerializationException",
                    "FunctionResponseTypes must be a JSON array or null", 400);
        }
        if (types.size() > 1) {
            throw SmithyValidationErrors.exception("InvalidParameterValueException",
                    "Value '" + types + "' at 'functionResponseTypes' "
                            + "failed to satisfy constraint: Member must have length less than or equal to 1");
        }
        List<String> validated = new ArrayList<>();
        for (Object type : types) {
            if (!FUNCTION_RESPONSE_TYPES.contains(type)) {
                throw SmithyValidationErrors.exception("InvalidParameterValueException",
                        "Value '" + types + "' at 'functionResponseTypes' "
                                + "failed to satisfy constraint: Member must satisfy constraint: "
                                + "[Member must satisfy enum value set: " + FUNCTION_RESPONSE_TYPES + "]");
            }
            validated.add((String) type);
        }
        return validated;
    }

    /**
     * Parses and validates {@code FilterCriteria} from a create/update request. Mirrors
     * {@link #parseDestinationConfig} in shape and error behavior; static (with the mapper passed in) so the
     * validation can be unit-tested without constructing the service.
     *
     * <p>AWS rejects invalid filter patterns at create/update time. Because the pollers silently drop, and
     * checkpoint past (Kinesis/DynamoDB) or delete (SQS), any record a pattern fails to match, an unvalidated
     * malformed pattern would become silent data loss. Patterns are therefore validated to be well-formed JSON
     * objects here, before persistence. Returns {@code null} (filtering off) when {@code FilterCriteria} is
     * absent, an empty object, or has an empty {@code Filters} array: AWS treats an empty object as the
     * removal operation.
     */
    static EventSourceMapping.FilterCriteria parseFilterCriteria(Map<String, Object> request, ObjectMapper objectMapper) {
        Object raw = request.get("FilterCriteria");
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> criteriaMap)) {
            throw new AwsException("InvalidParameterValueException",
                    "FilterCriteria must be a JSON object", 400);
        }
        Object rawFilters = criteriaMap.get("Filters");
        if (rawFilters == null) {
            return null;
        }
        if (!(rawFilters instanceof List<?> filterList)) {
            throw new AwsException("InvalidParameterValueException",
                    "FilterCriteria.Filters must be a JSON array", 400);
        }
        if (filterList.isEmpty()) {
            return null;
        }
        if (filterList.size() > 5) {
            throw new AwsException("InvalidParameterValueException",
                    "FilterCriteria.Filters may contain a maximum of 5 filters", 400);
        }
        List<EventSourceMapping.Filter> filters = new ArrayList<>();
        for (Object rawFilter : filterList) {
            if (!(rawFilter instanceof Map<?, ?> filterMap)) {
                throw new AwsException("InvalidParameterValueException",
                        "Each FilterCriteria.Filters entry must be a JSON object", 400);
            }
            Object rawPattern = filterMap.get("Pattern");
            if (!(rawPattern instanceof String pattern) || pattern.isBlank()) {
                throw new AwsException("InvalidParameterValueException",
                        "Each filter must have a non-empty Pattern string", 400);
            }
            if (pattern.length() > 4096) {
                throw new AwsException("InvalidParameterValueException",
                        "Filter Pattern must not exceed 4096 characters", 400);
            }
            JsonNode patternNode;
            try {
                patternNode = objectMapper.readTree(pattern);
            } catch (JacksonException e) {
                // Only a JSON parse failure is client error (400). An unexpected runtime failure
                // (e.g. a misconfigured mapper) must surface as a server error, not a misleading 400.
                throw new AwsException("InvalidParameterValueException",
                        "Filter Pattern is not valid JSON", 400);
            }
            if (!patternNode.isObject()) {
                throw new AwsException("InvalidParameterValueException",
                        "Filter Pattern must be a JSON object", 400);
            }
            validatePatternStructure(patternNode);
            EventSourceMapping.Filter filter = new EventSourceMapping.Filter();
            filter.setPattern(pattern);
            filters.add(filter);
        }
        EventSourceMapping.FilterCriteria criteria = new EventSourceMapping.FilterCriteria();
        criteria.setFilters(filters);
        return criteria;
    }

    /** Match-array operators {@code PipesFilterMatcher} implements, with the operand shape each accepts. */
    private static final Set<String> SUPPORTED_FILTER_OPERATORS =
            Set.of("prefix", "suffix", "equals-ignore-case", "anything-but", "exists", "numeric");

    /** Operators AWS documents that the matcher does not implement, rejected with a clearer message. */
    private static final Set<String> UNIMPLEMENTED_FILTER_OPERATORS = Set.of("cidr", "wildcard");

    /** Comparisons {@code PipesFilterMatcher} understands. It treats a pattern with any other as matching nothing. */
    private static final Set<String> NUMERIC_COMPARISONS = Set.of("=", ">", ">=", "<", "<=");

    /**
     * Validates the recursive shape of an EventBridge filter pattern: every field value must be either a
     * non-empty match array (a leaf) or a nested object (recursed into), and {@code $or} a non-empty list of
     * patterns, each validated the same way. A scalar or empty-array value is a
     * pattern the matcher can never satisfy, so, with enforcement active, it would silently drop every
     * record; reject it at create/update instead.
     *
     * <p>Match-array elements are validated against the operator set the matcher implements. This does couple
     * the validator to {@code PipesFilterMatcher}, which is deliberate: now that the pollers enforce filters,
     * a pattern the matcher cannot evaluate is destructive rather than inert. The matcher refuses an unknown
     * operator or a bad operand such as {@code {"numeric":[">","abc"]}}, and the pollers treat a refused pattern
     * as matching nothing, so every record is checkpointed past or deleted. Failing at create/update is the only
     * point where the caller can still act on it.
     */
    private static void validatePatternStructure(JsonNode node) {
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            JsonNode value = entry.getValue();
            if ("$or".equals(entry.getKey())) {
                if (!value.isArray() || value.isEmpty()) {
                    throw new AwsException("InvalidParameterValueException",
                            "Filter Pattern field '$or' must be a non-empty list of patterns", 400);
                }
                for (JsonNode branch : value) {
                    if (!branch.isObject()) {
                        throw new AwsException("InvalidParameterValueException",
                                "Filter Pattern field '$or' must be a non-empty list of patterns", 400);
                    }
                    validatePatternStructure(branch);
                }
            } else if (value.isArray()) {
                if (value.isEmpty()) {
                    throw new AwsException("InvalidParameterValueException",
                            "Filter Pattern field '" + entry.getKey() + "' must have a non-empty match array", 400);
                }
                for (JsonNode element : value) {
                    validateMatchElement(entry.getKey(), element);
                }
            } else if (value.isObject()) {
                validatePatternStructure(value);
            } else {
                throw new AwsException("InvalidParameterValueException",
                        "Filter Pattern field '" + entry.getKey() + "' must be an array or object", 400);
            }
        }
    }

    /**
     * A match-array element is either a literal the matcher compares directly (string, number, boolean, or
     * null) or a single-operator object. Two operators in one object is rejected because the matcher
     * tests them in a fixed order and silently honours only the first.
     */
    private static void validateMatchElement(String field, JsonNode element) {
        if (element.isString() || element.isNumber() || element.isBoolean() || element.isNull()) {
            return;
        }
        if (!element.isObject()) {
            throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                    + "' has an invalid match value: expected a string, number, boolean, null, or an operator object", 400);
        }
        List<String> operators = new ArrayList<>();
        element.propertyNames().iterator().forEachRemaining(operators::add);
        if (operators.size() != 1) {
            throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                    + "' must carry exactly one operator per match element, found " + operators.size(), 400);
        }
        String op = operators.get(0);
        JsonNode operand = element.get(op);
        if (UNIMPLEMENTED_FILTER_OPERATORS.contains(op)) {
            throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                    + "' uses operator '" + op + "', which Floci does not implement", 400);
        }
        if (!SUPPORTED_FILTER_OPERATORS.contains(op)) {
            throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                    + "' uses unknown operator '" + op + "'", 400);
        }
        switch (op) {
            case "prefix", "suffix", "equals-ignore-case" -> requireTextual(field, op, operand);
            case "exists" -> {
                if (!operand.isBoolean()) {
                    throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                            + "' operator 'exists' requires true or false", 400);
                }
            }
            case "anything-but" -> validateAnythingBut(field, operand);
            case "numeric" -> validateNumeric(field, operand);
            default -> throw new IllegalStateException("unreachable operator " + op);
        }
    }

    private static void requireTextual(String field, String op, JsonNode operand) {
        if (!operand.isString()) {
            throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                    + "' operator '" + op + "' requires a string operand", 400);
        }
    }

    /** {@code anything-but} accepts a string, a non-empty array of strings/numbers, or a nested prefix. */
    private static void validateAnythingBut(String field, JsonNode operand) {
        if (operand.isString()) {
            return;
        }
        if (operand.isArray()) {
            if (operand.isEmpty()) {
                throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                        + "' operator 'anything-but' requires a non-empty array", 400);
            }
            for (JsonNode v : operand) {
                if (!v.isString() && !v.isNumber()) {
                    throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                            + "' operator 'anything-but' accepts only strings and numbers", 400);
                }
            }
            return;
        }
        if (operand.isObject()) {
            List<String> inner = new ArrayList<>();
            operand.propertyNames().iterator().forEachRemaining(inner::add);
            if (inner.size() == 1 && "prefix".equals(inner.get(0))) {
                requireTextual(field, "anything-but prefix", operand.get("prefix"));
                return;
            }
        }
        throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                + "' operator 'anything-but' requires a string, a non-empty array, or {\"prefix\": \"...\"}", 400);
    }

    /**
     * {@code numeric} is a flat sequence of comparison/operand pairs. An odd length leaves a trailing
     * comparison the matcher never evaluates, which makes the whole element match every record.
     */
    private static void validateNumeric(String field, JsonNode operand) {
        if (!operand.isArray() || operand.isEmpty() || operand.size() % 2 != 0) {
            throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                    + "' operator 'numeric' requires comparison/value pairs, for example [\">\", 5]", 400);
        }
        for (int i = 0; i < operand.size(); i += 2) {
            JsonNode comparison = operand.get(i);
            if (!comparison.isString() || !NUMERIC_COMPARISONS.contains(JsonNodes.asText(comparison))) {
                throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                        + "' operator 'numeric' has an invalid comparison at index " + i
                        + ": expected one of =, >, >=, <, <=", 400);
            }
            if (!operand.get(i + 1).isNumber()) {
                throw new AwsException("InvalidParameterValueException", "Filter Pattern field '" + field
                        + "' operator 'numeric' requires a numeric value at index " + (i + 1), 400);
            }
        }
    }

    /** A validated {@code StartingPosition} plus, for {@code AT_TIMESTAMP}, its epoch-millis instant. */
    private record StartingPositionSpec(String position, Long timestampMillis) {}

    /**
     * Parses {@code StartingPosition}/{@code StartingPositionTimestamp} out of a create request.
     *
     * <p>Absent means absent: AWS requires a starting position for stream event sources, but Floci
     * has always accepted mappings without one (its pollers default to reading from the trim
     * horizon), so this validates only what a caller actually sent rather than newly rejecting
     * requests that used to succeed. There is no update counterpart because AWS's
     * UpdateEventSourceMapping does not accept the field at all - it is replace-only.
     */
    private StartingPositionSpec parseStartingPosition(Map<String, Object> request, String eventSourceArn) {
        Object raw = request.get("StartingPosition");
        if (raw == null) {
            return new StartingPositionSpec(null, null);
        }
        if (!(raw instanceof String position) || position.isBlank()) {
            throw new AwsException("InvalidParameterValueException",
                    "StartingPosition must be one of TRIM_HORIZON, LATEST, AT_TIMESTAMP", 400);
        }
        if (!"TRIM_HORIZON".equals(position) && !"LATEST".equals(position) && !"AT_TIMESTAMP".equals(position)) {
            throw new AwsException("InvalidParameterValueException",
                    "StartingPosition must be one of TRIM_HORIZON, LATEST, AT_TIMESTAMP (got " + position + ")", 400);
        }
        if (!"AT_TIMESTAMP".equals(position)) {
            return new StartingPositionSpec(position, null);
        }
        // AT_TIMESTAMP is supported for Amazon Kinesis, Apache Kafka and Amazon DocumentDB event sources -
        // DynamoDB Streams shard iterators have no timestamp form at all, so silently accepting it there
        // would promise a starting point that can never be honoured.
        boolean isKinesis = AwsArnUtils.isArnFor(eventSourceArn, "kinesis");
        if (!isKinesis && !EventSourceMappingSettings.isKafkaSource(eventSourceArn)
                && !EventSourceMappingSettings.isDocumentDb(eventSourceArn)) {
            throw new AwsException("InvalidParameterValueException",
                    "AT_TIMESTAMP is only supported for Amazon Kinesis, Amazon MSK, self-managed Apache Kafka, and "
                            + "Amazon DocumentDB event sources", 400);
        }
        Object rawTimestamp = request.get("StartingPositionTimestamp");
        if (rawTimestamp == null) {
            // As AWS's evaluation suite records it: https://github.com/aws/aws-emulator-evaluation-suite
            throw new AwsException("InvalidParameterValueException", "Need to specify a timestamp", 400);
        }
        if (!(rawTimestamp instanceof Number timestamp)) {
            throw new AwsException("InvalidParameterValueException",
                    "StartingPositionTimestamp must be a numeric epoch-seconds value", 400);
        }
        // Lambda speaks restJson1, whose timestamps are (possibly fractional) epoch seconds - the
        // same convention buildEsmResponse already uses for LastModified on the way back out.
        return new StartingPositionSpec(position, EpochSeconds.toMillis(timestamp.doubleValue()));
    }

    /**
     * Parses {@code ScalingConfig} out of a create/update request and applies
     * AWS-level validation: {@code MaximumConcurrency} must be in [2, 1000]
     * and is only valid on SQS event sources. Returns {@code null} when no
     * config was supplied or when the supplied config has no cap (AWS treats
     * an empty ScalingConfig as "clear the cap").
     */
    private ScalingConfig parseScalingConfig(Map<String, Object> request, String eventSourceArn) {
        Map<String, Object> map = structureMember(request, "ScalingConfig");
        if (map == null) {
            return null;
        }
        boolean isSqs = AwsArnUtils.isArnFor(eventSourceArn, "sqs");
        Object mc = map.get("MaximumConcurrency");
        if (mc == null) {
            if (!isSqs) {
                throw new AwsException("InvalidParameterValueException",
                        "ScalingConfig is only supported for Amazon SQS event source mappings", 400);
            }
            return null;
        }
        int maximumConcurrency = boundedInteger(mc, "ScalingConfig.MaximumConcurrency", 2, 1000);
        if (!isSqs) {
            throw new AwsException("InvalidParameterValueException",
                    "ScalingConfig is only supported for Amazon SQS event source mappings", 400);
        }
        return new ScalingConfig(maximumConcurrency);
    }

    /**
     * Parses {@code MetricsConfig} out of a create/update request. {@code Metrics} may only name
     * {@code EventCount}. Returns {@code null} when no metric is asked for, which clears the setting.
     */
    private static MetricsConfig parseMetricsConfig(Map<String, Object> request) {
        Map<String, Object> map = structureMember(request, "MetricsConfig");
        if (map == null || map.get("Metrics") == null) {
            return null;
        }
        if (!(map.get("Metrics") instanceof List<?> requested)) {
            throw new AwsException("SerializationException", "MetricsConfig.Metrics must be a JSON array or null", 400);
        }
        List<String> metrics = new ArrayList<>();
        for (Object metric : requested) {
            if (!EVENT_SOURCE_MAPPING_METRICS.contains(metric)) {
                throw SmithyValidationErrors.exception("InvalidParameterValueException",
                        "Value '" + requested + "' at 'metricsConfig.metrics' "
                                + "failed to satisfy constraint: Member must satisfy constraint: "
                                + "[Member must satisfy enum value set: " + EVENT_SOURCE_MAPPING_METRICS + "]");
            }
            if (!metrics.contains((String) metric)) {
                metrics.add((String) metric);
            }
        }
        return metrics.isEmpty() ? null : new MetricsConfig(metrics);
    }

    /**
     * Parses {@code MaximumBatchingWindowInSeconds} out of a create/update request and applies
     * AWS-level validation: it must be an integer in [0, 300]. Returns {@code null} when the field
     * is absent so a create leaves it unset and an update leaves the stored value untouched.
     */
    private Integer parseMaximumBatchingWindow(Map<String, Object> request) {
        return boundedInteger(request.get("MaximumBatchingWindowInSeconds"), "MaximumBatchingWindowInSeconds", 0, 300);
    }

    private Integer parseBatchSize(String operation, Map<String, Object> request) {
        Object raw = request.get("BatchSize");
        if (raw == null) {
            return null;
        }
        JsonNode batchSize = objectMapper.valueToTree(raw);
        LambdaEventSourceMappingRequestShapes.checkBatchSize(operation, batchSize);
        return batchSize.intValue();
    }

    private Integer parseMaximumRetryAttempts(Map<String, Object> request) {
        return boundedInteger(request.get("MaximumRetryAttempts"), "MaximumRetryAttempts", -1, 10000);
    }

    /** -1 (infinite) or 60 to 604800: the one member whose range has a gap. */
    private Integer parseMaximumRecordAgeInSeconds(Map<String, Object> request) {
        Object raw = request.get("MaximumRecordAgeInSeconds");
        String range = "-1 or between 60 and 604800";
        Integer value = boundedInteger(raw, "MaximumRecordAgeInSeconds", -1, 604800, range);
        if (value != null && value != -1 && value < 60) {
            throw outOfRange("MaximumRecordAgeInSeconds", range, value);
        }
        return value;
    }

    /**
     * Reads an integer member of an event source mapping request: {@code null} when absent, otherwise a
     * whole number from {@code minimum} to {@code maximum}, or {@code InvalidParameterValueException}. The
     * range is checked on the value as sent, before it is narrowed, so a value beyond {@code long} cannot
     * wrap into range.
     */
    static Integer boundedInteger(Object raw, String member, int minimum, int maximum) {
        return boundedInteger(raw, member, minimum, maximum, "between " + minimum + " and " + maximum);
    }

    private static Integer boundedInteger(Object raw, String member, int minimum, int maximum, String range) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Number number)) {
            throw new AwsException("InvalidParameterValueException", member + " must be a numeric value", 400);
        }
        double d = number.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.floor(d)) {
            throw new AwsException("InvalidParameterValueException", member + " must be an integer", 400);
        }
        if (d < minimum || d > maximum) {
            throw outOfRange(member, range, number);
        }
        return number.intValue();
    }

    private static AwsException outOfRange(String member, String range, Number value) {
        // Printed as a whole number whatever its JSON spelling: 301.0 reads as 301.
        String got = new BigDecimal(value.toString()).toBigInteger().toString();
        return new AwsException("InvalidParameterValueException",
                member + " must be " + range + " (got " + got + ")", 400);
    }

    /**
     * Parses {@code ParallelizationFactor}: an integer in [1, 10], accepted only on Kinesis and
     * DynamoDB Streams sources. Returns {@code null} when the field is absent.
     */
    private Integer parseParallelizationFactor(Map<String, Object> request, String eventSourceArn) {
        Integer value = boundedInteger(request.get("ParallelizationFactor"), "ParallelizationFactor", 1, 10);
        if (value != null && !isStreamSource(eventSourceArn)) {
            throw new AwsException("InvalidParameterValueException",
                    "ParallelizationFactor is only supported for Amazon Kinesis and Amazon DynamoDB Streams event sources",
                    400);
        }
        return value;
    }

    /**
     * Parses {@code TumblingWindowInSeconds}: an integer in [0, 900], accepted only on Kinesis and
     * DynamoDB Streams sources. Returns {@code null} when the field is absent.
     */
    private Integer parseTumblingWindow(Map<String, Object> request, String eventSourceArn) {
        Integer value = boundedInteger(request.get("TumblingWindowInSeconds"), "TumblingWindowInSeconds", 0, 900);
        if (value != null && !isStreamSource(eventSourceArn)) {
            throw new AwsException("InvalidParameterValueException",
                    "TumblingWindowInSeconds is only supported for Amazon Kinesis and Amazon DynamoDB Streams event "
                            + "sources", 400);
        }
        return value;
    }

    static boolean isStreamSource(String eventSourceArn) {
        return AwsArnUtils.isArnFor(eventSourceArn, "kinesis") || AwsArnUtils.isArnFor(eventSourceArn, "dynamodb");
    }

    private void startPollingHelper(EventSourceMapping esm) {
        if (esm.getEventSourceArn() == null) {
            return;
        }
        if (AwsArnUtils.isArnFor(esm.getEventSourceArn(), "sqs")) {
            poller.startPolling(esm);
        } else if (AwsArnUtils.isArnFor(esm.getEventSourceArn(), "kinesis")) {
            kinesisPoller.startPolling(esm);
        } else if (AwsArnUtils.isArnFor(esm.getEventSourceArn(), "dynamodb")) {
            dynamodbStreamsPoller.startPolling(esm);
        }
    }

    private void stopPollingHelper(EventSourceMapping esm) {
        if (esm.getEventSourceArn() == null) {
            return;
        }
        if (AwsArnUtils.isArnFor(esm.getEventSourceArn(), "sqs")) {
            poller.stopPolling(esm.getUuid());
        } else if (AwsArnUtils.isArnFor(esm.getEventSourceArn(), "kinesis")) {
            kinesisPoller.stopPolling(esm.getUuid());
        } else if (AwsArnUtils.isArnFor(esm.getEventSourceArn(), "dynamodb")) {
            dynamodbStreamsPoller.stopPolling(esm.getUuid());
        }
    }

    public EventSourceMapping getEventSourceMapping(String uuid) {
        return esmStore.get(uuid)
                .filter(this::inRequestRegion)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "EventSourceMapping not found: " + uuid, 404));
    }

    /**
     * Mappings are stored by UUID for every region, so a request sees only its own region's. A mapping
     * persisted before its region was recorded takes the region of its function ARN.
     */
    private boolean inRequestRegion(EventSourceMapping esm) {
        return inRegion(esm, regionResolver.getRegion());
    }

    private static boolean inRegion(EventSourceMapping esm, String requested) {
        String region = esm.getRegion();
        if (region == null && esm.getFunctionArn() != null && AwsArnUtils.isArn(esm.getFunctionArn())) {
            region = AwsArnUtils.parse(esm.getFunctionArn()).region();
        }
        return region == null || region.equals(requested);
    }

    /**
     * The ARN of the function, or of its version or alias, that the event source mapping of ARN {@code arn} invokes,
     * the mapping being the one a request in the account and Region the ARN names acts on. Empty for any other ARN, or
     * a mapping that is not there.
     */
    public Optional<String> mappedFunctionArn(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String uuid = LambdaArnUtils.eventSourceMappingUuid(parsed);
        return uuid == null || esmStore == null ? Optional.empty()
                : esmStore.readForAccount(parsed.accountId(), uuid).filter(esm -> inRegion(esm, parsed.region()))
                        .map(EventSourceMapping::getFunctionArn);
    }

    public List<EventSourceMapping> listEventSourceMappings(String functionArn) {
        return listEventSourceMappings(functionArn, null);
    }

    public List<EventSourceMapping> listEventSourceMappings(String functionArn, String eventSourceArn) {
        validatePattern(functionArn, "functionName", LIST_ESM_FUNCTION_NAME_PATTERN);
        validatePattern(eventSourceArn, "eventSourceArn", EVENT_SOURCE_ARN_PATTERN);
        if (eventSourceArn != null && !eventSourceArn.isBlank()) {
            EventSourceMappingSettings.requireKnownSource(eventSourceArn);
        }
        List<EventSourceMapping> mappings;
        if (functionArn != null && !functionArn.isBlank()) {
            // Accept bare name, partial ARN, or full ARN. The store matches
            // entries by their canonical short name, so normalize first.
            String shortName = LambdaArnUtils.resolve(functionArn).name();
            mappings = esmStore.listByFunction(shortName);
        } else {
            mappings = esmStore.list();
        }
        mappings = mappings.stream().filter(this::inRequestRegion).toList();
        if (eventSourceArn != null && !eventSourceArn.isBlank()) {
            mappings = mappings.stream()
                    .filter(esm -> eventSourceArn.equals(esm.getEventSourceArn()))
                    .toList();
        }
        return mappings;
    }

    public PaginatedResult<EventSourceMapping> listEventSourceMappings(String functionArn, String eventSourceArn,
                                                                       String maxItems, String marker) {
        Integer requested = LambdaPagination.requireMaxItems(maxItems, MAX_LIST_ESM_ITEMS);
        List<EventSourceMapping> mappings = listEventSourceMappings(functionArn, eventSourceArn);
        String function = functionArn == null || functionArn.isBlank() ? ""
                : LambdaArnUtils.resolve(functionArn).name();
        String source = eventSourceArn == null || eventSourceArn.isBlank() ? "" : eventSourceArn;
        String scope = regionResolver.getAccountId() + "\n" + regionResolver.getRegion() + "\n"
                + function + "\n" + source + "\n";
        return LambdaPagination.paginate(mappings, EventSourceMapping::getUuid, requested, LIST_ESM_PAGE_SIZE,
                marker, eventSourceMappingMarkers, scope);
    }

    /** Updates the mapping for nobody known, whom a key of its filter criteria refuses with IAM enforcement on. */
    public EventSourceMapping updateEventSourceMapping(String uuid, Map<String, Object> request) {
        return updateEventSourceMapping(uuid, request, null);
    }

    /**
     * Updates the mapping for {@code caller}, whom the customer managed keys its filter criteria are, or are to be,
     * encrypted with have to allow what Lambda asks of KMS ({@link EventSourceMappingKeyAuthorizer}).
     */
    public EventSourceMapping updateEventSourceMapping(String uuid, Map<String, Object> request, Caller caller) {
        validateEventSourceMappingStructures(request);
        validateBatchSize(request);

        EventSourceMapping esm = getEventSourceMapping(uuid);
        // Another update must not put filter criteria under a key this one has been allowed to take away.
        synchronized (esm) {
            return updateEventSourceMappingLocked(esm, request, caller);
        }
    }

    private EventSourceMapping updateEventSourceMappingLocked(EventSourceMapping esm, Map<String, Object> request,
                                                              Caller caller) {
        String uuid = esm.getUuid();
        boolean wasEnabled = esm.isEnabled();

        // The stored mapping is shared with the pollers, so every member is validated before any
        // of them is applied: a request that fails validation must leave the mapping unchanged.
        List<Consumer<EventSourceMapping>> changes = new ArrayList<>();

        if (request.containsKey("BatchSize")) {
            Integer requestedBatchSize = parseBatchSize("UpdateEventSourceMapping", request);
            int batchSize = requestedBatchSize != null ? requestedBatchSize : esm.getBatchSize();
            changes.add(m -> m.setBatchSize(batchSize));
        }
        if (request.containsKey("MaximumBatchingWindowInSeconds")) {
            Integer batchingWindow = parseMaximumBatchingWindow(request);
            changes.add(m -> m.setMaximumBatchingWindowInSeconds(batchingWindow));
        }
        if (request.containsKey("Enabled")) {
            boolean nowEnabled = !Boolean.FALSE.equals(request.get("Enabled"));
            changes.add(m -> {
                m.setEnabled(nowEnabled);
                m.setState(nowEnabled ? "Enabled" : "Disabled");
            });
        }
        ScalingConfig scaling = esm.getScalingConfig();
        if (request.containsKey("ScalingConfig")) {
            // AWS: passing ScalingConfig resets it. An empty object or one
            // with MaximumConcurrency=null clears the cap.
            ScalingConfig scalingConfig = parseScalingConfig(request, esm.getEventSourceArn());
            scaling = scalingConfig;
            changes.add(m -> m.setScalingConfig(scalingConfig));
        }
        ProvisionedPollerConfig provisioned = esm.getProvisionedPollerConfig();
        if (request.get("ProvisionedPollerConfig") != null) {
            ProvisionedPollerConfig provisionedPollers =
                    EventSourceMappingSettings.provisionedPollers(request, esm.getEventSourceArn());
            provisioned = provisionedPollers;
            changes.add(m -> m.setProvisionedPollerConfig(provisionedPollers));
        }
        EventSourceMappingSettings.requireOneWayToScale(scaling, provisioned);
        if (request.get("LoggingConfig") != null) {
            String systemLogLevel = EventSourceMappingSettings.systemLogLevel(request, esm.getEventSourceArn());
            changes.add(m -> m.setSystemLogLevel(systemLogLevel));
        }
        KafkaEventSourceConfig kafkaConfig = KafkaEventSourceSettings.updated(request, esm);
        KafkaEventSourceSettings.requireProvisionedForSchemas(kafkaConfig, provisioned);
        KafkaEventSourceSettings.requireSupportedInMode(request, kafkaConfig);
        changes.add(m -> m.setKafkaConfig(kafkaConfig));
        Map<String, String> documentDb = EventSourceMappingSettings.documentDb(request, esm.getEventSourceArn());
        if (documentDb != null) {
            changes.add(m -> m.setDocumentDbConfig(documentDb));
        }
        // UpdateEventSourceMapping has no Queues, but CloudFormation gives a change of it "No interruption", as of Topics.
        List<String> queues = EventSourceMappingSettings.queues(
                EventSourceMappingSettings.requestedQueues(request), esm.getEventSourceArn());
        if (queues != null) {
            changes.add(m -> m.setQueues(queues));
        }
        if (request.containsKey("MetricsConfig")) {
            MetricsConfig metricsConfig = parseMetricsConfig(request);
            changes.add(m -> m.setMetricsConfig(metricsConfig));
        }

        if (request.containsKey("BisectBatchOnFunctionError")) {
            Boolean bisect = request.get("BisectBatchOnFunctionError") instanceof Boolean b ? b : null;
            changes.add(m -> m.setBisectBatchOnFunctionError(bisect));
        }

        if (request.containsKey("MaximumRetryAttempts")) {
            Integer maximumRetryAttempts =
                    KafkaEventSourceSettings.retryAttempts(parseMaximumRetryAttempts(request), kafkaConfig);
            changes.add(m -> m.setMaximumRetryAttempts(maximumRetryAttempts));
        }
        if (request.containsKey("MaximumRecordAgeInSeconds")) {
            Integer maximumRecordAge = parseMaximumRecordAgeInSeconds(request);
            changes.add(m -> m.setMaximumRecordAgeInSeconds(maximumRecordAge));
        }
        if (request.get("ParallelizationFactor") != null) {
            // A JSON null is an absent member and leaves the stored factor unchanged.
            Integer parallelizationFactor = parseParallelizationFactor(request, esm.getEventSourceArn());
            changes.add(m -> m.setParallelizationFactor(parallelizationFactor));
        }
        if (request.get("TumblingWindowInSeconds") != null) {
            // As above; 0 switches the windows off.
            Integer tumblingWindow = parseTumblingWindow(request, esm.getEventSourceArn());
            changes.add(m -> m.setTumblingWindowInSeconds(tumblingWindow));
        }

        if (request.containsKey("DestinationConfig")) {
            EventSourceMapping.DestinationConfig destinationConfig = parseDestinationConfig(request);
            changes.add(m -> m.setDestinationConfig(destinationConfig));
        }

        EventSourceMapping.FilterCriteria filterCriteria = parseFilterCriteria(request, objectMapper);
        if (request.containsKey("FilterCriteria")) {
            // AWS: passing FilterCriteria replaces the whole set; an empty object or an empty
            // Filters array clears all filters.
            changes.add(m -> m.setFilterCriteria(filterCriteria));
        }

        if (request.get("FunctionResponseTypes") != null) {
            // AWS: passing FunctionResponseTypes replaces the list; an empty list turns
            // ReportBatchItemFailures off. A JSON null is an absent member and changes nothing.
            List<String> functionResponseTypes = parseFunctionResponseTypes(request);
            changes.add(m -> m.setFunctionResponseTypes(functionResponseTypes));
        }

        String functionArn = esm.getFunctionArn();
        if (request.containsKey("FunctionName")) {
            String fnName = (String) request.get("FunctionName");
            if (fnName != null && !fnName.isBlank()) {
                LambdaArnUtils.ResolvedFunctionRef fnRef = resolve(fnName);
                if (fnRef.region() != null && !fnRef.region().equals(esm.getRegion())) {
                    throw new AwsException("InvalidParameterValueException",
                            "Function ARN region '" + fnRef.region() + "' does not match event source region '" + esm.getRegion() + "'", 400);
                }
                ResolvedFunctionTarget target = resolveMappedFunction(esm.getRegion(), fnName, fnRef);
                functionArn = target.functionArn();
                changes.add(m -> {
                    m.setFunctionArn(target.functionArn());
                    m.setFunctionName(target.functionName());
                });
            }
        }

        if (request.containsKey("Topics")) {
            List<String> topics = requestedTopics(request);
            changes.add(m -> m.setTopics(topics));
        }

        if (request.containsKey("SourceAccessConfigurations")) {
            List<Map<String, Object>> sourceAccess = requestedSourceAccess(request);
            changes.add(m -> m.setSourceAccessConfigurations(sourceAccess));
        }

        String filterKey = authorizedFilterKey(esm, request, filterCriteria, functionArn, caller);
        changes.add(m -> m.setKmsKeyArn(filterKey));

        changes.forEach(change -> change.accept(esm));
        esm.setLastModified(System.currentTimeMillis());
        esmStore.save(esm);

        // Start/stop polling if enabled state changed
        if (!wasEnabled && esm.isEnabled()) {
            startPollingHelper(esm);
        } else if (wasEnabled && !esm.isEnabled()) {
            stopPollingHelper(esm);
        }

        LOG.infov("Updated ESM {0}: batchSize={1} enabled={2}", uuid, esm.getBatchSize(), esm.isEnabled());
        return esm;
    }

    /**
     * Gives a mapping the settings and the tags it had {@code before} a change, which leaves where it is in its source.
     * {@code caller} has to be allowed what {@link #updateEventSourceMapping} asks for the key of the filter criteria
     * where they, their key or the function are others now.
     */
    public void restoreEventSourceMapping(EventSourceMapping before, Caller caller) {
        EventSourceMapping esm = getEventSourceMapping(before.getUuid());
        synchronized (esm) {
            if (!Encryption.of(esm).equals(Encryption.of(before)) || !objectMapper.valueToTree(esm.getFilterCriteria())
                    .equals(objectMapper.valueToTree(before.getFilterCriteria()))) {
                Map<String, Object> request = new HashMap<>();
                request.put("KMSKeyArn", before.getKmsKeyArn() == null ? "" : before.getKmsKeyArn());
                request.put("FilterCriteria", before.getFilterCriteria());
                authorizedFilterKey(esm, request, before.getFilterCriteria(), before.getFunctionArn(), caller);
            }
            boolean wasEnabled = esm.isEnabled();
            esm.setEnabled(before.isEnabled());
            esm.setState(before.getState());
            esm.setBatchSize(before.getBatchSize());
            esm.setMaximumBatchingWindowInSeconds(before.getMaximumBatchingWindowInSeconds());
            esm.setFunctionArn(before.getFunctionArn());
            esm.setFunctionName(before.getFunctionName());
            esm.setFunctionResponseTypes(before.getFunctionResponseTypes());
            esm.setScalingConfig(before.getScalingConfig());
            esm.setMetricsConfig(before.getMetricsConfig());
            esm.setProvisionedPollerConfig(before.getProvisionedPollerConfig());
            esm.setSystemLogLevel(before.getSystemLogLevel());
            esm.setKafkaConfig(before.getKafkaConfig());
            esm.setDocumentDbConfig(before.getDocumentDbConfig());
            esm.setQueues(before.getQueues());
            esm.setKmsKeyArn(before.getKmsKeyArn());
            esm.setBisectBatchOnFunctionError(before.getBisectBatchOnFunctionError());
            esm.setMaximumRetryAttempts(before.getMaximumRetryAttempts());
            esm.setMaximumRecordAgeInSeconds(before.getMaximumRecordAgeInSeconds());
            esm.setParallelizationFactor(before.getParallelizationFactor());
            esm.setTumblingWindowInSeconds(before.getTumblingWindowInSeconds());
            esm.setDestinationConfig(before.getDestinationConfig());
            esm.setFilterCriteria(before.getFilterCriteria());
            esm.setTopics(before.getTopics());
            esm.setSourceAccessConfigurations(before.getSourceAccessConfigurations());
            esm.setTags(before.getTags());
            esm.setLastModified(System.currentTimeMillis());
            esmStore.save(esm);
            if (esm.isEnabled() && !wasEnabled) {
                startPollingHelper(esm);
            } else if (wasEnabled && !esm.isEnabled()) {
                stopPollingHelper(esm);
            }
        }
    }

    /**
     * The key the request names for the filter criteria, as the mapping to {@code functionArn} records it, null where
     * it names none.
     */
    private String requestedFilterKey(Map<String, Object> request, String functionArn) {
        String key = validatedOptionalString(request.get("KMSKeyArn"), "KMSKeyArn");
        if (key == null || key.isEmpty()) {
            return null;
        }
        validatePattern(key, "kMSKeyArn", MODEL_KMS_KEY_ARN_PATTERN);
        if (!AwsArnUtils.isArnFor(key, "kms")) {
            throw new AwsException("InvalidParameterValueException", "KMSKeyArn must be the ARN of an AWS KMS key", 400);
        }
        return filterKeys.recordedKey(key, functionArn);
    }

    /**
     * The key of the filter criteria after an update, null for none, once {@code caller} is allowed what it takes: to
     * encrypt with a key it names or puts criteria under, and to decrypt the criteria it leaves as they are where they
     * leave their key, or go to another function, whose ARN they are encrypted with.
     */
    private String authorizedFilterKey(EventSourceMapping esm, Map<String, Object> request,
                                       EventSourceMapping.FilterCriteria given, String functionArn, Caller caller) {
        String operation = "UpdateEventSourceMapping";
        Encryption before = Encryption.of(esm);
        String requested = requestedFilterKey(request, functionArn);
        String key = request.get("KMSKeyArn") == null ? before.key() : requested;
        Encryption after = new Encryption(key, functionArn, esm.getEventSourceArn());
        boolean moves = !request.containsKey("FilterCriteria") && hasFilters(esm.getFilterCriteria())
                && !after.equals(before);
        if (before.key() != null && moves) {
            filterKeys.requireDecryptable(caller, operation, before);
        }
        if (key != null && (requested != null || moves || hasFilters(given))) {
            filterKeys.requireEncryptable(caller, operation, after);
        }
        return key;
    }

    static boolean hasFilters(EventSourceMapping.FilterCriteria criteria) {
        return criteria != null && !criteria.getFilters().isEmpty();
    }

    /** What the response of {@code operation} gives {@code caller} of the filter criteria of a mapping. */
    FilterCriteriaView filterCriteriaFor(Caller caller, String operation, EventSourceMapping esm) {
        EventSourceMapping.FilterCriteria criteria;
        Encryption encryption;
        synchronized (esm) {
            criteria = esm.getFilterCriteria();
            encryption = Encryption.of(esm);
        }
        if (encryption.key() == null || !hasFilters(criteria)) {
            return new FilterCriteriaView(criteria, null);
        }
        return filterKeys.readRefusal(caller, operation, encryption)
                .map(refusal -> new FilterCriteriaView(null, refusal))
                .orElse(new FilterCriteriaView(criteria, null));
    }

    /** The filter criteria a response gives, or why it gives none. */
    record FilterCriteriaView(EventSourceMapping.FilterCriteria criteria, FilterCriteriaError error) {
    }

    public void deleteEventSourceMapping(String uuid) {
        EventSourceMapping esm = getEventSourceMapping(uuid); // throws 404 if not found
        stopPollingHelper(esm);
        esmStore.delete(uuid);
        if (AwsArnUtils.isArnFor(esm.getEventSourceArn(), "dynamodb")) {
            dynamodbStreamsPoller.mappingDeleted(uuid);
        } else if (AwsArnUtils.isArnFor(esm.getEventSourceArn(), "kinesis")) {
            kinesisPoller.mappingDeleted(uuid);
        }
        LOG.infov("Deleted ESM {0}", uuid);
    }

    // ──────────────────────────── Versions ────────────────────────────

    /**
     * Locked get-increment-put: StorageBackedMap has no atomic merge, so the
     * sequence must not interleave or concurrent PublishVersion calls could issue
     * duplicate version numbers. The lock is per counter key (same pattern as
     * the per-function concurrency lock) so publishes of unrelated functions do not
     * serialize on the instance monitor for the storage round-trip.
     */
    /**
     * The already-published version cut from {@code $LATEST}'s current revision, if there is one.
     *
     * <p>Versions published before {@code sourceRevisionId} was recorded carry null and never match,
     * so existing state keeps its previous behaviour rather than deduplicating against a revision
     * nobody wrote down.
     */
    private LambdaFunction latestPublishedFrom(String region, LambdaFunction fn, String description,
                                               boolean anyDescription) {
        String current = fn.writtenRevision();
        if (current == null) {
            return null;
        }
        // A hot-reload function's code lives in a bind-mounted directory that changes without any
        // API call, so revisionId cannot witness it. Deduplicating would hand back a version whose
        // identity no longer describes what will actually run, so these always publish.
        if (fn.getHotReloadHostPath() != null) {
            return null;
        }
        // Description is supplied at publish time rather than carried on $LATEST, so a publish that
        // names a new one is a real publish even when nothing else moved. LambdaVersionIntegrationTest
        // asserts exactly that: two publishes differing only in Description produce versions 1 and 2.
        // One that names none asks for no other description and gets the version with the one it has.
        // Only the most recent version counts. AWS compares against the last version, so a
        // description going A then B then A must publish again rather than matching the older A:
        // scanning every version would return version 1 and leave the caller with a version whose
        // place in the history is wrong.
        return newestVersion(region, fn.getFunctionName())
                .filter(v -> current.equals(v.getSourceRevisionId()))
                .filter(v -> anyDescription || description == null || description.equals(v.getDescription()))
                .orElse(null);
    }

    /** The highest-numbered published version of a function, if any. */
    private Optional<LambdaFunction> newestVersion(String region, String functionName) {
        return functionStore.listVersions(region, functionName).stream()
                .filter(v -> v.getVersion() != null && !"$LATEST".equals(v.getVersion()))
                .filter(v -> v.getVersion().chars().allMatch(Character::isDigit))
                .max(Comparator.comparingLong(v -> Long.parseLong(v.getVersion())));
    }

    /** Publishes an owned code snapshot; a failed one must not reference mutable {@code $LATEST}. */
    private String versionCodePath(String region, LambdaFunction fn, String version) {
        String current = fn.getCodeLocalPath();
        if (current == null || fn.getHotReloadHostPath() != null) {
            return current;
        }
        try {
            Path copied = codeStore.copyForVersion(
                    ownerAccount(fn), region, fn.getFunctionName(), version, Path.of(current));
            if (copied == null) {
                throw new IOException("Code directory is missing: " + current);
            }
            return copied.toAbsolutePath().normalize().toString();
        } catch (IOException e) {
            throw new AwsException("ServiceException",
                    "Could not create a code snapshot for version " + version + " of "
                            + fn.getFunctionName() + ": " + e.getMessage(), 500);
        }
    }

    private int nextVersionNumber(String counterKey, String legacyCounterKey) {
        synchronized (versionCounterLocks.computeIfAbsent(counterKey, k -> new Object())) {
            Integer current = versionCounters.get(counterKey);
            if (current == null && legacyCounterKey != null) {
                // Counters persisted before the key carried the owning account. Starting over
                // from 0 here would re-issue a version number that already names a snapshot.
                current = versionCounters.get(legacyCounterKey);
            }
            int next = (current != null ? current : 0) + 1;
            return next;
        }
    }

    /**
     * Version numbering belongs to the owning account, not to whichever account's
     * partition the counter map happens to be reached through.
     */
    static String versionCounterKey(String region, LambdaFunction fn) {
        return region + "::" + ownerAccount(fn) + "::" + fn.getFunctionName();
    }

    /** The pre-account counter key, still present in persisted state from before this change. */
    private static String legacyVersionCounterKey(String region, String functionName) {
        return region + "::" + functionName;
    }

    /** Package-private accessor for tests that need to seed or inspect counter state. */
    Map<String, Integer> versionCounters() {
        return versionCounters;
    }

    public LambdaFunction publishVersion(String region, String functionName, String description) {
        return publishVersion(region, functionName, description, null);
    }

    /**
     * Publishes a version of {@code $LATEST}.
     *
     * <p>An unchanged publish does not create a version: "AWS Lambda doesn't publish a version if
     * the function's configuration and code haven't changed since the last version". Publishing was
     * unconditional, so repeated publishes accumulated identical versions. "Unchanged" is decided by
     * {@code $LATEST}'s {@code revisionId}, which is regenerated on every code and configuration
     * update, so a version records the revision it was cut from and a later publish that finds it
     * unmoved returns that version.
     *
     * <p>{@code CodeSha256} is a precondition: "only publish a version if the hash value matches the
     * value that's specified". It was never parsed out of the request, so a caller that raced
     * someone else's deploy published code it had not authorised, silently (issue #2822).
     */
    public LambdaFunction publishVersion(String region, String functionName, String description,
                                         String expectedCodeSha256) {
        return publishVersion(region, functionName, description, expectedCodeSha256, null);
    }

    /** As {@link #publishVersion(String, String, String, String)}, only while {@code revisionId} is the latest. */
    public LambdaFunction publishVersion(String region, String functionName, String description,
                                         String expectedCodeSha256, String revisionId) {
        return publishVersionOrLast(region, functionName, description, expectedCodeSha256, revisionId, false)
                .version();
    }

    /** What PublishVersion gave: a version it {@code created}, or the last one, as nothing had changed since. */
    public record PublishedVersion(LambdaFunction version, boolean created) {}

    /** As {@link #publishVersion(String, String, String, String)}, for a caller that has to know which one it got. */
    public PublishedVersion publishVersionOrLast(String region, String functionName, String description,
                                                 String expectedCodeSha256) {
        return publishVersionOrLast(region, functionName, description, expectedCodeSha256, null, false);
    }

    /** As {@link #publishVersionOrLast}, where another description alone gives the last version too. */
    public PublishedVersion publishChangedVersionOrLast(String region, String functionName, String description,
                                                        String expectedCodeSha256) {
        return publishVersionOrLast(region, functionName, description, expectedCodeSha256, null, true);
    }

    private PublishedVersion publishVersionOrLast(String region, String functionName, String description,
                                                  String expectedCodeSha256, String revisionId,
                                                  boolean anyDescription) {
        LambdaFunction observed = getFunction(region, functionName);
        functionName = observed.getFunctionName();
        // Shares the per-function lock deleteFunction and extractZipCodeBytes take around their
        // own codeLocalPath-affecting work: without it, a version could be published in the
        // narrow window between reclaimLegacyCodeDirectoryIfUnused's check and its actual
        // delete, persisting a snapshot.codeLocalPath (below) that names a directory about to
        // be removed as unreferenced.
        synchronized (lockForConcurrencyOp(observed.getFunctionArn())) {
            LambdaFunction fn = getFunction(region, functionName);
            // Inside the lock UpdateFunctionCode and UpdateFunctionConfiguration now take, so the
            // hash cannot be checked against one version of $LATEST and the snapshot then taken
            // from another. Checking it outside would let an overlapping deploy publish code the
            // caller never authorised.
            // No isBlank() exclusion here. A present but empty value was previously treated as
            // absent, so it skipped the comparison entirely and published without checking
            // anything, which is the failure this precondition exists to prevent. It is simply
            // compared like any other value and fails as a mismatch, which avoids inventing an
            // error shape for the empty case that has not been measured against the live service.
            if (expectedCodeSha256 != null && !expectedCodeSha256.equals(fn.getCodeSha256())) {
                throw new AwsException("InvalidParameterValueException",
                        "CodeSHA256 (" + expectedCodeSha256 + ") is different from current CodeSHA256 in $LATEST",
                        400);
            }
            requireRevision(revisionId, fn.getRevisionId(), "GetFunction/GetAlias");

            LambdaFunction unchanged = latestPublishedFrom(region, fn, description, anyDescription);
            if (unchanged != null) {
                LOG.debugv("PublishVersion for {0} found nothing changed since version {1}; "
                        + "returning it rather than creating a duplicate", functionName, unchanged.getVersion());
                return new PublishedVersion(unchanged, false);
            }
            String counterKey = versionCounterKey(region, fn);
            String legacyCounterKey = legacyVersionCounterKey(region, functionName);
            boolean migrateLegacyCounter = !versionCounters.containsKey(counterKey);
            int version = nextVersionNumber(counterKey, legacyCounterKey);
            LambdaFunction snapshot = new LambdaFunction();
            snapshot.setAccountId(fn.getAccountId());
            snapshot.setFunctionName(fn.getFunctionName());
            snapshot.setVersion(String.valueOf(version));
            snapshot.setFunctionArn(fn.getFunctionArn().replace(":$LATEST", "") + ":" + version);
            snapshot.setRuntime(fn.getRuntime());
            snapshot.setRole(fn.getRole());
            snapshot.setHandler(fn.getHandler());
            snapshot.setDescription(description != null ? description : fn.getDescription());
            snapshot.setTimeout(fn.getTimeout());
            snapshot.setMemorySize(fn.getMemorySize());
            snapshot.setPackageType(fn.getPackageType());
            snapshot.setState(fn.getState());
            snapshot.setCodeSizeBytes(fn.getCodeSizeBytes());
            snapshot.setEnvironment(fn.getEnvironment());
            snapshot.setVpcConfig(fn.getVpcConfig() == null
                    ? null
                    : new HashMap<>(fn.getVpcConfig()));
            snapshot.setVpcId(fn.getVpcId());
            snapshot.setSnapStartApplyOn(fn.getSnapStartApplyOn());
            snapshot.setTenantIsolationMode(fn.getTenantIsolationMode());
            snapshot.setLogFormat(fn.getLogFormat());
            snapshot.setApplicationLogLevel(fn.getApplicationLogLevel());
            snapshot.setSystemLogLevel(fn.getSystemLogLevel());
            snapshot.setLogGroup(fn.getLogGroup());
            snapshot.setFileSystemConfigs(new ArrayList<>(fn.getFileSystemConfigs()));
            snapshot.setLastModified(System.currentTimeMillis());
            snapshot.setRevisionId(UUID.randomUUID().toString());
            snapshot.setSourceRevisionId(fn.writtenRevision());

            // Everything that determines what actually runs. Without these the snapshot describes a
            // function with no code: a version-qualified invoke resolves to it, launches a container
            // with nothing in it, and hangs to the function timeout instead of failing (#1987). A
            // published version is an immutable snapshot of code plus configuration, so it carries the
            // code location for every package type, not only Zip.
            // A version's own path to the code, not a reference to $LATEST's. Sharing that path
            // meant a later UpdateFunctionCode rewrote what an already-published version
            // ran, so the version advertised one CodeSha256 over a different build (issue #2958).
            // Nothing to do for image-backed or hot-reload functions, which keep the reference
            // they had: an image is already immutable by digest, and a hot-reload function's whole
            // point is that its bind-mounted directory tracks the developer's working tree.
            snapshot.setCodeLocalPath(versionCodePath(region, fn, String.valueOf(version)));
            snapshot.setCodeSha256(fn.getCodeSha256());
            snapshot.setCodeSigningConfigArn(fn.getCodeSigningConfigArn());
            snapshot.setS3Bucket(fn.getS3Bucket());
            snapshot.setS3Key(fn.getS3Key());
            snapshot.setS3BucketAccountId(fn.getS3BucketAccountId());
            snapshot.setHotReloadHostPath(fn.getHotReloadHostPath());
            snapshot.setImageUri(fn.getImageUri());
            snapshot.setResolvedImageUri(fn.getResolvedImageUri());
            snapshot.setImageConfigCommand(fn.getImageConfigCommand());
            snapshot.setImageConfigEntryPoint(fn.getImageConfigEntryPoint());
            snapshot.setImageConfigWorkingDirectory(fn.getImageConfigWorkingDirectory());
            snapshot.setLayers(fn.getLayers());
            snapshot.setArchitectures(fn.getArchitectures());
            snapshot.setEphemeralStorageSize(fn.getEphemeralStorageSize());
            snapshot.setTracingMode(fn.getTracingMode());
            snapshot.setDeadLetterTargetArn(fn.getDeadLetterTargetArn());
            snapshot.setKmsKeyArn(fn.getKmsKeyArn());
            snapshot.setDurableExecutionTimeout(fn.getDurableExecutionTimeout());
            snapshot.setDurableRetentionPeriodInDays(fn.getDurableRetentionPeriodInDays());
            snapshot.setDurableKmsKeyArn(fn.getDurableKmsKeyArn());
            snapshot.setUpdateRuntimeOn(fn.getUpdateRuntimeOn());
            snapshot.setRuntimeVersionArn(fn.getRuntimeVersionArn());

            boolean initializesEnvironment = snapStartInitializesEnvironment(snapshot);
            // Nobody waits for an environment that starts in the background, so its version is Active at once.
            boolean inBackground = initializesEnvironment && warmPool.startsInBackground();
            if (initializesEnvironment && !inBackground) {
                snapshot.setState(STATE_PENDING);
                snapshot.setStateReasonCode("Creating");
                snapshot.setStateReason("The function is being created.");
            }
            functionStore.save(region, snapshot);
            versionCounters.put(counterKey, version);
            if (migrateLegacyCounter) {
                versionCounters.remove(legacyCounterKey);
            }
            fn.revisePublished();
            functionStore.save(region, fn);
            LOG.infov("Published version {0} for function {1}", version, functionName);
            if (initializesEnvironment) {
                String lockKey = fn.getFunctionArn();
                Runnable initialization = () -> initializeSnapStartVersion(region, snapshot, lockKey);
                if (inBackground) {
                    warmPool.inBackground(initialization, () -> functionStore.getForAccount(ownerAccount(snapshot), region,
                            snapshot.getFunctionName(), snapshot.getVersion()).isEmpty());
                } else {
                    SNAP_START_INIT_THREADS.execute(initialization);
                }
            }
            warmPool.deployed(snapshot, snapshot.getVersion());
            return new PublishedVersion(snapshot, true);
        }
    }

    /**
     * Whether publishing this version also starts its first execution environment: Lambda runs a
     * SnapStart function's init once when it publishes the version, to take the snapshot. The
     * ephemeral executor keeps no environment, and a hot-reload function runs from the developer's
     * working tree, so neither has anything to start.
     */
    private boolean snapStartInitializesEnvironment(LambdaFunction version) {
        return "PublishedVersions".equals(version.getSnapStartApplyOn())
                && warmPool != null
                && !version.isHotReload()
                && config != null
                && !config.services().lambda().ephemeral();
    }

    /**
     * Runs the init of a freshly published SnapStart version and settles its state: Active when the
     * init finished or when this emulator could not start an environment (the Docker budget for
     * Lambda is full, Docker is unreachable), Failed when the function's own init failed or timed
     * out. The environment stays idle in the warm pool for the version's first invocation. A version that is Active
     * already, because its environment starts in the background, stays so.
     */
    private void initializeSnapStartVersion(String region, LambdaFunction version, String lockKey) {
        String accountId = ownerAccount(version);
        long timeoutMs = Math.max(SNAP_START_MIN_INIT_WAIT_SECONDS, version.getTimeout()) * 1000L;
        boolean pending = STATE_PENDING.equals(version.getState());
        String state = STATE_ACTIVE;
        String reasonCode = null;
        String reason = null;
        try {
            RequestScopes.callAsChecked(accountId, region, () -> pending
                    ? warmPool.initializeEnvironment(version, timeoutMs)
                    : warmPool.initializeInBackground(version, timeoutMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.infov("Interrupted while initializing version {0} of function {1}",
                    version.getVersion(), version.getFunctionName());
        } catch (Exception e) {
            LambdaInitException initFailure = causeOfType(e, LambdaInitException.class);
            EnvironmentKeyRefusedException keyRefusal = EnvironmentKeyRefusedException.findIn(e);
            if (DockerCapacityExceededException.findIn(e) != null) {
                LOG.infov("Not keeping an environment for version {0} of function {1}: "
                        + "the Docker budget for Lambda is full", version.getVersion(), version.getFunctionName());
            } else if (keyRefusal != null) {
                // The init code never ran: Lambda could not decrypt the variables. Calls are refused the same way
                // until the key is usable again, and the first one then starts the environment.
                LOG.infov("Not starting an environment for version {0} of function {1}: {2}",
                        version.getVersion(), version.getFunctionName(), keyRefusal.getMessage());
            } else if (e instanceof TimeoutException) {
                state = STATE_FAILED;
                reasonCode = "FunctionError.InitTimeout";
                reason = "The function's init did not finish within " + timeoutMs / 1000 + " seconds.";
            } else if (initFailure != null) {
                state = STATE_FAILED;
                reasonCode = "Runtime.InvalidEntrypoint".equals(initFailure.errorType())
                        ? "FunctionError.InvalidEntryPoint" : "FunctionError";
                reason = initFailure.getMessage();
            } else if (e instanceof ExecutionException && e.getCause() != null) {
                state = STATE_FAILED;
                reasonCode = "FunctionError";
                reason = "The function's init failed: " + e.getCause().getMessage();
            } else {
                LOG.warnv(e, "Could not start an environment for version {0} of function {1}",
                        version.getVersion(), version.getFunctionName());
            }
        }
        if (!pending && STATE_FAILED.equals(state)) {
            LOG.warnv("The environment that started ahead for version {0} of function {1} did not initialize: {2}",
                    version.getVersion(), version.getFunctionName(), reason);
        }
        if (!settleSnapStartVersion(lockKey, accountId, region, version, state, reasonCode, reason)) {
            warmPool.drainEnvironment(version);
        }
    }

    /**
     * Moves a version out of Pending. False when it no longer exists, which tells the caller to
     * stop the environment it started for a version that was deleted meanwhile.
     */
    private boolean settleSnapStartVersion(String lockKey, String accountId, String region, LambdaFunction version,
                                           String state, String reasonCode, String reason) {
        synchronized (lockForConcurrencyOp(lockKey)) {
            Optional<LambdaFunction> stored = functionStore.getForAccount(
                    accountId, region, version.getFunctionName(), version.getVersion());
            if (stored.isEmpty()) {
                return false;
            }
            LambdaFunction current = stored.get();
            if (STATE_PENDING.equals(current.getState())) {
                current.setState(state);
                current.setStateReasonCode(reasonCode);
                current.setStateReason(reason);
                functionStore.saveForAccount(accountId, region, current);
            }
            return true;
        }
    }

    /**
     * A version still Pending after a restart lost the environment its init was starting, and nothing
     * will finish that init, so it is Active: the first invocation starts an environment as usual.
     */
    void settlePendingVersions() {
        for (LambdaFunction fn : functionStore.listAll()) {
            if ("$LATEST".equals(fn.getVersion()) || !STATE_PENDING.equals(fn.getState())) {
                continue;
            }
            try {
                fn.setState(STATE_ACTIVE);
                fn.setStateReasonCode(null);
                fn.setStateReason(null);
                functionStore.saveForAccount(ownerAccount(fn), AwsArnUtils.parse(fn.getFunctionArn()).region(), fn);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not settle the state of version {0} of function {1}",
                        fn.getVersion(), fn.getFunctionName());
            }
        }
    }

    private static <T extends Throwable> T causeOfType(Throwable error, Class<T> type) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return type.cast(cause);
            }
        }
        return null;
    }

    private static List<LambdaFileSystemConfig> parseFileSystemConfigs(Object value) {
        if (value == null) {
            return new ArrayList<>();
        }
        if (!(value instanceof List<?> configs)) {
            throw new AwsException("InvalidParameterValueException",
                    "FileSystemConfigs must be a list", 400);
        }
        if (configs.size() > 1) {
            throw new AwsException("InvalidParameterValueException",
                    "A Lambda function supports at most one file system configuration", 400);
        }

        List<LambdaFileSystemConfig> parsed = new ArrayList<>();
        for (Object rawConfig : configs) {
            if (!(rawConfig instanceof Map<?, ?> config)) {
                throw new AwsException("InvalidParameterValueException",
                        "Each FileSystemConfigs entry must be an object", 400);
            }
            Object arnValue = config.get("Arn");
            Object mountPathValue = config.get("LocalMountPath");
            String arn = arnValue instanceof String string ? string : null;
            String localMountPath = mountPathValue instanceof String string ? string : null;
            if (arn == null || arn.isBlank() || arn.length() > 256) {
                throw new AwsException("InvalidParameterValueException",
                        "File system Arn must be 1 to 256 characters", 400);
            }
            if (!EFS_ACCESS_POINT_ARN.matcher(arn).matches()) {
                throw new AwsException("InvalidParameterValueException",
                        "File system Arn must identify an EFS access point", 400);
            }
            if (localMountPath == null || localMountPath.isBlank() || localMountPath.length() > 160
                    || !FILE_SYSTEM_LOCAL_MOUNT_PATH.matcher(localMountPath).matches()) {
                throw new AwsException("InvalidParameterValueException",
                        "LocalMountPath must be a directory directly under /mnt", 400);
            }
            parsed.add(new LambdaFileSystemConfig(arn, localMountPath));
        }
        return parsed;
    }

    private static List<String> validateArchitectures(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> architectures)) {
            throw SmithyValidationErrors.exception("InvalidParameterValueException",
                    "Value '" + value + "' at 'architectures' "
                            + "failed to satisfy constraint: Member must be a list");
        }
        if (architectures.isEmpty()) {
            throw SmithyValidationErrors.exception("InvalidParameterValueException",
                    "Value '[]' at 'architectures' "
                            + "failed to satisfy constraint: Member must have length greater than or equal to 1");
        }
        if (architectures.size() > 1) {
            throw SmithyValidationErrors.exception("InvalidParameterValueException",
                    "Value '" + architectures + "' at 'architectures' "
                            + "failed to satisfy constraint: Member must have length less than or equal to 1");
        }

        Object architecture = architectures.getFirst();
        if (!FUNCTION_ARCHITECTURES.contains(architecture)) {
            throw SmithyValidationErrors.exception("InvalidParameterValueException",
                    "Value '" + architecture
                            + "' at 'architectures.1.member' "
                            + "failed to satisfy constraint: Member must satisfy enum value set: "
                            + FUNCTION_ARCHITECTURES);
        }
        return List.of((String) architecture);
    }

    private static void validateFileSystemVpcConfig(List<LambdaFileSystemConfig> fileSystemConfigs,
                                                    Map<String, Object> vpcConfig) {
        if (fileSystemConfigs == null || fileSystemConfigs.isEmpty()) {
            return;
        }
        if (!hasValues(vpcConfig, "SubnetIds") || !hasValues(vpcConfig, "SecurityGroupIds")) {
            throw new AwsException("InvalidParameterValueException",
                    "EFS file system access requires VpcConfig with subnets and security groups", 400);
        }
    }

    // ─── VPC dependencies ────────────────────────────────────────────────────────

    /**
     * Whether a function of the caller's account, or a published version of one, names the subnet in its VpcConfig:
     * Lambda creates a Hyperplane network interface in each subnet a function's VpcConfig names, and EC2 refuses
     * DeleteSubnet while one is there.
     */
    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return functionStore.listWithVersionsForAccount(regionResolver.getAccountId(), region).stream()
                .anyMatch(fn -> namesSubnet(fn, subnetId));
    }

    /**
     * Whether a function of another account, or a version of one, names the subnet: a subnet shared with that
     * account through RAM holds the function's interface in the owner's subnet, so the owner's DeleteSubnet is
     * refused while it exists, also after the share ended. Not a function of an account that holds a subnet of that
     * id itself, whose function is in its own.
     */
    @Override
    public boolean hasSubnetDependencyOfOtherAccounts(String region, String subnetId,
                                                      Predicate<String> accountHoldsSubnet) {
        String caller = regionResolver.getAccountId();
        return functionStore.listAll().stream()
                .filter(fn -> region.equals(AwsArnUtils.regionOrDefault(fn.getFunctionArn(), "")))
                .filter(fn -> !caller.equals(ownerAccount(fn)) && !accountHoldsSubnet.test(ownerAccount(fn)))
                .anyMatch(fn -> namesSubnet(fn, subnetId));
    }

    /** Whether a function of the caller's account, or a version of one, is configured in the VPC. */
    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return functionStore.listWithVersionsForAccount(regionResolver.getAccountId(), region).stream()
                .anyMatch(fn -> vpcId.equals(fn.getVpcId()));
    }

    /** The functions of the caller's account that are configured in the VPC, or a version of which is. */
    @Override
    public List<VpcEncryptionBlocker> encryptionBlockers(String region, String vpcId) {
        return functionStore.listWithVersionsForAccount(regionResolver.getAccountId(), region).stream()
                .filter(fn -> vpcId.equals(fn.getVpcId())).map(LambdaFunction::getFunctionName).distinct()
                .map(name -> new VpcEncryptionBlocker(name, "lambda-function", "Lambda function in the VPC",
                        VpcEncryptionExclusion.LAMBDA))
                .toList();
    }

    private static boolean namesSubnet(LambdaFunction fn, String subnetId) {
        Object subnets = fn.getVpcConfig() == null ? null : fn.getVpcConfig().get("SubnetIds");
        return subnets instanceof List<?> list && list.contains(subnetId);
    }

    /**
     * Saves a function, under EC2's subnet lock when its VpcConfig names subnets, so a DeleteSubnet or DeleteVpc
     * either sees it or runs before it is stored, never between. A VpcConfig this request set is resolved again under
     * the lock: a subnet deleted since the request was validated is then unknown, as one never created is, and the
     * function infers no VPC from it.
     *
     * @param vpcConfigSet whether this request set the function's VpcConfig
     */
    private void saveHoldingSubnets(String region, LambdaFunction fn, boolean vpcConfigSet) {
        saveHoldingSubnets(region, fn, vpcConfigSet, false);
    }

    private void saveHoldingSubnets(String region, LambdaFunction fn, boolean vpcConfigSet, boolean creating) {
        Object subnets = fn.getVpcConfig() == null ? null : fn.getVpcConfig().get("SubnetIds");
        if (ec2Service != null && subnets instanceof List<?> list && !list.isEmpty()) {
            ec2Service.runWithSubnetReferencesHeld(region, () -> {
                if (vpcConfigSet) {
                    fn.setVpcId(resolveVpcId(region, fn.getVpcConfig()));
                }
                persistFunction(region, fn, creating);
            });
        } else {
            persistFunction(region, fn, creating);
        }
    }

    private void persistFunction(String region, LambdaFunction fn, boolean creating) {
        if (creating) {
            functionStore.create(region, fn);
        } else {
            functionStore.save(region, fn);
        }
    }

    /** Resolve the common VPC only after every requested subnet and security group is validated. */
    private String resolveVpcId(String region, Map<String, Object> vpcConfig) {
        List<String> subnetIds = vpcResourceIds(vpcConfig, "SubnetIds");
        List<String> groupIds = vpcResourceIds(vpcConfig, "SecurityGroupIds");
        if (subnetIds.isEmpty() && groupIds.isEmpty()) {
            return null;
        }
        if (subnetIds.isEmpty() || groupIds.isEmpty()) {
            throw new AwsException("InvalidParameterValueException",
                    "VpcConfig requires both subnet IDs and security group IDs", 400);
        }
        if (ec2Service == null) {
            throw new IllegalStateException("Lambda VPC configuration requires EC2");
        }
        List<Subnet> subnets = ec2Service.describeSubnetsForNewResources(region, subnetIds);
        if (!Set.copyOf(subnetIds).equals(
                subnets.stream().map(Subnet::getSubnetId).collect(Collectors.toSet()))) {
            throw new AwsException("InvalidParameterValueException",
                    "One or more subnet IDs in VpcConfig do not exist", 400);
        }
        String vpcId = subnets.getFirst().getVpcId();
        if (vpcId == null || subnets.stream().anyMatch(subnet -> !vpcId.equals(subnet.getVpcId()))) {
            throw new AwsException("InvalidParameterValueException",
                    "All subnets in VpcConfig must belong to the same VPC", 400);
        }
        List<SecurityGroup> groups = ec2Service.describeSecurityGroups(region, groupIds, List.of(), Map.of());
        if (!Set.copyOf(groupIds).equals(
                groups.stream().map(SecurityGroup::getGroupId).collect(Collectors.toSet()))) {
            throw new AwsException("InvalidParameterValueException",
                    "One or more security group IDs in VpcConfig do not exist", 400);
        }
        if (groups.stream().anyMatch(group -> !vpcId.equals(group.getVpcId()))) {
            throw new AwsException("InvalidParameterValueException",
                    "All subnets and security groups in VpcConfig must belong to the same VPC", 400);
        }
        return vpcId;
    }

    private static List<String> vpcResourceIds(Map<String, Object> vpcConfig, String member) {
        Object value = vpcConfig == null ? null : vpcConfig.get(member);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new AwsException("SerializationException", "VpcConfig." + member + " must be an array", 400);
        }
        List<String> ids = new ArrayList<>(list.size());
        for (Object id : list) {
            if (!(id instanceof String resourceId)) {
                throw new AwsException("SerializationException",
                        "VpcConfig." + member + " must contain strings", 400);
            }
            ids.add(resourceId);
        }
        return ids;
    }

    static Map<String, Object> structureMember(Map<String, Object> request, String member) {
        return structureValue(request.get(member), member);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> environmentVariables(Map<String, Object> environment) {
        if (environment == null) {
            return null;
        }
        Map<String, String> variables = (Map<String, String>) (Map<?, ?>) structureValue(
                environment.get("Variables"), "Environment.Variables");
        if (variables != null) {
            EnvironmentSizeOutputStream output = new EnvironmentSizeOutputStream();
            // A Writer preserves Unicode characters; Jackson's byte generator escapes surrogate pairs.
            try (OutputStreamWriter writer = new OutputStreamWriter(output, StandardCharsets.UTF_8)) {
                objectMapper.writer().without(SerializationFeature.INDENT_OUTPUT).writeValue(writer, variables);
            } catch (JacksonException | IOException e) {
                if (!output.truncated) {
                    throw new AwsException("SerializationException", "Environment.Variables could not be serialized", 400);
                }
            }
            if (output.size > MAX_ENVIRONMENT_BYTES) {
                throw new AwsException("InvalidParameterValueException",
                        "Lambda was unable to configure your environment variables because the environment variables "
                                + "you have provided exceeded the 4KB limit. String measured: " + output.measuredString(),
                        400);
            }
        }
        return variables;
    }

    private static final class EnvironmentSizeOutputStream extends OutputStream {
        private final byte[] measured = new byte[MAX_ENVIRONMENT_DIAGNOSTIC_BYTES];
        private int size;
        private boolean truncated;

        @Override
        public void write(int value) throws IOException {
            if (size == measured.length) {
                overflow();
            }
            measured[size++] = (byte) value;
        }

        @Override
        public void write(byte[] source, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, source.length);
            int copied = Math.min(length, measured.length - size);
            System.arraycopy(source, offset, measured, size, copied);
            size += copied;
            if (copied < length) {
                overflow();
            }
        }

        private void overflow() throws IOException {
            truncated = true;
            throw new IOException("Environment exceeds the diagnostic capture limit");
        }

        private String measuredString() {
            CharBuffer decoded = CharBuffer.allocate(size);
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.IGNORE)
                    .decode(ByteBuffer.wrap(measured, 0, size), decoded, true);
            return decoded.flip().toString() + (truncated ? "..." : "");
        }
    }

    /**
     * The request's {@code Tags} member as a string-to-string map, or {@code null} when it is
     * absent. A non-object member or a non-string tag value is a {@code SerializationException}.
     */
    static Map<String, String> requestTags(Map<String, Object> request) {
        Map<String, Object> requested = structureMember(request, "Tags");
        if (requested == null) {
            return null;
        }
        Map<String, String> tags = new HashMap<>();
        for (Map.Entry<String, Object> entry : requested.entrySet()) {
            if (!(entry.getValue() instanceof String value)) {
                throw new AwsException("SerializationException", "Tags values must be strings", 400);
            }
            tags.put(entry.getKey(), value);
        }
        return tags;
    }

    private static void validateEventSourceMappingStructures(Map<String, Object> request) {
        structureMember(request, "ScalingConfig");
        structureMember(request, "MetricsConfig");
        structureMember(request, "ProvisionedPollerConfig");
        structureMember(request, "LoggingConfig");
        structureMember(request, "AmazonManagedKafkaEventSourceConfig");
        structureMember(request, "SelfManagedKafkaEventSourceConfig");
        structureMember(request, "DocumentDBEventSourceConfig");
        Map<String, Object> destinationConfig = structureMember(request, "DestinationConfig");
        if (destinationConfig != null) {
            structureValue(destinationConfig.get("OnFailure"), "DestinationConfig.OnFailure");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> structureValue(Object value, String member) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new AwsException("SerializationException",
                member + " must be a JSON object or null", 400);
    }

    /** The isolation mode of a TenancyConfig, null without one. It is set when the function is created, and stays. */
    private static String tenantIsolationMode(Map<String, Object> tenancyConfig) {
        if (tenancyConfig == null) {
            return null;
        }
        Object mode = tenancyConfig.get("TenantIsolationMode");
        if (mode == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("tenancyConfig.tenantIsolationMode"));
        }
        validateEnum(mode, "tenancyConfig.tenantIsolationMode", List.of(LambdaTenancy.PER_TENANT));
        return mode.toString();
    }

    private static void validateSnapStart(Object value) {
        if (!(value instanceof Map<?, ?> snapStart)) {
            return;
        }
        Object applyOn = snapStart.get("ApplyOn");
        if (applyOn != null && !"None".equals(applyOn) && !"PublishedVersions".equals(applyOn)) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + applyOn + "' at 'snapStart.applyOn' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: "
                            + "[PublishedVersions, None]");
        }
    }

    private static void applySnapStart(LambdaFunction fn, Object value) {
        if (!(value instanceof Map<?, ?> snapStart)) {
            return;
        }
        validateSnapStart(value);
        fn.setSnapStartApplyOn(snapStartApplyOn(snapStart));
    }

    private static String snapStartApplyOn(Map<?, ?> snapStart) {
        Object applyOn = snapStart.get("ApplyOn");
        return applyOn instanceof String s && !s.isBlank() ? s : "None";
    }

    /**
     * Refuses {@code SnapStart ApplyOn=PublishedVersions} on a function that cannot use it. The Lambda
     * SnapStart guide supports it for Java 11 and later, Python 3.12 and later and .NET 8 and later
     * (zip or container image), and says it does not support Amazon EFS or ephemeral storage above
     * 512 MB. Provisioned concurrency is refused where it is configured, on the version or alias.
     * A container image function has no runtime to check, so only the other two limits apply to it.
     */
    private static void requireSnapStartCompatible(LambdaFunction fn, String applyOn, String runtime,
                                                   int ephemeralStorageMb,
                                                   List<LambdaFileSystemConfig> fileSystemConfigs) {
        if (!"PublishedVersions".equals(applyOn)) {
            return;
        }
        LambdaTenancy.requireNoTenants(fn, "SnapStart");
        if (runtime != null && !snapStartRuntime(runtime)) {
            throw new AwsException("InvalidParameterValueException",
                    "SnapStart is not supported for runtime " + runtime, 400);
        }
        if (fileSystemConfigs != null && !fileSystemConfigs.isEmpty()) {
            throw new AwsException("InvalidParameterValueException",
                    "SnapStart is not supported for functions that use Amazon EFS", 400);
        }
        if (ephemeralStorageMb > SNAP_START_MAX_EPHEMERAL_STORAGE_MB) {
            throw new AwsException("InvalidParameterValueException",
                    "SnapStart is not supported for functions with ephemeral storage larger than "
                            + SNAP_START_MAX_EPHEMERAL_STORAGE_MB + " MB", 400);
        }
    }

    private static boolean snapStartRuntime(String runtime) {
        return runtimeVersionAtLeast(SNAP_START_JAVA_RUNTIME, runtime, 11)
                || runtimeVersionAtLeast(SNAP_START_PYTHON_RUNTIME, runtime, 12)
                || runtimeVersionAtLeast(SNAP_START_DOTNET_RUNTIME, runtime, 8);
    }

    private static boolean runtimeVersionAtLeast(Pattern pattern, String runtime, int minimum) {
        Matcher matcher = pattern.matcher(runtime);
        return matcher.matches() && Integer.parseInt(matcher.group(1)) >= minimum;
    }

    /** The members of a request's DurableConfig after type, range and pattern validation; each may be absent. */
    private record DurableConfigRequest(Integer executionTimeout, Integer retentionPeriodInDays, String kmsKeyArn) {
    }

    private static DurableConfigRequest durableConfigRequest(Map<String, Object> durableConfig) {
        if (durableConfig == null) {
            return null;
        }
        Integer executionTimeout = durableConfigInteger(durableConfig.get("ExecutionTimeout"),
                "ExecutionTimeout", MAX_DURABLE_EXECUTION_TIMEOUT_SECONDS);
        Integer retentionPeriodInDays = durableConfigInteger(durableConfig.get("RetentionPeriodInDays"),
                "RetentionPeriodInDays", MAX_DURABLE_RETENTION_DAYS);
        Object kmsKeyArn = durableConfig.get("KMSKeyArn");
        if (kmsKeyArn != null && !(kmsKeyArn instanceof String)) {
            throw new AwsException("SerializationException", "DurableConfig.KMSKeyArn must be a string", 400);
        }
        validatePattern(kmsKeyArn, "durableConfig.kMSKeyArn", MODEL_KMS_KEY_ARN_PATTERN);
        return new DurableConfigRequest(executionTimeout, retentionPeriodInDays, (String) kmsKeyArn);
    }

    private static Integer durableConfigInteger(Object value, String member, int maximum) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)) {
            throw new AwsException("SerializationException", "DurableConfig." + member + " must be an integer", 400);
        }
        long number = ((Number) value).longValue();
        if (number < 1 || number > maximum) {
            String field = "durableConfig." + Character.toLowerCase(member.charAt(0)) + member.substring(1);
            String bound = number < 1 ? "greater than or equal to 1" : "less than or equal to " + maximum;
            throw SmithyValidationErrors.validationException(
                    "Value '" + number + "' at '" + field + "' failed to satisfy "
                            + "constraint: Member must have value " + bound);
        }
        return (int) number;
    }

    private static void applyDurableConfig(LambdaFunction fn, DurableConfigRequest durable) {
        if (durable == null) {
            return;
        }
        fn.setDurableRetentionPeriodInDays(DEFAULT_DURABLE_RETENTION_DAYS);
        mergeDurableConfig(fn, durable);
        fn.setLogFormat("JSON");
    }

    /** UpdateFunctionConfiguration merges DurableConfig per member; a member left out keeps its stored value. */
    private static void mergeDurableConfig(LambdaFunction fn, DurableConfigRequest durable) {
        if (durable.executionTimeout() != null) {
            fn.setDurableExecutionTimeout(durable.executionTimeout());
        }
        if (durable.retentionPeriodInDays() != null) {
            fn.setDurableRetentionPeriodInDays(durable.retentionPeriodInDays());
        }
        if (durable.kmsKeyArn() != null) {
            fn.setDurableKmsKeyArn(durable.kmsKeyArn().isEmpty() ? null : durable.kmsKeyArn());
        }
    }

    private static void validateLoggingConfig(Object value, boolean durable) {
        if (!(value instanceof Map<?, ?> logging)) {
            return;
        }
        if (durable && "Text".equals(logging.get("LogFormat"))) {
            throw new AwsException("InvalidParameterValueException",
                    "You cannot use plain text logs with a durable function. Only JSON format logs are supported",
                    400);
        }
        validateEnum(logging.get("LogFormat"), "loggingConfig.logFormat", List.of("JSON", "Text"));
        // In the order Lambda lists them in the message (measured, eu-west-1, 2026-10-18).
        validateEnum(logging.get("ApplicationLogLevel"), "loggingConfig.applicationLogLevel",
                List.of("FATAL", "TRACE", "WARN", "ERROR", "INFO", "DEBUG"));
        validateEnum(logging.get("SystemLogLevel"), "loggingConfig.systemLogLevel",
                List.of("WARN", "INFO", "DEBUG"));
        // Measured on Lambda (eu-west-1, 2026-10-18): either level under Text, named or the default
        // format, is refused on create and update alike, not stored and not ignored.
        if ("Text".equals(logFormat(logging, durable)) && (nonBlank(logging.get("ApplicationLogLevel")) != null
                || nonBlank(logging.get("SystemLogLevel")) != null)) {
            throw new AwsException("InvalidParameterValueException",
                    "LogLevel is not supported when LogFormat is set to \"Text\". Remove LogLevel from your "
                            + "request or change the LogFormat to \"JSON\" and try again.", 400);
        }
        validateLogGroup(logging.get("LogGroup"));
    }

    /** The LogFormat a LoggingConfig names, else the function's default: JSON if durable, Text otherwise. */
    private static String logFormat(Map<?, ?> logging, boolean durable) {
        String named = nonBlank(logging.get("LogFormat"));
        return named != null ? named : durable ? "JSON" : "Text";
    }

    static void validateEnum(Object value, String field, List<String> allowed) {
        if (value == null || allowed.contains(value)) {
            return;
        }
        throw SmithyValidationErrors.validationException(
                "Value '" + value + "' at '" + field + "' failed to satisfy "
                        + "constraint: Member must satisfy enum value set: ["
                        + String.join(", ", allowed) + "]");
    }

    /**
     * A list member is either absent (null) or a JSON array; any other JSON type is a deserialization
     * failure, so it must not be mistaken for an absent member and silently clear a stored value.
     */
    private static Object requireListOrNull(Object value, String field) {
        if (value != null && !(value instanceof List<?>)) {
            throw new AwsException("SerializationException", field + " must be a JSON array or null", 400);
        }
        return value;
    }

    /** Validates every element of a request-supplied list against an enum, and its max size. */
    static void validateEnumList(Object value, String field, List<String> allowed, int maxItems) {
        if (!(requireListOrNull(value, field) instanceof List<?> list)) {
            return;
        }
        validateMaxItems(list, field, maxItems);
        for (Object item : list) {
            validateEnum(item, field + ".member", allowed);
        }
    }

    /** Validates a request-supplied string against a botocore regex constraint, when present. */
    static void validatePattern(Object value, String field, Pattern pattern) {
        if (!(value instanceof String s) || s.isEmpty()) {
            return;
        }
        if (!pattern.matcher(s).matches()) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + s + "' at '" + field + "' failed to satisfy "
                            + "constraint: Member must satisfy regular expression pattern: " + pattern.pattern());
        }
    }

    /** Validates every element of a request-supplied string list against a pattern, and its max size. */
    private static void validateArnList(Object value, String field, Pattern pattern, int maxItems) {
        if (!(requireListOrNull(value, field) instanceof List<?> list)) {
            return;
        }
        validateMaxItems(list, field, maxItems);
        for (Object item : list) {
            validatePattern(item, field + ".member", pattern);
        }
    }

    /** Enforces a shape's 1-character minimum: an empty string is rejected, and null too when the member is required. */
    static void validateNonEmpty(String value, String field, boolean required) {
        if ((value == null && required) || (value != null && value.isEmpty())) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + (value == null ? "" : value) + "' at '" + field
                            + "' failed to satisfy constraint: Member must have length greater than or equal to 1");
        }
    }

    /** Topics: at most MAX_TOPICS entries, each 1 to MAX_TOPIC_LENGTH characters matching TOPIC_PATTERN. */
    private static void validateTopicConstraints(List<?> topics) {
        for (Object topic : topics) {
            if (topic instanceof String s) {
                validateNonEmpty(s, "topics.member", false);
            }
        }
        validateArnList(topics, "topics", TOPIC_PATTERN, MAX_TOPICS);
        for (Object topic : topics) {
            validateMaxLength(topic, "topics.member", MAX_TOPIC_LENGTH);
        }
    }

    private static List<String> requestedTopics(Map<String, Object> request) {
        if (!(request.get("Topics") instanceof List<?> requested) || requested.isEmpty()) {
            throw new AwsException("InvalidParameterValueException",
                    "Topics must be a non-empty list of strings", 400);
        }
        validateTopicConstraints(requested);
        List<String> topics = new ArrayList<>();
        for (Object item : requested) {
            if (!(item instanceof String topic) || topic.isBlank()) {
                throw new AwsException("InvalidParameterValueException",
                        "Topics elements must be non-blank strings", 400);
            }
            topics.add(topic);
        }
        return topics;
    }

    /** The {@code SourceAccessConfigurations} of a create or update request, or {@code null} when it has none. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> requestedSourceAccess(Map<String, Object> request) {
        Object requested = request.get("SourceAccessConfigurations");
        if (requested == null) {
            return null;
        }
        if (!(requested instanceof List<?> list)) {
            throw new AwsException("InvalidParameterValueException",
                    "SourceAccessConfigurations must be a list", 400);
        }
        validateSourceAccess(list);
        List<Map<String, Object>> access = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> entry)) {
                throw new AwsException("InvalidParameterValueException",
                        "SourceAccessConfiguration entries must be JSON objects", 400);
            }
            access.add((Map<String, Object>) entry);
        }
        return access;
    }

    /**
     * The range every event source has. AWS's evaluation suite records the refusal, on create before the function is
     * looked up (https://github.com/aws/aws-emulator-evaluation-suite).
     */
    private static void validateBatchSize(Map<String, Object> request) {
        if (request.get("BatchSize") instanceof Number size) {
            // The cast stays at the largest long for a number above it, where longValue() starts again from below.
            String violation =
                    SmithyValidationErrors.outOfRange("batchSize", (long) size.doubleValue(), 1, MAX_BATCH_SIZE);
            if (violation != null) {
                throw SmithyValidationErrors.validationException(violation);
            }
        }
    }

    private static void validateSourceAccess(List<?> access) {
        validateMaxItems(access, "sourceAccessConfigurations", MAX_SOURCE_ACCESS_CONFIGURATIONS);
        for (int i = 0; i < access.size(); i++) {
            if (access.get(i) instanceof Map<?, ?> entry) {
                validateEnum(entry.get("Type"), "sourceAccessConfigurations." + (i + 1) + ".member.type",
                        SOURCE_ACCESS_TYPES);
            }
        }
    }

    private static void validateS3CodeLocation(String bucket, String key, String objectVersion) {
        if (bucket != null) {
            if (bucket.length() < 3) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + bucket + "' at 's3Bucket' failed to satisfy constraint: "
                                + "Member must have length greater than or equal to 3");
            }
            validateMaxLength(bucket, "s3Bucket", 63);
            validatePattern(bucket, "s3Bucket", S3_BUCKET_PATTERN);
        }
        if (key != null) {
            validateNonEmpty(key, "s3Key", false);
            validateMaxLength(key, "s3Key", 1024);
        }
        if (objectVersion != null) {
            validateNonEmpty(objectVersion, "s3ObjectVersion", false);
            validateMaxLength(objectVersion, "s3ObjectVersion", 1024);
        }
    }

    private static void validateAliasMembers(String functionVersion, String description) {
        validateNonEmpty(functionVersion, "functionVersion", false);
        validateMaxLength(functionVersion, "functionVersion", 1024);
        validatePattern(functionVersion, "functionVersion", ALIAS_FUNCTION_VERSION_PATTERN);
        validateMaxLength(description, "description", 256);
    }

    private static void validateMaxItems(List<?> list, String field, int maxItems) {
        if (list.size() > maxItems) {
            throw SmithyValidationErrors.validationException(
                    "Value at '" + field + "' failed to satisfy constraint: "
                            + "Member must have length less than or equal to " + maxItems);
        }
    }

    static void validateMaxLength(Object value, String field, int maxLength) {
        if (!(value instanceof String s) || s.length() <= maxLength) {
            return;
        }
        throw SmithyValidationErrors.validationException(
                "Value at '" + field + "' failed to satisfy constraint: "
                        + "Member must have length less than or equal to " + maxLength);
    }

    /**
     * LogGroup is the one LoggingConfig member with a documented length and character
     * constraint rather than an enum: 1-512 characters, {@code [.\-_/#A-Za-z0-9]+}.
     *
     * <p>A blank LogGroup (empty or whitespace-only) is deliberately read as "not supplied"
     * rather than as a violation of that 1-character minimum, so {@link #applyLoggingConfig}
     * falls back to the {@code /aws/lambda/} default exactly as it does for an absent member.
     * The minimum is real in the service model, but botocore enforces it client side, so an
     * empty LogGroup never reaches the wire from an SDK caller and nobody has observed what
     * the service itself answers to one. Rejecting it here would be a 400 we inferred rather
     * than measured; accepting it costs a caller nothing. That leniency is pinned by
     * {@code LambdaVpcSnapStartLoggingIntegrationTest}, so a later reader who wants the
     * minimum enforced has to change the decision, not just the guard.
     */
    private static void validateLogGroup(Object value) {
        if (!(value instanceof String group) || group.isBlank()) {
            return;
        }
        if (group.length() > 512 || !LOG_GROUP_PATTERN.matcher(group).matches()) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + group + "' at 'loggingConfig.logGroup' failed to "
                            + "satisfy constraint: Member must satisfy regular expression pattern: "
                            + "[.\\-_/#A-Za-z0-9]+ or member must have length less than or equal to 512");
        }
    }

    /**
     * Under IAM enforcement, refuses an execution role Lambda could not assume for the function, as CreateFunction and
     * UpdateFunctionConfiguration do ({@link LambdaExecutionRoleTrust}).
     */
    private void requireAssumableRole(String role, String functionArn) {
        if (enforcesIam()) {
            executionRoleTrust.requireAssumable(role, functionArn);
        }
    }

    /** Under IAM enforcement, refuses to set a target the function's execution role may not send to. */
    private void requireAllowedTarget(Setting setting, String role, String targetArn, String functionArn) {
        if (enforcesIam()) {
            destinationAccess.requireAllowed(setting, role, targetArn, functionArn);
        }
    }

    /** Under IAM enforcement, refuses a VPC the function's execution role may not make network interfaces in. */
    private void requireConnectableRole(String role, String functionArn, Map<String, Object> vpcConfig) {
        if (enforcesIam()) {
            networkAccess.requireConnectable(role, functionArn, vpcResourceIds(vpcConfig, "SubnetIds"),
                    vpcResourceIds(vpcConfig, "SecurityGroupIds"));
        }
    }

    /** Whether two VPC configurations have the same subnets and security groups, so the same network interfaces. */
    private static boolean sameNetwork(Map<String, Object> one, Map<String, Object> other) {
        return Stream.of("SubnetIds", "SecurityGroupIds").allMatch(member ->
                Set.copyOf(vpcResourceIds(one, member)).equals(Set.copyOf(vpcResourceIds(other, member))));
    }

    /** Under IAM enforcement, refuses to map a source the function's execution role may not read or look up. */
    private void requireReadableSource(ResolvedFunctionTarget target, String sourceArn, List<String> secrets) {
        if (!enforcesIam()) {
            return;
        }
        if (AwsArnUtils.isArnFor(sourceArn, "sqs") || isStreamSource(sourceArn)) {
            readAccess.requireReadable(target.role(), target.functionArn(), sourceArn);
        } else {
            readAccess.requireLookup(target.role(), target.functionArn(), sourceArn, secrets);
        }
    }

    /** The URI of each source access of a mapping, empty for one that has none. */
    private static List<String> secretsOf(List<Map<String, Object>> sourceAccess) {
        return sourceAccess == null ? List.of()
                : sourceAccess.stream().map(access -> access.get("URI") instanceof String uri ? uri : "").toList();
    }

    /** Whether IAM enforcement is on; a service built without a configuration has none to turn it on with. */
    private boolean enforcesIam() {
        return config != null && config.services().iam().enforcementEnabled();
    }

    /**
     * Role must be an IAM role ARN ({@code arn:aws*:iam::ACCOUNT:role/NAME}); blank/absent is
     * only valid because callers gate this on {@code containsKey("Role")} beforehand.
     */
    private static void validateRoleArn(String role) {
        if (role == null || !ROLE_ARN_PATTERN.matcher(role).matches()) {
            throw SmithyValidationErrors.exception("InvalidParameterValueException",
                    "Value '" + role + "' at 'role' failed to satisfy "
                            + "constraint: Member must satisfy regular expression pattern: "
                            + ROLE_ARN_PATTERN.pattern());
        }
    }

    /**
     * Handler must be a 0-128 character string with no whitespace; unlike {@code Description},
     * a caller-supplied {@code null} is rejected rather than treated as "clear it" — {@code null}
     * is not a string at all, and Handler names the file AWS invokes, so silently nulling it out
     * would break every subsequent invocation instead of failing the request that caused it.
     */
    private static void validateHandler(String handler) {
        if (handler == null) {
            throw SmithyValidationErrors.exception("InvalidParameterValueException",
                    "Value 'null' at 'handler' failed to satisfy "
                            + "constraint: Member must not be null");
        }
        if (handler.isEmpty()) {
            return;
        }
        if (handler.length() > MAX_HANDLER_LENGTH || !HANDLER_PATTERN.matcher(handler).matches()) {
            throw SmithyValidationErrors.exception("InvalidParameterValueException",
                    "Value '" + handler + "' at 'handler' failed to satisfy "
                            + "constraint: Member must satisfy regular expression pattern: "
                            + HANDLER_PATTERN.pattern() + " or member must have length less than or equal to "
                            + MAX_HANDLER_LENGTH);
        }
    }

    /**
     * LoggingConfig is replaced wholesale, not merged: AWS resets any member the request omits
     * back to its default, so an update that names only LogFormat drops a previously set LogGroup.
     *
     * <p>ApplicationLogLevel and SystemLogLevel are JSON-format-only: {@link #validateLoggingConfig}
     * refuses either under Text, as Lambda does, so they are only ever stored for JSON.
     */
    private static void applyLoggingConfig(LambdaFunction fn, Object value) {
        if (!(value instanceof Map<?, ?> logging)) {
            return;
        }
        LoggingSettings settings = loggingSettings(logging, fn.isDurable());
        fn.setLogFormat(settings.logFormat());
        fn.setApplicationLogLevel(settings.applicationLogLevel());
        fn.setSystemLogLevel(settings.systemLogLevel());
        fn.setLogGroup(settings.logGroup());
    }

    /** A function's logging settings as Lambda stores them; see {@link #loggingSettings(Map, boolean)}. */
    public record LoggingSettings(String logFormat, String applicationLogLevel, String systemLogLevel,
                                  String logGroup) {
    }

    /**
     * What Lambda stores for a LoggingConfig, once it is valid: an omitted LogFormat is the
     * function's default, JSON for a durable function and Text otherwise, and a blank value is an
     * omitted one, an omitted LogGroup meaning {@code /aws/lambda/<name>}. An invalid value is
     * refused as Lambda refuses it, a log level under Text included, so a comparison of these
     * settings cannot pass it as unchanged.
     */
    public static LoggingSettings loggingSettings(Map<?, ?> logging, boolean durable) {
        validateLoggingConfig(logging, durable);
        return new LoggingSettings(logFormat(logging, durable), nonBlank(logging.get("ApplicationLogLevel")),
                nonBlank(logging.get("SystemLogLevel")), nonBlank(logging.get("LogGroup")));
    }

    /** The function's stored logging settings, its default LogFormat when it has none stored. */
    public static LoggingSettings loggingSettings(LambdaFunction fn) {
        return new LoggingSettings(
                fn.getLogFormat() != null ? fn.getLogFormat() : logFormat(Map.of(), fn.isDurable()),
                fn.getApplicationLogLevel(), fn.getSystemLogLevel(), fn.getLogGroup());
    }

    private static String nonBlank(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private static boolean hasValues(Map<String, Object> config, String key) {
        return config != null
                && config.get(key) instanceof List<?> values
                && !values.isEmpty();
    }

    public List<LambdaFunction> listVersionsByFunction(String region, String functionName) {
        LambdaFunction fn = getFunction(region, functionName); // verify function exists
        return functionStore.listVersions(region, fn.getFunctionName());
    }

    /**
     * Deletes a single published version of a function (DeleteFunction with a numeric qualifier),
     * leaving {@code $LATEST} and every other version untouched. Deleting an already-gone version
     * is a no-op; a missing function is a 404.
     */
    public void deleteVersion(String region, String functionName, String version) {
        if (version == null || version.isBlank() || "$LATEST".equals(version)) {
            throw new AwsException("InvalidParameterValueException",
                    "Version must be a published version number, got: " + version, 400);
        }
        LambdaFunction fn = getFunction(region, functionName); // throws 404 if not found
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            Optional<LambdaFunction> deletedVersion = functionStore.get(region, fn.getFunctionName(), version);
            warmPool.deleteQualifier(fn, version);
            functionStore.deleteVersion(region, fn.getFunctionName(), version);
            deletedVersion.ifPresent(snapshot -> warmPool.retireFunctionCode(List.of(snapshot)));
        }
        LOG.infov("Deleted version {0} of function {1}", version, fn.getFunctionName());
    }

    // ──────────────────────────── Aliases ────────────────────────────

    public LambdaAlias createAlias(String region, String functionName, String aliasName,
                                   String functionVersion, String description,
                                   Map<String, Double> routingConfig) {
        return createAlias(region, functionName, aliasName, functionVersion, description, routingConfig, false);
    }

    /** Creates the alias a stack goes back to, also on a version that isn't there, which an earlier Floci took. */
    public LambdaAlias recreateAlias(String region, String functionName, String aliasName,
                                     String functionVersion, String description,
                                     Map<String, Double> routingConfig) {
        return createAlias(region, functionName, aliasName, functionVersion, description, routingConfig, true);
    }

    private LambdaAlias createAlias(String region, String functionName, String aliasName,
                                    String functionVersion, String description,
                                    Map<String, Double> routingConfig, boolean former) {
        validateAliasName(aliasName);
        validateAliasMembers(functionVersion, description);
        LambdaFunction fn = getFunction(region, functionName);
        functionName = fn.getFunctionName();
        LambdaAlias alias = new LambdaAlias();
        // Under the function's write lock, as the other alias writers are: the check that the name is free and the
        // save are one step, and neither runs while a policy commit of the function is in flight. The function is
        // read again there, as it may have been deleted meanwhile.
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            fn = getFunction(region, functionName);
            if (aliasStore != null && aliasStore.get(region, functionName, aliasName).isPresent()) {
                throw new AwsException("ResourceConflictException", "Alias already exists: " + aliasName, 409);
            }
            if (!former) {
                requireVersionOfAlias(region, fn, functionVersion);
                validateWeightedVersions(region, fn, functionVersion, routingConfig);
            }
            alias.setName(aliasName);
            alias.setFunctionName(functionName);
            alias.setFunctionVersion(functionVersion != null ? functionVersion : "$LATEST");
            alias.setDescription(description);
            alias.setRoutingConfig(routingConfig == null || routingConfig.isEmpty() ? null : routingConfig);
            alias.setAliasArn(fn.getFunctionArn() + ":" + aliasName);
            long now = System.currentTimeMillis() / 1000L;
            alias.setCreatedDate(now);
            alias.setLastModifiedDate(now);
            alias.setRevisionId(UUID.randomUUID().toString());
            if (aliasStore != null) aliasStore.save(region, alias);
        }
        LOG.infov("Created alias {0} for function {1} in {2}", aliasName, functionName, region);
        aliasDeployed(region, alias);
        return alias;
    }

    private void aliasDeployed(String region, LambdaAlias alias) {
        functionStore.get(region, alias.getFunctionName(), alias.getFunctionVersion())
                .ifPresent(version -> warmPool.deployed(version, alias.getName()));
    }

    public LambdaAlias getAlias(String region, String functionName, String aliasName) {
        if (aliasStore == null) {
            throw new AwsException("ResourceNotFoundException", "Alias not found: " + aliasName, 404);
        }
        String canonical = canonicalFunctionName(region, functionName);
        return aliasStore.get(region, canonical, aliasName)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Alias not found: " + aliasName, 404));
    }

    public List<LambdaAlias> listAliases(String region, String functionName) {
        LambdaFunction fn = getFunction(region, functionName); // verify function exists
        if (aliasStore == null) return List.of();
        return aliasStore.list(region, fn.getFunctionName());
    }

    public LambdaAlias updateAlias(String region, String functionName, String aliasName,
                                   String functionVersion, String description,
                                   Map<String, Double> routingConfig) {
        return updateAlias(region, functionName, aliasName, functionVersion, description, routingConfig, null);
    }

    /** As the method above, only while {@code revisionId} is the alias's latest revision. */
    public LambdaAlias updateAlias(String region, String functionName, String aliasName,
                                   String functionVersion, String description,
                                   Map<String, Double> routingConfig, String revisionId) {
        return rewriteAlias(region, functionName, aliasName, functionVersion, description, (fn, alias) -> {
            requireRevision(revisionId, alias.getRevisionId(), "GetFunction/GetAlias");
            // An alias that is on a version that isn't there can be given its other members.
            if (functionVersion != null && !functionVersion.equals(alias.getFunctionVersion())) {
                requireVersionOfAlias(region, fn, functionVersion);
            }
            warmPool.validateProvisionedAliasUpdate(fn, aliasName, functionVersion);
            String version = functionVersion != null ? functionVersion : alias.getFunctionVersion();
            Map<String, Double> weights = routingConfig == null ? alias.getRoutingConfig()
                    : routingConfig.isEmpty() ? null : routingConfig;
            // An alias stored before this check keeps taking updates that leave its versions as they are.
            if (!Objects.equals(version, alias.getFunctionVersion())
                    || !Objects.equals(weights, alias.getRoutingConfig())) {
                validateWeightedVersions(region, fn, version, weights);
            }
            setAliasMembers(alias, functionVersion, description, routingConfig);
        });
    }

    /** Puts an alias a stack has changed back, as {@link #recreateAlias} creates one. */
    public LambdaAlias restoreAlias(String region, String functionName, String aliasName,
                                    String functionVersion, String description,
                                    Map<String, Double> routingConfig) {
        return rewriteAlias(region, functionName, aliasName, functionVersion, description,
                (fn, alias) -> {
                    warmPool.validateProvisionedAliasUpdate(fn, aliasName, functionVersion);
                    setAliasMembers(alias, functionVersion, description, routingConfig);
                });
    }

    private static void setAliasMembers(LambdaAlias alias, String functionVersion, String description,
                                        Map<String, Double> routingConfig) {
        if (functionVersion != null) alias.setFunctionVersion(functionVersion);
        if (description != null) alias.setDescription(description);
        if (routingConfig != null) alias.setRoutingConfig(routingConfig.isEmpty() ? null : routingConfig);
    }

    /** Refuses a published version the function doesn't have: the alias would lead nowhere. */
    private void requireVersionOfAlias(String region, LambdaFunction fn, String version) {
        if (version != null && !version.startsWith("$LATEST")
                && functionStore.get(region, fn.getFunctionName(), version).isEmpty()) {
            throw new AwsException("ResourceNotFoundException",
                    "Function not found: " + fn.getFunctionArn() + ":" + version, 404);
        }
    }

    /**
     * Refuses the versions of a weighted alias that Lambda does not let it join: "Both versions must have the same
     * execution role", "the same dead-letter queue configuration, or no dead-letter queue configuration", and "Both
     * versions must be published. The alias cannot point to $LATEST." The weights name one version, and not the
     * alias's own. An alias without weights points where it likes.
     */
    private void validateWeightedVersions(String region, LambdaFunction fn, String functionVersion,
                                          Map<String, Double> weights) {
        if (weights == null || weights.isEmpty()) {
            return;
        }
        if (!weights.keySet().stream().allMatch(version -> ADDITIONAL_VERSION.matcher(version).matches())) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.Violations.QUOTED.mapKeys(
                    "routingConfig.additionalVersionWeights", weights.toString(),
                    SmithyValidationErrors.constraintSet(1, 1024, ADDITIONAL_VERSION.pattern(), null)));
        }
        if (weights.size() > 1) {
            throw new AwsException("InvalidParameterValueException",
                    "Number of items in AdditionalVersionWeights cannot be greater than 1", 400);
        }
        if (functionVersion == null || functionVersion.startsWith("$LATEST")) {
            throw new AwsException("InvalidParameterValueException",
                    "$LATEST is not supported for an alias pointing to more than 1 version", 400);
        }
        String additional = weights.keySet().iterator().next();
        if (additional.equals(functionVersion)) {
            throw new AwsException("InvalidParameterValueException", "Invalid function version " + additional
                    + ". Function version " + additional + " is already included in routing configuration.", 400);
        }
        LambdaFunction primary = publishedVersion(region, fn, functionVersion);
        LambdaFunction weighted = publishedVersion(region, fn, additional);
        if (!Objects.equals(primary.getRole(), weighted.getRole())) {
            throw new AwsException("InvalidParameterValueException",
                    "Specified versions must be associated with the same execution role", 400);
        }
        if (!Objects.equals(nonBlank(primary.getDeadLetterTargetArn()), nonBlank(weighted.getDeadLetterTargetArn()))) {
            throw new AwsException("InvalidParameterValueException",
                    "Specified versions must be configured with the same DLQ target", 400);
        }
    }

    private LambdaFunction publishedVersion(String region, LambdaFunction fn, String version) {
        String arn = LambdaArnUtils.unqualifiedArn(fn.getFunctionArn()) + ":" + version;
        return functionStore.get(region, fn.getFunctionName(), version)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Function not found: " + arn, 404));
    }

    /**
     * Writes the alias description exactly as given, null included, which {@link #updateAlias} reads
     * as "keep". Only a CloudFormation update that drops the description calls it.
     */
    public LambdaAlias replaceAliasDescription(String region, String functionName, String aliasName,
                                               String description) {
        return rewriteAlias(region, functionName, aliasName, null, description,
                (fn, alias) -> alias.setDescription(description));
    }

    /** Validates the alias members, then under the function's lock applies {@code change} to the stored alias and saves it. */
    private LambdaAlias rewriteAlias(String region, String functionName, String aliasName,
                                     String functionVersion, String description,
                                     BiConsumer<LambdaFunction, LambdaAlias> change) {
        validateAliasName(aliasName);
        validateAliasMembers(functionVersion, description);
        LambdaFunction fn = getFunction(region, functionName);
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            LambdaAlias alias = getAlias(region, functionName, aliasName);
            change.accept(fn, alias);
            alias.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            alias.setRevisionId(UUID.randomUUID().toString());
            if (aliasStore != null) aliasStore.save(region, alias);
            warmPool.provisionedAliasUpdated();
            if (functionVersion != null) {
                aliasDeployed(region, alias);
            }
            return alias;
        }
    }

    /** FunctionUrlQualifier in botocore: 1-128 characters, not all digits. */
    private static void validateFunctionUrlQualifier(String qualifier) {
        validateNonEmpty(qualifier, "qualifier", false);
        validatePattern(qualifier, "qualifier", FUNCTION_URL_QUALIFIER_PATTERN);
    }

    /** Alias shape in botocore: 1-128 characters matching {@link #ALIAS_NAME_PATTERN}. */
    private static void validateAliasName(String aliasName) {
        validateNonEmpty(aliasName, "name", true);
        validateMaxLength(aliasName, "name", 128);
        validatePattern(aliasName, "name", ALIAS_NAME_PATTERN);
    }

    /** Invoke's Qualifier, when supplied: 1-128 characters matching {@link #QUALIFIER}. */
    private static void validateInvokeQualifier(String qualifier) {
        List<String> violations = invokeQualifierViolations(qualifier);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    /** Refuses what Invoke or InvokeWithResponseStream got outside AWS's model, every violation in one answer. */
    static void validateInvokeArguments(String logType, String invocationType, String qualifier, String tenantId) {
        List<String> violations = new ArrayList<>();
        addEnumViolation(violations, logType, "logType", INVOKE_LOG_TYPES);
        addEnumViolation(violations, invocationType, "invocationType", INVOKE_INVOCATION_TYPES);
        violations.addAll(invokeQualifierViolations(qualifier));
        violations.addAll(LambdaTenancy.violations(tenantId));
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static void addEnumViolation(List<String> violations, String value, String field, List<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            violations.add(SmithyValidationErrors.notInEnum(value, field, allowed));
        }
    }

    /** The violations of Invoke's Qualifier as AWS lists them, the pattern before the length. */
    private static List<String> invokeQualifierViolations(String qualifier) {
        List<String> violations = new ArrayList<>();
        if (qualifier == null) {
            return violations;
        }
        if (!QUALIFIER.matcher(qualifier).matches()) {
            violations.add(SmithyValidationErrors.pattern("qualifier", qualifier, QUALIFIER.pattern()));
        }
        String length = SmithyValidationErrors.lengthOutOfRange("qualifier", qualifier, 1, 128);
        if (length != null) {
            violations.add(length);
        }
        return violations;
    }

    public void deleteAlias(String region, String functionName, String aliasName) {
        validatePattern(aliasName, "name", ALIAS_NAME_PATTERN);
        String canonical = canonicalFunctionName(region, functionName);
        LambdaFunction fn = getFunction(region, canonical);
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            getAlias(region, canonical, aliasName); // verify it exists
            warmPool.deleteQualifier(fn, aliasName);
            // The alias's policy goes with it: a recreated alias starts without one (measured on AWS: D1).
            synchronized (lockForPolicyMutation(fn.getFunctionArn())) {
                if (aliasStore != null) aliasStore.delete(region, canonical, aliasName);
                dropQualifierStatements(region, canonical, aliasName);
            }
            // Its asynchronous invoke settings go too, or an alias made later under the name would hold them.
            eventInvokeConfigs.remove(eventInvokeKey(region, fn.getFunctionArn(), aliasName));
        }
        LOG.infov("Deleted alias {0} for function {1}", aliasName, canonical);
    }

    /**
     * PutProvisionedConcurrencyConfig for a version or alias in the caller's account. A name ending in one that is not
     * the {@code qualifier}'s is refused, since the request was authorized for the one its name gives.
     */
    public ProvisionedConcurrencyPool.Status putProvisionedConcurrency(String region, String functionName,
                                                                       String qualifier, int executions) {
        return warmPool.putProvisioned(region, functionName, qualifier, executions,
                regionResolver.getAccountId());
    }

    /** GetProvisionedConcurrencyConfig for a version or alias in the caller's account. */
    public ProvisionedConcurrencyPool.Status getProvisionedConcurrency(String region, String functionName,
                                                                       String qualifier) {
        return warmPool.getProvisioned(region, functionName, qualifier,
                regionResolver.getAccountId());
    }

    /** DeleteProvisionedConcurrencyConfig for a version or alias in the caller's account. */
    public void deleteProvisionedConcurrency(String region, String functionName, String qualifier) {
        warmPool.deleteProvisioned(region, functionName, qualifier,
                regionResolver.getAccountId());
    }

    // ──────────────────────────── Function URL Config ────────────────────────────

    /** The partitions where AWS documents Lambda function URLs as not available. */
    private static final Set<String> FUNCTION_URL_UNAVAILABLE_PARTITIONS = Set.of("aws-us-gov", "aws-cn");

    /**
     * Function URLs are not available in AWS GovCloud (US) or in the China Regions: "AWS Lambda
     * Function URLs is not available"
     * (https://docs.aws.amazon.com/govcloud-us/latest/UserGuide/govcloud-lambda.html) and "Amazon
     * Lambda Function URLs is not available in the China Regions"
     * (https://docs.amazonaws.cn/en_us/aws/latest/userguide/lambda.html). No source shows AWS's
     * message for the refusal, so the wording is Floci's own.
     */
    private static void requireFunctionUrlsAvailable(String region) {
        AwsPartition partition = AwsPartitions.forRegionOrCommercial(region);
        if (FUNCTION_URL_UNAVAILABLE_PARTITIONS.contains(partition.id())) {
            throw new AwsException("InvalidParameterValueException",
                    "Function URLs are not available in partition " + partition.id() + ".", 400);
        }
    }

    public LambdaUrlConfig createFunctionUrlConfig(String region, String functionName, String qualifier, Map<String, Object> request) {
        requireFunctionUrlsAvailable(region);
        validateFunctionUrlQualifier(qualifier);
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, qualifier);
        functionName = ref.name();
        qualifier = ref.qualifier();
        String lockedName = functionName;
        String lockedQualifier = qualifier;
        return withFunctionWriteLock(region, lockedName,
                () -> createFunctionUrlConfigLocked(region, lockedName, lockedQualifier, request));
    }

    private LambdaUrlConfig createFunctionUrlConfigLocked(String region, String functionName, String qualifier,
                                                          Map<String, Object> request) {
        // AuthType is required, so a URL never takes an auth type its creator did not name, and an IAM condition on
        // lambda:FunctionUrlAuthType always sees the one the URL gets.
        Object authType = request.get("AuthType");
        if (authType == null) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("authType"));
        }
        validateEnum(authType, "authType", FUNCTION_URL_AUTH_TYPE_VALUES);
        Object invokeMode = request.get("InvokeMode");
        validateEnum(invokeMode, "invokeMode", INVOKE_MODE_VALUES);
        LambdaTenancy.requireNoTenants(getFunction(region, functionName), "A function URL");
        LambdaUrlConfig urlConfig = new LambdaUrlConfig();
        urlConfig.setAuthType((String) authType);
        if (invokeMode != null) {
            urlConfig.setInvokeMode((String) invokeMode);
        }

        String accountId = regionResolver.getAccountId();
        String urlId = UUID.nameUUIDFromBytes(
                        (accountId + region + functionName + (qualifier != null ? qualifier : "")).getBytes())
                .toString()
                .replace("-", "")
                .substring(0, 32);
        String baseHost = config.effectiveBaseUrl().replaceFirst("https?://", "");
        String url = String.format("http://%s.lambda-url.%s.%s/", urlId, region, baseHost);
        urlConfig.setFunctionUrl(url);

        String now = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC));
        urlConfig.setCreationTime(now);
        urlConfig.setLastModifiedTime(now);

        // Handle CORS
        @SuppressWarnings("unchecked")
        Map<String, Object> corsMap = (Map<String, Object>) request.get("Cors");
        if (corsMap != null) {
            LambdaUrlConfig.Cors cors = new LambdaUrlConfig.Cors();
            cors.setAllowCredentials(Boolean.TRUE.equals(corsMap.get("AllowCredentials")));
            cors.setAllowHeaders(toStringArray(corsMap.get("AllowHeaders")));
            cors.setAllowMethods(toStringArray(corsMap.get("AllowMethods")));
            cors.setAllowOrigins(toStringArray(corsMap.get("AllowOrigins")));
            cors.setExposeHeaders(toStringArray(corsMap.get("ExposeHeaders")));
            cors.setMaxAge(toInt(corsMap.get("MaxAge"), 0));
            urlConfig.setCors(cors);
        }

        if (qualifier != null && !qualifier.equals("$LATEST")) {
            LambdaAlias alias = getAlias(region, functionName, qualifier);
            if (alias.getUrlConfig() != null) {
                throw new AwsException("ResourceConflictException", "Function URL config already exists for alias: " + qualifier, 409);
            }
            urlConfig.setFunctionArn(alias.getAliasArn());
            alias.setUrlConfig(urlConfig);
            if (aliasStore != null) aliasStore.save(region, alias);
        } else {
            LambdaFunction fn = getFunction(region, functionName);
            if (fn.getUrlConfig() != null) {
                throw new AwsException("ResourceConflictException", "Function URL config already exists for function: " + functionName, 409);
            }
            urlConfig.setFunctionArn(fn.getFunctionArn());
            fn.setUrlConfig(urlConfig);
            functionStore.save(region, fn);
        }

        LOG.infov("Created Function URL for {0} (qualifier: {1}): {2}", functionName, qualifier, url);
        return urlConfig;
    }

    public PaginatedResult<LambdaUrlConfig> listFunctionUrlConfigs(
            String region, String functionName, String maxItems, String marker) {
        requireFunctionUrlsAvailable(region);
        Integer requested = LambdaPagination.requireMaxItems(maxItems, FUNCTION_URL_CONFIGS_PAGE_SIZE);

        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, null);
        validateFunctionUrlQualifier(ref.qualifier());
        if (AwsArnUtils.looksLikeArn(functionName)
                && AwsArnUtils.isForeignPartition(AwsArnUtils.parse(functionName),
                        regionResolver.partitionForRegion(region))) {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + functionName, 404);
        }
        String accountId = regionResolver.getAccountId();
        if (ref.account() != null && !accountId.equals(ref.account())) {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + functionName, 404);
        }
        LambdaFunction function = functionStore.get(region, ref.name())
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Function not found: " + functionName, 404));
        List<LambdaUrlConfig> urls = new ArrayList<>();
        if (function.getUrlConfig() != null) {
            urls.add(function.getUrlConfig());
        }
        if (aliasStore != null) {
            for (LambdaAlias alias : aliasStore.list(region, function.getFunctionName())) {
                if (alias.getUrlConfig() != null) {
                    urls.add(alias.getUrlConfig());
                }
            }
        }
        String scope = accountId + "\n" + region + "\n" + function.getFunctionName() + "\n";
        return LambdaPagination.paginate(urls, LambdaUrlConfig::getFunctionArn, requested,
                FUNCTION_URL_CONFIGS_PAGE_SIZE, marker, functionUrlMarkers, scope);
    }

    public LambdaUrlConfig getFunctionUrlConfig(String region, String functionName, String qualifier) {
        validateFunctionUrlQualifier(qualifier);
        return lookupFunctionUrlConfig(region, functionName, qualifier);
    }

    private LambdaUrlConfig lookupFunctionUrlConfig(String region, String functionName, String qualifier) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, qualifier);
        functionName = ref.name();
        qualifier = ref.qualifier();
        LambdaUrlConfig urlConfig;
        if (qualifier != null && !qualifier.equals("$LATEST")) {
            urlConfig = getAlias(region, functionName, qualifier).getUrlConfig();
        } else {
            urlConfig = getFunction(region, functionName).getUrlConfig();
        }

        if (urlConfig == null) {
            throw new AwsException("ResourceNotFoundException", "Function URL config not found", 404);
        }
        return urlConfig;
    }

    /**
     * The auth type of the URL of the function, or of its alias, of ARN {@code arn}, the one a request in the account
     * and Region the ARN names acts on. Empty for any other ARN, or where there is no such function, alias or URL.
     */
    public Optional<String> functionUrlAuthType(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] function = parsed.resource().split(":", -1);
        if (function.length < 2 || function.length > 3 || !LambdaResourceType.FUNCTION.stem().equals(function[0])) {
            return Optional.empty();
        }
        Optional<LambdaUrlConfig> url = function.length == 2 || "$LATEST".equals(function[2])
                ? functionStore.readForAccount(parsed.accountId(), parsed.region(), function[1], "$LATEST")
                        .map(LambdaFunction::getUrlConfig)
                : aliasStore == null ? Optional.empty()
                        : aliasStore.readForAccount(parsed.accountId(), parsed.region(), function[1], function[2])
                                .map(LambdaAlias::getUrlConfig);
        return url.map(LambdaUrlConfig::getAuthType);
    }

    public LambdaUrlConfig updateFunctionUrlConfig(String region, String functionName, String qualifier, Map<String, Object> request) {
        validateFunctionUrlQualifier(qualifier);
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, qualifier);
        functionName = ref.name();
        qualifier = ref.qualifier();
        String lockedName = functionName;
        String lockedQualifier = qualifier;
        return withFunctionWriteLock(region, lockedName,
                () -> updateFunctionUrlConfigLocked(region, lockedName, lockedQualifier, request));
    }

    private LambdaUrlConfig updateFunctionUrlConfigLocked(String region, String functionName, String qualifier,
                                                          Map<String, Object> request) {
        LambdaUrlConfig urlConfig = lookupFunctionUrlConfig(region, functionName, qualifier);

        // urlConfig is the live object nested in the stored function or alias, so both enums are
        // validated before either is applied: a rejected request must leave the config unchanged.
        // A null AuthType is an absent one, which keeps the URL's auth type: no update leaves a URL without one.
        Object authType = request.get("AuthType");
        Object invokeMode = request.get("InvokeMode");
        if (authType != null) {
            validateEnum(authType, "authType", FUNCTION_URL_AUTH_TYPE_VALUES);
        }
        if (request.containsKey("InvokeMode")) {
            validateEnum(invokeMode, "invokeMode", INVOKE_MODE_VALUES);
        }
        if (authType != null) {
            urlConfig.setAuthType((String) authType);
        }
        if (request.containsKey("InvokeMode")) {
            urlConfig.setInvokeMode((String) invokeMode);
        }

        String now = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC));
        urlConfig.setLastModifiedTime(now);

        // Update CORS
        if (request.containsKey("Cors")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> corsMap = (Map<String, Object>) request.get("Cors");
            if (corsMap != null) {
                LambdaUrlConfig.Cors cors = urlConfig.getCors();
                if (cors == null) cors = new LambdaUrlConfig.Cors();
                cors.setAllowCredentials(Boolean.TRUE.equals(corsMap.get("AllowCredentials")));
                cors.setAllowHeaders(toStringArray(corsMap.get("AllowHeaders")));
                cors.setAllowMethods(toStringArray(corsMap.get("AllowMethods")));
                cors.setAllowOrigins(toStringArray(corsMap.get("AllowOrigins")));
                cors.setExposeHeaders(toStringArray(corsMap.get("ExposeHeaders")));
                // A URL that had no CORS settings has no MaxAge yet; its create starts from 0, too.
                cors.setMaxAge(toInt(corsMap.get("MaxAge"), cors.getMaxAge() == null ? 0 : cors.getMaxAge()));
                urlConfig.setCors(cors);
            } else {
                urlConfig.setCors(null);
            }
        }

        if (qualifier != null && !qualifier.equals("$LATEST")) {
            LambdaAlias alias = getAlias(region, functionName, qualifier);
            aliasStore.save(region, alias);
        } else {
            LambdaFunction fn = getFunction(region, functionName);
            functionStore.save(region, fn);
        }

        return urlConfig;
    }

    /** Gives the URL of the function or alias of ARN {@code arn} the settings it had {@code before} an update. */
    public void restoreFunctionUrlConfig(String region, String arn, LambdaUrlConfig before) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, arn, null);
        withFunctionWriteLock(region, ref.name(), () -> {
            LambdaUrlConfig url = lookupFunctionUrlConfig(region, ref.name(), ref.qualifier());
            url.setAuthType(before.getAuthType());
            url.setInvokeMode(before.getInvokeMode());
            url.setCors(before.getCors());
            url.setLastModifiedTime(DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
            if (ref.qualifier() != null && !"$LATEST".equals(ref.qualifier())) {
                aliasStore.save(region, getAlias(region, ref.name(), ref.qualifier()));
            } else {
                functionStore.save(region, getFunction(region, ref.name()));
            }
            return null;
        });
    }

    public void deleteFunctionUrlConfig(String region, String functionName, String qualifier) {
        validateFunctionUrlQualifier(qualifier);
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, qualifier);
        functionName = ref.name();
        qualifier = ref.qualifier();
        String lockedName = functionName;
        String lockedQualifier = qualifier;
        withFunctionWriteLock(region, lockedName, () -> {
            deleteFunctionUrlConfigLocked(region, lockedName, lockedQualifier);
            return null;
        });
    }

    private void deleteFunctionUrlConfigLocked(String region, String functionName, String qualifier) {
        if (qualifier != null && !qualifier.equals("$LATEST")) {
            LambdaAlias alias = getAlias(region, functionName, qualifier);
            if (alias.getUrlConfig() == null) {
                throw new AwsException("ResourceNotFoundException", "Function URL config not found", 404);
            }
            alias.setUrlConfig(null);
            aliasStore.save(region, alias);
        } else {
            LambdaFunction fn = getFunction(region, functionName);
            if (fn.getUrlConfig() == null) {
                throw new AwsException("ResourceNotFoundException", "Function URL config not found", 404);
            }
            fn.setUrlConfig(null);
            functionStore.save(region, fn);
        }
    }

    public LambdaFunction putFunctionConcurrency(String region, String functionName, Integer reservedConcurrentExecutions) {
        if (reservedConcurrentExecutions == null || reservedConcurrentExecutions < 0) {
            throw new AwsException("InvalidParameterValueException",
                    "ReservedConcurrentExecutions must be a non-negative integer", 400);
        }
        LambdaFunction fn = getFunction(region, functionName);
        String arn = fn.getFunctionArn();
        // Serialize limiter update + store save for this function so that two
        // concurrent Puts cannot leave the limiter and persisted state out of
        // sync, regardless of which call acquires the reservedLock first.
        synchronized (lockForConcurrencyOp(arn)) {
            warmPool.validateProvisionedReservation(fn, reservedConcurrentExecutions);
            Integer previousFunctionReserved = fn.getReservedConcurrentExecutions();
            Integer previousReserved = null;
            boolean limiterUpdated = false;
            if (concurrencyLimiter != null) {
                previousReserved = concurrencyLimiter.validateAndSetReserved(
                        arn, reservedConcurrentExecutions);
                limiterUpdated = true;
            }
            fn.setReservedConcurrentExecutions(reservedConcurrentExecutions);
            try {
                functionStore.save(region, fn);
            } catch (RuntimeException e) {
                fn.setReservedConcurrentExecutions(previousFunctionReserved);
                if (limiterUpdated) {
                    concurrencyLimiter.rollbackReservedIfExpected(
                            arn, reservedConcurrentExecutions, previousReserved);
                }
                throw e;
            }
        }
        return fn;
    }

    public Integer getFunctionConcurrency(String region, String functionName) {
        LambdaFunction fn = getFunction(region, functionName);
        return fn.getReservedConcurrentExecutions();
    }

    /**
     * Stores the runtime update mode of {@code $LATEST} or of the published version {@code qualifier} names.
     * Only {@code Manual} keeps a runtime version: AWS answers a null {@code RuntimeVersionArn} in the other
     * modes. The record is read again under the function's lock, so a save cannot bring back a function or
     * version that a concurrent DeleteFunction removed.
     */
    public LambdaFunction putRuntimeManagementConfig(String region, String functionName, String qualifier,
                                                     String updateRuntimeOn, String runtimeVersionArn) {
        validateRuntimeManagementConfig(updateRuntimeOn, runtimeVersionArn);
        LambdaFunction latest = getFunctionForCodeSigningConfig(region, functionName);
        synchronized (lockForConcurrencyOp(latest.getFunctionArn())) {
            LambdaFunction target = runtimeManagementTarget(region, functionName, qualifier);
            target.setUpdateRuntimeOn(updateRuntimeOn);
            target.setRuntimeVersionArn(UPDATE_RUNTIME_ON_MANUAL.equals(updateRuntimeOn) ? runtimeVersionArn : null);
            functionStore.save(region, target);
            return target;
        }
    }

    /** The function or version whose runtime update mode GetRuntimeManagementConfig reports. */
    public LambdaFunction getRuntimeManagementConfig(String region, String functionName, String qualifier) {
        return runtimeManagementTarget(region, functionName, qualifier);
    }

    private LambdaFunction runtimeManagementTarget(String region, String functionName, String qualifier) {
        LambdaFunction latest = getFunctionForCodeSigningConfig(region, functionName);
        String effective = LambdaArnUtils.effectiveQualifier(
                LambdaArnUtils.resolveNamespacedFunctionName(functionName).qualifier(), qualifier);
        if (effective == null || "$LATEST".equals(effective)) {
            return latest;
        }
        return targetResolver.resolveReadTarget(region, latest.getFunctionName(), effective);
    }

    public static void validateRuntimeManagementConfig(String updateRuntimeOn, String runtimeVersionArn) {
        requireEnumMember(updateRuntimeOn, "updateRuntimeOn", UPDATE_RUNTIME_ON_VALUES);
        if (runtimeVersionArn != null) {
            if (runtimeVersionArn.length() < RUNTIME_VERSION_ARN_MIN_LENGTH
                    || runtimeVersionArn.length() > RUNTIME_VERSION_ARN_MAX_LENGTH) {
                throw SmithyValidationErrors.validationException(SmithyValidationErrors.lengthOutOfRange(
                        "runtimeVersionArn", runtimeVersionArn,
                        RUNTIME_VERSION_ARN_MIN_LENGTH, RUNTIME_VERSION_ARN_MAX_LENGTH));
            }
            if (!RUNTIME_VERSION_ARN.matcher(runtimeVersionArn).matches()) {
                throw SmithyValidationErrors.validationException(SmithyValidationErrors.pattern(
                        "runtimeVersionArn", runtimeVersionArn, RUNTIME_VERSION_ARN_PATTERN));
            }
        }
        if (UPDATE_RUNTIME_ON_MANUAL.equals(updateRuntimeOn) && runtimeVersionArn == null) {
            throw new AwsException("InvalidParameterValueException",
                    "Missing runtime version ARN. A runtime version ARN is required when UpdateRuntimeVersionOn=Manual. "
                            + "Provide a valid runtime version ARN and retry the request.", 400);
        }
    }

    /**
     * Aggregates the caller's stored {@code $LATEST} functions in a region: code-size usage,
     * function count, and the unreserved share of the configured concurrency limit.
     */
    public AccountSettings getAccountSettings(String region) {
        List<LambdaFunction> functions = functionStore.list(region);
        long totalCodeSize = 0;
        long reserved = 0;
        for (LambdaFunction fn : functions) {
            totalCodeSize += fn.getCodeSizeBytes();
            if (fn.getReservedConcurrentExecutions() != null) {
                reserved += fn.getReservedConcurrentExecutions();
            }
        }
        int concurrencyLimit = config != null
                ? config.services().lambda().regionConcurrencyLimit()
                : 1000;
        long unreserved = concurrencyLimiter == null ? Math.max(0, concurrencyLimit - reserved)
                : concurrencyLimiter.unreservedCapacity(regionResolver.getAccountId(), region);
        return new AccountSettings(totalCodeSize, functions.size(), concurrencyLimit, unreserved);
    }

    public record AccountSettings(long totalCodeSize, int functionCount,
                                  int concurrentExecutions, long unreservedConcurrentExecutions) {
    }

    public void deleteFunctionConcurrency(String region, String functionName) {
        LambdaFunction fn = getFunction(region, functionName);
        String arn = fn.getFunctionArn();
        synchronized (lockForConcurrencyOp(arn)) {
            Integer previousFunctionReserved = fn.getReservedConcurrentExecutions();
            Integer previousReserved = null;
            boolean limiterCleared = false;
            if (concurrencyLimiter != null) {
                previousReserved = concurrencyLimiter.clearReserved(arn);
                limiterCleared = true;
            }
            fn.setReservedConcurrentExecutions(null);
            try {
                functionStore.save(region, fn);
            } catch (RuntimeException e) {
                fn.setReservedConcurrentExecutions(previousFunctionReserved);
                if (limiterCleared && previousReserved != null) {
                    concurrencyLimiter.rollbackReservedIfExpected(
                            arn, null, previousReserved);
                }
                throw e;
            }
        }
    }

    /** Package-private (not private) so tests can hold this lock to prove a critical section waits for it. */
    Object lockForConcurrencyOp(String functionArn) {
        return functionStore.lockForConcurrencyOp(functionArn);
    }

    /** Package-private so tests can hold this lock halfway through an update. */
    Object lockForImageUriPair(String functionArn) {
        return functionStore.lockForImageUriPair(functionArn);
    }

    LambdaFunctionStore.DeployedImage deployedImage(LambdaFunction function) {
        return functionStore.deployedImage(function);
    }

    public LambdaFunction getFunctionByUrlId(String urlId) {
        return functionStore.getByUrlId(urlId)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Function not found for URL ID: " + urlId, 404));
    }

    public Object getTargetByUrlId(String urlId) {
        Optional<LambdaFunction> fn = functionStore.getByUrlId(urlId);
        if (fn.isPresent()) {
            return fn.get();
        }
        if (aliasStore != null) {
            Optional<LambdaAlias> alias = aliasStore.getByUrlId(urlId);
            if (alias.isPresent()) {
                return alias.get();
            }
        }
        throw new AwsException("ResourceNotFoundException", "No Lambda found for URL ID: " + urlId, 404);
    }

    private String[] toStringArray(Object obj) {
        if (obj instanceof List<?> list) {
            return list.stream().map(Object::toString).toArray(String[]::new);
        }
        return null;
    }

    /** Per-region bucket that mirrors AWS's Lambda code bucket naming. */
    public static String tasksBucketName(String region) {
        String r = (region == null || region.isBlank()) ? "us-east-1" : region; // partition-literal: static helper; every caller passes the function's own region
        return "awslambda-" + r + "-tasks";
    }

    /**
     * The account that owns a function, for keying account-scoped state (its S3 code key,
     * its on-disk extraction directory, its PublishVersion counter). All three must agree,
     * so they all derive the account here.
     */
    static String ownerAccount(LambdaFunction fn) {
        return fn.getAccountId() != null ? fn.getAccountId() : "000000000000";
    }

    /** Stable, account-scoped S3 key for a function's current deployment package. */
    public static String codeObjectKey(LambdaFunction fn) {
        return "snapshots/" + ownerAccount(fn) + "/" + fn.getFunctionName();
    }

    /** Stable, account-scoped S3 key for a published layer version's archive. */
    public static String layerObjectKey(String accountId, String layerName, long version) {
        String account = accountId != null ? accountId : "000000000000";
        return "layers/" + account + "/" + layerName + "/" + version;
    }

    /** Percent-encodes each path segment of a bucket path or object key for use in a URL. */
    public static String encodeObjectPath(String path) {
        StringBuilder encoded = new StringBuilder();
        for (String segment : path.split("/", -1)) {
            if (!encoded.isEmpty()) {
                encoded.append('/');
            }
            encoded.append(URLEncoder.encode(segment, StandardCharsets.UTF_8)
                    .replace("+", "%20"));
        }
        return encoded.toString();
    }

    // An upload over the limit is refused from its Base64 length, before it is decoded, so it takes no more memory
    // than it came in.
    private void extractZipCode(LambdaFunction fn, String zipFileBase64, String region) {
        requireDirectUploadSize(zipFileBase64);
        byte[] zipBytes = Base64.getDecoder().decode(zipFileBase64);
        if (zipBytes.length > ZipExtractor.DIRECT_UPLOAD_MAX_COMPRESSED_BYTES) {
            throw tooLargeUpload();
        }
        extractZipCodePackage(fn, DeploymentPackage.of(zipBytes), region);
    }

    // The bytes Base64 text decodes to: three for every four characters, its padding, which may be left out, aside.
    static long decodedLength(String base64) {
        int padding = base64.endsWith("==") ? 2 : base64.endsWith("=") ? 1 : 0;
        return (long) (base64.length() - padding) * 3 / 4;
    }

    /** Refuses inline code whose Base64 text decodes to more than a direct upload may hold, before decoding it. */
    private static void requireDirectUploadSize(String zipFileBase64) {
        if (decodedLength(zipFileBase64) > ZipExtractor.DIRECT_UPLOAD_MAX_COMPRESSED_BYTES) {
            throw tooLargeUpload();
        }
    }

    private static AwsException tooLargeUpload() {
        return new AwsException("RequestEntityTooLargeException", "Request must be smaller than 52428800 bytes.",
                413);
    }

    private void extractZipCodePackage(LambdaFunction fn, DeploymentPackage zip, String region) {
        // Closed before the function's lock is taken: other functions may wait for this package with theirs held.
        try (zip) {
            SharedPackages.Destination destination = destination(fn, region);
            zip.deployTo(codeStore, destination.codePath(), zipExtractor, configuredZipMaxEntries(),
                    () -> storeDeploymentPackage(fn, zip, region));
            sharedPackages.installed(zip, destination);
        } catch (IOException e) {
            throw new AwsException("InvalidParameterValueException",
                    "Failed to extract deployment package: " + e.getMessage(), 400);
        }
        // Publish the new code identity under the same per-function lock publishVersion holds.
        // PublishVersion's CodeSha256 precondition is a check-then-act: it compares the hash and
        // then snapshots the code. Mutating these fields without the lock lets an overlapping
        // deploy move $LATEST between those two steps, so a version would carry code whose hash
        // the caller never authorised even though the check passed. UpdateFunctionCode and reactive
        // sync hold this monitor across extraction; a new function is saved after extraction.
        String newSha256 = zip.sha256();
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            fn.setCodeLocalPath(destination(fn, region).codePath().toAbsolutePath().normalize().toString());
            fn.setHotReloadHostPath(null);
            fn.setCodeSizeBytes(zip.size());
            if (newSha256 != null) {
                fn.setCodeSha256(newSha256);
            }
        }

        // Reclaim a directory left behind by a function created before account-scoping;
        // the code path above is already the new location, so this is a no-op once migrated.
        // Locked against publishVersion (see its own comment) so a version cannot be
        // persisted, referencing this legacy path, in the window between the check below
        // and the actual delete.
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            reclaimLegacyCodeDirectoryIfUnused(fn.getFunctionName());
        }
    }

    private SharedPackages.Destination destination(LambdaFunction fn, String region) {
        return new SharedPackages.Destination(codeStore.getCodePath(ownerAccount(fn), region, fn.getFunctionName()),
                tasksBucketName(region), codeObjectKey(fn));
    }

    private int configuredZipMaxEntries() {
        if (config == null || config.services() == null || config.services().lambda() == null) {
            return ZipExtractor.DEFAULT_MAX_ENTRIES;
        }
        int configured = config.services().lambda().zipMaxEntries();
        if (configured < 1) {
            LOG.warnv("Ignoring invalid Lambda ZIP entry limit {0}; using {1}",
                    configured, ZipExtractor.DEFAULT_MAX_ENTRIES);
            return ZipExtractor.DEFAULT_MAX_ENTRIES;
        }
        return configured;
    }

    private void storeDeploymentPackage(LambdaFunction fn, DeploymentPackage zip, String region) {
        // As the function's account, whose tasks bucket GetFunction reads: a reactive sync runs as the owner of the bucket
        // the package comes from, which can be another account.
        boolean stored = RequestScopes.callInAccount(ownerAccount(fn), region, () -> putTasksObjectQuietly(
                s3Service, region, codeObjectKey(fn), zip, "deployment package for " + fn.getFunctionName()));
        if (!stored && requiresStoredTasksObject(config)) {
            throw new AwsException("ServiceException",
                    "Could not store the deployment package for '" + fn.getFunctionName()
                            + "' in Floci's S3, which the kubernetes Lambda executor needs to "
                            + "launch pods. The function was not deployed.", 500);
        }
    }

    /**
     * Best-effort put into the per-region tasks bucket, shared by function-code and
     * layer-archive storage. Returns whether the object was stored so a caller whose
     * executor depends on it can fail loudly instead of silently succeeding.
     */
    static boolean putTasksObjectQuietly(S3Service s3Service, String region, String key,
                                         DeploymentPackage zip, String what) {
        if (s3Service == null) {
            return false;
        }
        String bucket = tasksBucketName(region);
        try {
            try {
                s3Service.createServiceOwnedBucket(bucket, region);
            } catch (AwsException e) {
                if (!"BucketAlreadyOwnedByYou".equals(e.getErrorCode())) {
                    throw e;
                }
            }
            zip.putObject(s3Service, bucket, key, "application/zip");
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not store {0}: {1}", what, e.getMessage());
            return false;
        }
    }

    /**
     * Whether the tasks-bucket copy is load-bearing for the active executor. The
     * kubernetes executor's pods download code and layers from it, so a store failure
     * must fail the deploy rather than surface later as broken cold starts.
     */
    static boolean requiresStoredTasksObject(EmulatorConfig config) {
        return config != null
                && "kubernetes".equalsIgnoreCase(config.services().lambda().executor().trim());
    }

    private void extractZipCodeFromS3(LambdaFunction fn, String s3Bucket, String s3Key, String s3ObjectVersion,
                                      String region, LambdaPackageAccess.Reads reads) {
        extractZipCodePackage(fn, readCode(reads, s3Bucket, s3Key, s3ObjectVersion, region,
                object -> open(fn, object, region, null)), region);
        // The reactive sync follows each upload to the key, which leaves the version a function names as it is. It reads
        // the bucket in the account whose caller was checked for it.
        boolean followed = s3ObjectVersion == null;
        fn.setS3Bucket(followed ? s3Bucket : null);
        fn.setS3Key(followed ? s3Key : null);
        fn.setS3BucketAccountId(followed && !reads.account().equals(ownerAccount(fn)) ? reads.account() : null);
    }

    /** Reads the code a request names in S3 for its caller, refusing what the caller or nobody can read. */
    private static <T> T readCode(LambdaPackageAccess.Reads reads, String s3Bucket, String s3Key,
                                  String s3ObjectVersion, String region, LambdaPackageAccess.Reader<T> reader) {
        if (reads == null) {
            throw new AwsException("ServiceUnavailableException", "S3 service not available", 503);
        }
        return reads.read("code", s3Bucket, s3Key, s3ObjectVersion, region, reader);
    }

    /**
     * A link to the files that functions with the same package have, or the ZIP, staged beside the function's code. Null
     * when it is the package with the SHA-256 {@code had}, which the function keeps.
     */
    private DeploymentPackage open(LambdaFunction fn, S3Service.ObjectRead object, String region, String had)
            throws IOException {
        DeploymentPackage opened = null;
        try (object) {
            SharedPackages.Destination destination = destination(fn, region);
            opened = sharedPackages.open(SharedPackages.Source.of(ownerAccount(fn), object.object()), destination, had,
                    () -> DeploymentPackage.read(object, destination.codePath().getParent()));
            return opened;
        } catch (IOException | RuntimeException e) {
            // Closing the object failed: other functions may wait for the package nobody gets.
            if (opened != null) {
                opened.close();
            }
            throw e;
        }
    }

    /**
     * The checks {@code UpdateFunctionCode} makes on the code it names before unpacking it: an inline ZIP's size,
     * a hot-reload path, and an S3 object that can be read.
     */
    private void checkCodeSource(String zipFileBase64, String s3Bucket, String s3Key, String s3ObjectVersion,
                                 String region, LambdaPackageAccess.Reads reads) {
        if (zipFileBase64 != null) {
            requireDirectUploadSize(zipFileBase64);
        }
        if (s3Bucket == null || s3Key == null) {
            return;
        }
        if ("hot-reload".equals(s3Bucket)) {
            HotReloadPathPolicy.dockerHostPath(config, s3Key);
            return;
        }
        readCode(reads, s3Bucket, s3Key, s3ObjectVersion, region, object -> {
            object.close();
            return null;
        });
    }

    private void applyHotReload(LambdaFunction fn, String hostPath) {
        String resolvedHostPath = HotReloadPathPolicy.dockerHostPath(config, hostPath);
        fn.setHotReloadHostPath(resolvedHostPath);
        fn.setCodeLocalPath(null);
        fn.setS3Bucket(null);
        fn.setS3Key(null);
        fn.setS3BucketAccountId(null);
        fn.setCodeSizeBytes(0);
        fn.setCodeSha256("");
        LOG.infov("Hot-reload configured for function {0}: bind-mounting {1}", fn.getFunctionName(), resolvedHostPath);
    }

    // ──────────────────────────── Permissions (Policy) ────────────────────────────

    /**
     * The ARN a resource-policy statement is scoped to: the bare function ARN, or
     * {@code <functionArn>:<qualifier>} for an alias/version-scoped permission.
     *
     * <p>AWS keeps a SEPARATE resource policy per qualifier, so the qualifier is part of a
     * statement's identity — the same {@code StatementId} may exist on the function and on
     * each alias. We derive that identity from the statement's own {@code Resource} rather
     * than storing a parallel field, which keeps already-persisted (always unqualified)
     * statements readable as the function's own policy (#2124).
     */
    private static String policyResourceArn(LambdaFunction fn, String qualifier) {
        return qualifier == null ? fn.getFunctionArn() : fn.getFunctionArn() + ":" + qualifier;
    }

    /**
     * Whether a statement belongs to the policy of {@code fn} or one of its qualifiers: its
     * {@code Resource}, alone or every entry of a list, names exactly that target. A wildcard such as
     * {@code *} or {@code <functionArn>:*} belongs to no policy: Floci's IAM evaluation would match it against
     * every alias and version too, while on AWS each target has its own policy (aws-emulator-evaluation-suite
     * {@code check_invoke_unqualified_under_an_alias_only_resource_policy_denied}).
     */
    private static boolean scopedTo(Map<String, Object> statement, LambdaFunction fn, String qualifier) {
        String targetArn = policyResourceArn(fn, qualifier);
        Object resource = statement.get("Resource");
        if (resource instanceof List<?> values) {
            return !values.isEmpty() && values.stream().allMatch(targetArn::equals);
        }
        return targetArn.equals(resource);
    }

    public Map<String, Object> addPermission(String region, String functionName, String qualifier, Map<String, Object> request) {
        validatePermissionConditions(request);
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, qualifier);
        LambdaFunction observed = getFunction(region, ref.name());
        return withPolicyWriteLocks(observed.getFunctionArn(), () -> {
            LambdaFunction fn = getFunction(region, ref.name());
            String resourceArn = policyResourceArn(fn, ref.qualifier());
            String statementId = (String) request.get("StatementId");
            if (statementId == null || statementId.isBlank()) {
                throw new AwsException("InvalidParameterValueException", "StatementId is required", 400);
            }
            requireRevision((String) request.get("RevisionId"), policyRevision(policyOf(fn, ref.qualifier())),
                    "GetPolicy");
            fn.getPolicies().stream()
                    .filter(s -> scopedTo(s, fn, ref.qualifier()))
                    .filter(s -> statementId.equals(s.get("Sid")))
                    .findFirst()
                    .ifPresent(s -> {
                        throw new AwsException("ResourceConflictException",
                                "The statement id (" + statementId + ") already exists. Please try again with a new Statement Id.", 409);
                    });

            String principal = (String) request.get("Principal");
            String action = (String) request.get("Action");

            Map<String, Object> statement = new LinkedHashMap<>();
            statement.put("Sid", statementId);
            statement.put("Effect", "Allow");
            statement.put("Principal", permissionPrincipal(principal, region));
            statement.put("Action", action);
            statement.put("Resource", resourceArn);
            Map<String, Object> condition = permissionCondition(request);
            if (!condition.isEmpty()) {
                statement.put("Condition", condition);
            }

            List<Map<String, Object>> next = new ArrayList<>(fn.getPolicies());
            next.add(statement);
            commitPolicies(region, fn, next, List.of(statement));
            LOG.infov("Added permission {0} to function {1}", statementId, functionName);
            return statement;
        });
    }

    /**
     * The model constraints on the AddPermission members that become conditions. A member the condition table names
     * that holds a value of another type than its own, a boolean for a flag and a string for the rest, is refused, so a
     * statement is never saved without the condition the caller asked for.
     */
    private static void validatePermissionConditions(Map<String, Object> request) {
        LambdaPermissionConditions.conditions().forEach((member, conditionOf) -> {
            Object value = request.get(member);
            if (value != null && !(conditionOf.flag() ? value instanceof Boolean : value instanceof String)) {
                throw new AwsException("InvalidParameterValueException",
                        member + " must be a " + (conditionOf.flag() ? "boolean" : "string"), 400);
            }
        });
        validatePattern(request.get("SourceAccount"), "sourceAccount", ACCOUNT_ID_PATTERN);
        validatePattern(request.get("PrincipalOrgID"), "principalOrgID", PRINCIPAL_ORG_ID_PATTERN);
        validateEnum(request.get("FunctionUrlAuthType"), "functionUrlAuthType", FUNCTION_URL_AUTH_TYPE_VALUES);
        validateMaxLength(request.get("EventSourceToken"), "eventSourceToken", MAX_EVENT_SOURCE_TOKEN_LENGTH);
        validatePattern(request.get("EventSourceToken"), "eventSourceToken", EVENT_SOURCE_TOKEN_PATTERN);
    }

    /**
     * The statement's Principal as AWS writes it: an ARN, or an account ID as that account's root
     * ARN, is an {@code AWS} principal, a domain-style name is a {@code Service}, and anything else
     * (such as {@code *}) is kept as given. ARNs are checked first because an IAM role, user or
     * session name may contain a dot.
     */
    private Object permissionPrincipal(String principal, String region) {
        if (principal == null) {
            return null;
        }
        if (AwsArnUtils.looksLikeArn(principal)) {
            return Map.of("AWS", principal);
        }
        if (ACCOUNT_ID_PATTERN.matcher(principal).matches()) {
            String partition = regionResolver.partitionForRegion(region);
            return Map.of("AWS", AwsArnUtils.Arn.global(partition, "iam", principal, IamResourceType.ROOT.prefix()).toString());
        }
        if (principal.contains(".")) {
            return Map.of("Service", principal);
        }
        return principal;
    }

    /**
     * The statement's Condition, in the layout AWS writes: each member a condition is known for, under its operator and
     * key as Lambda spells them ({@link LambdaPermissionConditions}). Empty when the request carries none of them.
     */
    private static Map<String, Object> permissionCondition(Map<String, Object> request) {
        Map<String, Map<String, Object>> written = new LinkedHashMap<>();
        LambdaPermissionConditions.conditions().forEach((member, conditionOf) -> {
            String value = conditionOf.value(request.get(member));
            if (value != null) {
                written.computeIfAbsent(conditionOf.operator(), operator -> new LinkedHashMap<>())
                        .put(conditionOf.key(), value);
            }
        });
        return new LinkedHashMap<>(written);
    }

    public Map<String, Object> getPolicy(String region, String functionName, String qualifier) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, qualifier);
        LambdaFunction observed = getFunction(region, ref.name());
        synchronized (lockForPolicyMutation(observed.getFunctionArn())) {
            // Read in place: the lookup above has migrated any legacy record, and a save here would take the function's
            // write lock while holding the policy lock, the order every writer avoids.
            LambdaFunction fn = functionStore.getReadOnlyForAccount(regionResolver.getAccountId(), region,
                            observed.getFunctionName(), "$LATEST")
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "Function not found: " + functionName, 404));
            List<Map<String, Object>> statements = policyOf(fn, ref.qualifier());
            if (statements.isEmpty()) {
                throw new AwsException("ResourceNotFoundException",
                        "The resource you requested does not exist.", 404);
            }
            Map<String, Object> policy = new LinkedHashMap<>();
            policy.put("Version", "2012-10-17");
            policy.put("Id", "default");
            policy.put("Statement", statements.stream().map(statement -> shownStatement(fn, statement)).toList());
            // Of the statements as they are stored: a role deleted since changes what is shown and nothing here.
            return Map.of("policy", policy, "revisionId", policyRevision(statements));
        }
    }

    /** The statements of the policy of {@code fn} or one of its qualifiers. Call it holding the policy lock. */
    private static List<Map<String, Object>> policyOf(LambdaFunction fn, String qualifier) {
        return fn.getPolicies().stream()
                .filter(statement -> scopedTo(statement, fn, qualifier))
                .<Map<String, Object>>map(LinkedHashMap::new)
                .toList();
    }

    /**
     * The revision of a policy, or null without one. It is made of the statements, so whoever changes them moves it,
     * and no change of the function's code, configuration or another qualifier's policy does.
     */
    private String policyRevision(List<Map<String, Object>> statements) {
        return statements.isEmpty() ? null : UUID.nameUUIDFromBytes(objectMapper.writer()
                .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(statements)).toString();
    }

    /**
     * Every statement in the resource-based policies of a function in {@code accountId}: the
     * function's own and those of each of its versions and aliases, which each statement's
     * {@code Resource} tells apart. Read under the lock the policy mutations hold, so a statement
     * being added or removed is seen whole or not at all. Empty when the function does not exist or
     * has no policy.
     */
    public List<Map<String, Object>> policyStatements(String accountId, String region, String functionName) {
        Optional<LambdaFunction> observed = functionStore.getForAccount(accountId, region, functionName);
        if (observed.isEmpty()) {
            return List.of();
        }
        synchronized (lockForPolicyMutation(observed.get().getFunctionArn())) {
            // Read in place, as getPolicy does: the lookup above has migrated any legacy record.
            return functionStore.getReadOnlyForAccount(accountId, region, functionName, "$LATEST")
                    .map(fn -> fn.getPolicies().stream()
                            .map(statement -> shownStatement(fn, statement))
                            .toList())
                    .orElse(List.of());
        }
    }

    /** Runtime-management authorization must not migrate the function before IAM can deny the request. */
    public List<Map<String, Object>> runtimeManagementPolicyStatements(
            String accountId, String region, String functionName) {
        Optional<LambdaFunction> observed = functionStore.getReadOnlyForAccount(accountId, region, functionName, "$LATEST");
        if (observed.isEmpty()) {
            return List.of();
        }
        synchronized (lockForPolicyMutation(observed.get().getFunctionArn())) {
            return functionStore.getReadOnlyForAccount(accountId, region, functionName, "$LATEST")
                    .map(fn -> fn.getPolicies().stream()
                            .map(statement -> shownStatement(fn, statement))
                            .toList())
                    .orElse(List.of());
        }
    }

    /**
     * Reads the function, version or alias a full ARN names, in the ARN's own account and Region,
     * where an invoke of that ARN runs it. {@link #getFunction(String, String)} reads a name in the
     * caller's account, which for another account's ARN is a different function or none.
     */
    public LambdaFunction getFunctionByArn(String functionArn) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionArn);
        if (ref.region() == null || ref.account() == null) {
            throw new AwsException("InvalidParameterValueException", "Not a function ARN: " + functionArn, 400);
        }
        return targetResolver.resolveReadTargetForAccount(ref.account(), ref.region(), ref.name(), ref.qualifier());
    }

    /**
     * Runs {@code call} on the function a request's {@code FunctionName} gives in the account that function is in:
     * one a full or partial ARN naming another account gives is acted on in that account, as its owner's own call
     * acts on it, so the caller reads or changes that function, its versions, aliases or configuration, and a
     * function missing there is not found, never the caller's function of that name. A name, or an ARN of the
     * caller's account, is the caller's as before. Which operations another account can be granted is the Lambda
     * guide's list of those supporting resource-based policies; the request's authorization, made before this, has
     * checked the function's policy beside the caller's.
     */
    public <T> T inNamedAccount(String region, String functionName, Supplier<T> call) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionName);
        LambdaArnUtils.enforceRegion(region, ref);
        return inAccount(ref.account(), region, call);
    }

    /** {@link #inNamedAccount} for a call that answers with nothing. */
    public void runInNamedAccount(String region, String functionName, Runnable call) {
        inNamedAccount(region, functionName, () -> {
            call.run();
            return null;
        });
    }

    /**
     * {@link #inNamedAccount} for a call of Lambda's own tag API, whose {@code Resource} is an ARN of a function or of
     * something else: only a function's is acted on in the account it names. The tagging API, whose calls name
     * resources of the caller's account, does not come through here.
     */
    public <T> T inTaggedFunctionsAccount(String resourceArn, Supplier<T> call) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException ignored) {
            // Not a well-formed ARN: the call itself reports the error.
            return call.get();
        }
        boolean function = "lambda".equals(arn.service()) && arn.resource().startsWith("function:");
        return function ? inAccount(arn.accountId(), arn.region(), call) : call.get();
    }

    private <T> T inAccount(String account, String region, Supplier<T> call) {
        if (account == null || account.isEmpty() || account.equals(regionResolver.getAccountId())) {
            return call.get();
        }
        return RequestScopes.callAs(account, region, call);
    }

    /**
     * Puts a previously captured policy statement back. Used to compensate when a replacement fails
     * after the original was removed: it takes the stored statement shape rather than an
     * AddPermission request, so what goes back is exactly what came out.
     *
     * <p>Scoped to the unqualified function, matching where the captured statement came from. A Sid
     * is unique only within one resource ARN, so matching on it alone would take out an
     * identically named statement on an alias or version and leave that one lost.
     */
    public void restorePermissionStatement(String region, String functionName, Map<String, Object> statement) {
        LambdaFunction observed = getFunction(region, functionName);
        runWithPolicyWriteLocks(observed.getFunctionArn(), () -> {
            LambdaFunction fn = getFunction(region, functionName);
            String statementId = (String) statement.get("Sid");
            List<Map<String, Object>> next = new ArrayList<>(fn.getPolicies());
            if (statementId != null) {
                next.removeIf(existing -> statementId.equals(existing.get("Sid")) && scopedTo(existing, fn, null));
            }
            next.add(statement);
            commitPolicies(region, fn, next, List.of(statement));
            LOG.infov("Restored permission {0} on function {1}", statementId, functionName);
        });
    }

    public void removePermission(String region, String functionName, String qualifier, String statementId) {
        removePermission(region, functionName, qualifier, statementId, null);
    }

    /** As the method above, only while {@code revisionId} is the policy's latest revision. */
    public void removePermission(String region, String functionName, String qualifier, String statementId,
                                 String revisionId) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, functionName, qualifier);
        LambdaFunction observed = getFunction(region, ref.name());
        runWithPolicyWriteLocks(observed.getFunctionArn(), () -> {
            LambdaFunction fn = getFunction(region, ref.name());
            List<Map<String, Object>> next = new ArrayList<>(fn.getPolicies());
            boolean removed = next.removeIf(statement -> statementId.equals(statement.get("Sid"))
                    && scopedTo(statement, fn, ref.qualifier()));
            if (!removed) {
                throw new AwsException("ResourceNotFoundException",
                        "Statement " + statementId + " not found in function " + functionName, 404);
            }
            requireRevision(revisionId, policyRevision(policyOf(fn, ref.qualifier())), "GetPolicy");
            commitPolicies(region, fn, next, List.of());
            LOG.infov("Removed permission {0} from function {1}", statementId, functionName);
        });
    }

    /**
     * Publishes {@code next} as the function's whole statement list and stores the function. The list is never changed
     * in place, and when the store refuses the write the list the store holds is put back, so the policy IAM evaluates
     * is always one the store accepted. Call it holding {@link #lockForPolicyMutation}, which every reader of the list
     * and every writer of it takes, so nothing reads or stores the new list while it is being committed. The statements
     * {@code written} among them get the unique ids of the principals they name, and the others keep theirs.
     */
    private void commitPolicies(String region, LambdaFunction fn, List<Map<String, Object>> next,
                                List<Map<String, Object>> written) {
        List<Map<String, Object>> previous = fn.getPolicies();
        Map<String, Map<String, String>> previousIds = fn.getPolicyPrincipalIds();
        Map<String, Map<String, String>> ids = new HashMap<>();
        for (Map<String, Object> statement : next) {
            Map<String, String> kept = written.contains(statement)
                    ? PolicyPrincipalIds.keptBy(iamService, documentOf(statement)) : principalIds(fn, statement);
            if (kept != null) {
                ids.computeIfAbsent(statementKey(statement), key -> new HashMap<>()).putAll(kept);
            }
        }
        fn.setPolicies(Collections.unmodifiableList(next));
        fn.setPolicyPrincipalIds(ids.isEmpty() ? null : ids);
        try {
            functionStore.save(region, fn);
        } catch (RuntimeException | Error failure) {
            fn.setPolicies(previous);
            fn.setPolicyPrincipalIds(previousIds);
            throw failure;
        }
    }

    @Inject
    void policyPrincipals(IamService iamService) {
        this.iamService = iamService;
    }

    /** What tells a statement from the others of its function: the function, version or alias it is of, and its Sid. */
    private static String statementKey(Map<String, Object> statement) {
        return statement.get("Resource") + " " + Objects.toString(statement.get("Sid"), "");
    }

    private static Map<String, String> principalIds(LambdaFunction fn, Map<String, Object> statement) {
        Map<String, Map<String, String>> ids = fn.getPolicyPrincipalIds();
        return ids == null ? null : ids.get(statementKey(statement));
    }

    private String documentOf(Map<String, Object> statement) {
        return objectMapper.writeValueAsString(Map.of("Statement", statement));
    }

    /** A copy of a stored statement as it is shown and evaluated ({@link PolicyPrincipalIds#shownBy}). */
    private Map<String, Object> shownStatement(LambdaFunction fn, Map<String, Object> statement) {
        Map<String, String> ids = principalIds(fn, statement);
        if (ids == null) {
            return new LinkedHashMap<>(statement);
        }
        String policy = documentOf(statement);
        String shown = PolicyPrincipalIds.shownBy(iamService, policy, ids);
        return shown.equals(policy) ? new LinkedHashMap<>(statement)
                : objectMapper.convertValue(objectMapper.readTree(shown).get("Statement"),
                        new TypeReference<LinkedHashMap<String, Object>>() {});
    }

    /**
     * Runs a change of a function's resource policy holding the function's write lock, {@link #lockForConcurrencyOp},
     * and then its policy lock. Lock order, for every function writer: the write lock first, then the policy lock,
     * never the other way. The policy lock is held only here and by the readers of the policy, so a reader never waits
     * behind a slow code or configuration change; the write lock is what keeps every other writer of the same
     * function, which saves the whole record, from storing a statement list the store has not yet accepted.
     */
    private <T> T withPolicyWriteLocks(String functionArn, Supplier<T> change) {
        synchronized (lockForConcurrencyOp(functionArn)) {
            synchronized (lockForPolicyMutation(functionArn)) {
                return change.get();
            }
        }
    }

    private void runWithPolicyWriteLocks(String functionArn, Runnable change) {
        withPolicyWriteLocks(functionArn, () -> {
            change.run();
            return null;
        });
    }

    /**
     * Runs {@code action} holding the write lock of the function {@code functionName} names in {@code region}, or
     * without one when the function does not exist, where the action fails with its own not-found error.
     */
    private <T> T withFunctionWriteLock(String region, String functionName, Supplier<T> action) {
        Optional<LambdaFunction> function = functionStore.get(region, functionName);
        if (function.isEmpty()) {
            return action.get();
        }
        synchronized (lockForConcurrencyOp(function.get().getFunctionArn())) {
            return action.get();
        }
    }

    /**
     * The caller's function that {@code functionName} names. An ARN of another account or
     * partition names no function of the caller's, even when the caller has one of that name.
     */
    private LambdaFunction getOwnFunction(String region, String functionName) {
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionName);
        LambdaArnUtils.enforceRegion(region, ref);
        if (ref.account() != null && !regionResolver.getAccountId().equals(ref.account())) {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + functionName, 404);
        }
        return getFunction(region, ref.name());
    }

    /**
     * Replaces the entire resource-based policy on a function, version, or alias with the
     * statements from {@code policyDocument}, overwriting any statements previously added with
     * {@link #addPermission}. Returns the canonical resource ARN the policy is attached to.
     *
     * <p>TODO: only CloudFormation calls this and {@link #deleteResourcePolicy}. Lambda's
     * {@code PutResourcePolicy}, {@code GetResourcePolicy} and {@code DeleteResourcePolicy} routes
     * ({@code LambdaWebController}) serve web functions only. Serving these functions there also needs what
     * AWS does and this does not: a write for one {@code RevisionId} alone, as {@link #addPermission} has it,
     * 204 on deleting an absent policy (aws-emulator-evaluation-suite
     * {@code check_resource_policy_lifecycle}, {@code check_resource_policy_revisionid_precondition}), and
     * {@code ValidationException} for an empty document ({@code check_put_resource_policy_empty_document_rejected}).
     * {@code LambdaWebService.validatePolicy} runs more of AWS's checks for web functions than
     * {@link #parsePolicyStatements} does: an action of another service, principal patterns, principals that must
     * exist ({@code LambdaWebPolicyPrincipals}) and the public-access block. On classic functions AWS accepts an
     * unconditioned {@code Principal "*"} ({@code check_put_resource_policy_public_document_round_trips}), so the
     * public-access block does not apply there. Deviation from AWS (docs/services/cloudformation.md): Floci accepts an
     * account that does not exist, which AWS refuses on classic functions with another code than the web validator's
     * (measured on AWS: P1). The other checks are not measured there. So it is a starting point, not a
     * drop-in. {@link #getPolicy} also reports {@code "Version":"2012-10-17"} and {@code "Id":"default"} whatever
     * the document says, where AWS returns the document's own and no Id when it has none (measured on AWS: L1, C13c,
     * C13d).
     * Documented under "Not Implemented" in {@code docs/services/lambda.md}.
     */
    public String putResourcePolicy(String region, String resourceArn, String policyDocument) {
        // aws-emulator-evaluation-suite check_put_resource_policy_length_exceeded
        String tooLong = SmithyValidationErrors.lengthOutOfRange("policy", policyDocument, 0, 20480);
        if (tooLong != null) {
            throw SmithyValidationErrors.validationException(tooLong);
        }
        requireResourcePolicyArn(resourceArn);
        // Deviation from AWS (docs/services/cloudformation.md): a refused document leaves the target's policy in place. AWS
        // clears it after "Policy has syntax errors." (measured on AWS: C1, NA1).
        List<Map<String, Object>> statements = parsePolicyStatements(policyDocument);
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, resourceArn, null);
        LambdaFunction observed = getOwnFunction(region, resourceArn);
        return withPolicyWriteLocks(observed.getFunctionArn(), () -> {
            // A policy goes on a function, version or alias that exists (measured on AWS: C12a, C12b, C12c).
            // Deviation from AWS (docs/services/cloudformation.md): a missing alias or version answers AWS's code with Floci's
            // message.
            resolveFunctionTarget(region, ref);
            LambdaFunction fn = getFunction(region, ref.name());
            String targetArn = policyResourceArn(fn, ref.qualifier());
            for (Map<String, Object> statement : statements) {
                if (!scopedTo(statement, fn, ref.qualifier())) {
                    throw refusedResource(statement.get("Resource"), targetArn, ref.qualifier());
                }
            }
            String partition = regionResolver.partitionForRegion(region);
            statements.forEach(statement -> storeAsAwsReadsBack(statement, partition));
            List<Map<String, Object>> next = new ArrayList<>(fn.getPolicies());
            next.removeIf(existing -> scopedTo(existing, fn, ref.qualifier()));
            next.addAll(statements);
            commitPolicies(region, fn, next, statements);
            LOG.infov("Put resource policy ({0} statements) on {1}", statements.size(), targetArn);
            return targetArn;
        });
    }

    /**
     * Deletes the resource-based policy attached to a function, version, or alias, removing every
     * statement scoped to that resource ARN.
     */
    public void deleteResourcePolicy(String region, String resourceArn) {
        requireResourcePolicyArn(resourceArn);
        LambdaArnUtils.ResolvedFunctionRef ref = resolveWithRegion(region, resourceArn, null);
        LambdaFunction observed = getOwnFunction(region, resourceArn);
        runWithPolicyWriteLocks(observed.getFunctionArn(), () -> {
            LambdaFunction fn = getFunction(region, ref.name());
            String targetArn = policyResourceArn(fn, ref.qualifier());
            List<Map<String, Object>> next = new ArrayList<>(fn.getPolicies());
            boolean removed = next.removeIf(statement -> scopedTo(statement, fn, ref.qualifier()));
            // Deviation from AWS (docs/services/cloudformation.md): a missing alias or version answers this message too.
            // AWS names the alias ("Cannot find alias arn: <arn>", aws-emulator-evaluation-suite
            // check_delete_resource_policy_arn_past_256_characters_reaches_alias_lookup_rejected).
            if (!removed) {
                throw new AwsException("ResourceNotFoundException",
                        "The resource you requested does not exist.", 404);
            }
            commitPolicies(region, fn, next, List.of());
            LOG.infov("Deleted resource policy on {0}", targetArn);
        });
    }

    /**
     * Refuses a {@code ResourceArn} PutResourcePolicy and DeleteResourcePolicy would refuse, with Lambda's message. A
     * caller that reads the target before writing checks it first, so the refusal is Lambda's, not the read's.
     * Deviation from AWS (docs/services/cloudformation.md): an alias ARN over 140 characters passes this check and is
     * then refused by Floci's shared ARN resolver ({@code LambdaArnUtils}). AWS accepts longer ones.
     */
    public static void requireResourcePolicyArn(String resourceArn) {
        if (resourceArn == null || !RESOURCE_POLICY_ARN.matcher(resourceArn).matches()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.pattern("resourceArn", resourceArn, RESOURCE_POLICY_ARN_REGEX));
        }
    }

    /**
     * Drops the statements scoped to a version or alias being deleted. They live in the function's
     * shared list, so without this a recreated alias of the same name would inherit them. The caller
     * holds the function's write lock and then its policy lock, as every write to that list does.
     */
    private void dropQualifierStatements(String region, String functionName, String qualifier) {
        Optional<LambdaFunction> fn = functionStore.get(region, functionName);
        if (fn.isEmpty()) {
            return;
        }
        List<Map<String, Object>> next = new ArrayList<>(fn.get().getPolicies());
        if (next.removeIf(statement -> scopedTo(statement, fn.get(), qualifier))) {
            commitPolicies(region, fn.get(), next, List.of());
        }
    }

    /**
     * The statements of a PutResourcePolicy document, refused as AWS refuses them (measured on AWS,
     * cases C0 to C13): a document that is not a JSON object, an empty Statement list (C11b), and a statement
     * without Resource (C11c), with {@code NotResource} (C10), with {@code NotPrincipal} (measured on AWS: NP1), with
     * both {@code Action} and {@code NotAction} (measured on AWS: NA1), with a null Condition (measured on AWS:
     * C13b), or otherwise malformed all answer {@code Policy has syntax errors.}; any other Condition that is not an
     * object answers {@code Syntax error at position (-1,-1)} (C9), and so does a {@code Principal} key outside IAM's
     * policy grammar but {@code "*"}, while {@code CanonicalUser} answers Lambda's invalid-principal message
     * (measured on AWS: PK1). Deviation from AWS
     * (docs/services/cloudformation.md): AWS answers a number under {@code NotPrincipal} with the position message
     * (NP1); Floci refuses every {@code NotPrincipal} with one message.
     */
    private List<Map<String, Object>> parsePolicyStatements(String policyDocument) {
        JsonNode root;
        try {
            root = objectMapper.readTree(policyDocument);
        } catch (JacksonException e) {
            throw policySyntaxErrors();
        }
        if (root == null || !root.isObject()) {
            throw policySyntaxErrors();
        }
        List<JsonNode> nodes = PolicyDocument.statementsOf(root);
        if (nodes.isEmpty()) {
            throw policySyntaxErrors();
        }
        List<Map<String, Object>> statements = new ArrayList<>(nodes.size());
        for (JsonNode node : nodes) {
            validatePolicyStatement(node);
            statements.add(objectMapper.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() {}));
        }
        return statements;
    }

    private static void validatePolicyStatement(JsonNode node) {
        JsonNode condition = node == null ? null : node.get("Condition");
        if (condition != null && !condition.isNull() && !condition.isObject()) {
            throw new AwsException("InvalidParameterValueException", "Syntax error at position (-1,-1)", 400);
        }
        // A Principal key outside IAM's policy grammar is refused, except "*", which Lambda accepts as every caller.
        // CanonicalUser, which the grammar's notes say most resource-based policies do not support, gets the
        // invalid-principal message (measured on AWS: PK1). Both in one map: unmeasured.
        JsonNode principal = node == null ? null : node.get("Principal");
        if (principal != null && principal.isObject()) {
            for (String key : principal.propertyNames()) {
                if (!"*".equals(key) && !StoredPolicyForm.principalTypes().contains(key)) {
                    throw new AwsException("InvalidParameterValueException", "Syntax error at position (-1,-1)", 400);
                }
            }
            if (principal.has("CanonicalUser")) {
                throw new AwsException("InvalidParameterValueException", LambdaWebService.INVALID_PRINCIPAL, 400);
            }
        }
        boolean wellFormed = node != null && node.isObject()
                && ("Allow".equals(node.path("Effect").stringValue(null))
                    || "Deny".equals(node.path("Effect").stringValue(null)))
                && isValidPrincipal(node.get("Principal"))
                && !node.has("NotPrincipal")
                && node.has("Action") != node.has("NotAction")
                && isNonEmptyStringOrList(node.has("Action") ? node.get("Action") : node.get("NotAction"))
                && !node.has("NotResource")
                && isNonEmptyStringOrList(node.get("Resource"))
                && (condition == null || condition.isObject() && condition.valueStream().allMatch(JsonNode::isObject));
        if (!wellFormed) {
            throw policySyntaxErrors();
        }
    }

    /**
     * Stores a statement in the form AWS reads it back. A list of one becomes its value, in {@code Action},
     * {@code Resource}, each principal type and each {@code Condition} value (measured on AWS: L1). Under
     * {@code Principal.AWS} an account ID also becomes the account's root ARN, and a duplicate goes
     * (aws-emulator-evaluation-suite
     * {@code check_cfn_lambda_eventinvokeconfig_and_resourcepolicy_read_back_and_removed_on_delete}; measured on AWS: P1).
     * {@code NotAction} stays as written: AWS read back a string as written (measured on AWS: NA1), a list is unmeasured.
     * {@code {"*": "*"}} reads back as {@code "*"} (measured on AWS: PK1).
     * The statement has passed {@link #validatePolicyStatement}.
     */
    private static void storeAsAwsReadsBack(Map<String, Object> statement, String partition) {
        for (String element : List.of("Action", "Resource")) {
            statement.computeIfPresent(element, (key, value) -> oneOrMany(value));
        }
        if (statement.get("Principal") instanceof Map<?, ?> principal && principal.equals(Map.of("*", "*"))) {
            statement.put("Principal", "*");
        } else if (statement.get("Principal") instanceof Map<?, ?> principal) {
            Map<String, Object> stored = new LinkedHashMap<>();
            principal.forEach((type, value) -> stored.put(String.valueOf(type),
                    oneOrMany("AWS".equals(type) ? awsPrincipals(value, partition) : value)));
            statement.put("Principal", stored);
        }
        if (statement.get("Condition") instanceof Map<?, ?> condition) {
            Map<String, Object> stored = new LinkedHashMap<>();
            condition.forEach((operator, keys) -> {
                Map<String, Object> storedKeys = new LinkedHashMap<>();
                ((Map<?, ?>) keys).forEach((key, value) -> storedKeys.put(String.valueOf(key), oneOrMany(value)));
                stored.put(String.valueOf(operator), storedKeys);
            });
            statement.put("Condition", stored);
        }
    }

    /** {@code Principal.AWS} with each account ID as its root ARN, and each principal once. */
    private static List<String> awsPrincipals(Object value, String partition) {
        Set<String> distinct = new LinkedHashSet<>();
        for (Object principal : value instanceof List<?> values ? values : List.of(value)) {
            distinct.add(StoredPolicyForm.accountAsRoot(partition, (String) principal));
        }
        return new ArrayList<>(distinct);
    }

    private static Object oneOrMany(Object value) {
        return value instanceof List<?> values && values.size() == 1 ? values.getFirst() : value;
    }

    private static AwsException policySyntaxErrors() {
        return new AwsException("InvalidParameterValueException", "Policy has syntax errors.", 400);
    }

    /**
     * A statement whose Resource is not exactly the target is refused as AWS refuses it (measured on AWS: C1, C3,
     * C4, C5), except {@code <function>:*} on a function policy, which AWS accepts and reads back with the
     * function's policy, not an alias's (C2; what it grants was not measured). Deviation from AWS
     * (docs/services/cloudformation.md): Floci keeps a function's policies in one list told apart by Resource, where
     * its IAM evaluation would let that wildcard grant every alias and version too, so Floci refuses it and says so.
     */
    private static AwsException refusedResource(Object resource, String targetArn, String qualifier) {
        String functionWildcard = targetArn + ":*";
        // Only where AWS would accept the statement: one entry it refuses makes AWS's own answer apply.
        if (qualifier == null && (functionWildcard.equals(resource)
                || resource instanceof List<?> values && values.contains(functionWildcard)
                    && values.stream().allMatch(value -> functionWildcard.equals(value) || targetArn.equals(value)))) {
            return new AwsException("InvalidParameterValueException", "Floci does not support the Resource "
                    + functionWildcard + " on a function policy; name the function ARN.", 400);
        }
        return policySyntaxErrors();
    }

    private static boolean isValidPrincipal(JsonNode principal) {
        if (principal == null || principal.isNull()) {
            return false;
        }
        if (principal.isString()) {
            return "*".equals(principal.stringValue(null));
        }
        if (!principal.isObject() || principal.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, JsonNode> entry : principal.properties()) {
            if (!isNonEmptyStringOrList(entry.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNonEmptyStringOrList(JsonNode node) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isString()) {
            String value = node.stringValue(null);
            return value != null && !value.isBlank();
        }
        if (!node.isArray() || node.isEmpty()) {
            return false;
        }
        for (JsonNode item : node) {
            if (!item.isString()) {
                return false;
            }
            String value = item.stringValue(null);
            if (value == null || value.isBlank()) {
                return false;
            }
        }
        return true;
    }

    private Object lockForPolicyMutation(String functionArn) {
        return policyMutationLocks.computeIfAbsent(functionArn, key -> new Object());
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Map<String, String> listTags(String functionArn) {
        if (LambdaCodeSigningConfigService.ownsArn(functionArn)) {
            return codeSigningConfigService.listTags(regionResolver.getAccountId(), functionArn);
        }
        EventSourceMapping esm = taggedEventSourceMapping(functionArn);
        if (esm != null) {
            return esm.getTags();
        }
        TagTarget target = resolveTagTarget(functionArn);
        LambdaFunction fn = getFunction(target.region, target.name);
        return fn.getTags() != null ? fn.getTags() : Map.of();
    }

    public void tagResource(String functionArn, Map<String, String> tags) {
        validateTagKeys(tags);
        if (LambdaCodeSigningConfigService.ownsArn(functionArn)) {
            codeSigningConfigService.tagResource(regionResolver.getAccountId(), functionArn, tags);
            return;
        }
        EventSourceMapping esm = taggedEventSourceMapping(functionArn);
        if (esm != null) {
            synchronized (esm) {
                esm.setTags(withTags(esm.getTags(), tags));
            }
            esmStore.save(esm);
            return;
        }
        TagTarget target = resolveTagTarget(functionArn);
        LambdaFunction observed = getFunction(target.region, target.name);
        synchronized (lockForConcurrencyOp(observed.getFunctionArn())) {
            LambdaFunction fn = getFunction(target.region, target.name);
            Map<String, String> previous = fn.getTags();
            fn.setTags(withTags(previous, tags));
            TagCommits.commit(() -> functionStore.save(target.region, fn), previous, fn::setTags);
        }
    }

    /**
     * The key constraint AWS checks before any lookup. AWS renders the whole map in the message, so
     * {@code toString()} gives its {@code {key=value}} form.
     */
    public static void validateTagKeys(Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        for (String key : tags.keySet()) {
            if (key.isEmpty() || key.codePointCount(0, key.length()) > MAX_TAG_KEY_LENGTH
                    || !TAG_KEY_PATTERN.matcher(key).matches()) {
                throw SmithyValidationErrors.validationException(SmithyValidationErrors.Violations.QUOTED
                        .mapKeys("tags", tags.toString(), SmithyValidationErrors.constraintSet(
                                1, MAX_TAG_KEY_LENGTH, TAG_KEY_PATTERN.pattern(), null)));
            }
        }
    }

    public void untagResource(String functionArn, List<String> tagKeys) {
        if (LambdaCodeSigningConfigService.ownsArn(functionArn)) {
            codeSigningConfigService.untagResource(regionResolver.getAccountId(), functionArn, tagKeys);
            return;
        }
        EventSourceMapping esm = taggedEventSourceMapping(functionArn);
        if (esm != null) {
            synchronized (esm) {
                esm.setTags(withoutTags(esm.getTags(), tagKeys));
            }
            esmStore.save(esm);
            return;
        }
        TagTarget target = resolveTagTarget(functionArn);
        LambdaFunction observed = getFunction(target.region, target.name);
        synchronized (lockForConcurrencyOp(observed.getFunctionArn())) {
            LambdaFunction fn = getFunction(target.region, target.name);
            Map<String, String> previous = fn.getTags();
            fn.setTags(withoutTags(previous, tagKeys));
            TagCommits.commit(() -> functionStore.save(target.region, fn), previous, fn::setTags);
        }
    }

    /**
     * A new tag map of {@code current} with {@code added} put in it. A resource's tags are replaced, never changed in
     * place, so a reader copying them, as {@link #storedTags} does on every request IAM checks, sees one whole set.
     */
    private static Map<String, String> withTags(Map<String, String> current, Map<String, String> added) {
        Map<String, String> next = current == null ? new HashMap<>() : new HashMap<>(current);
        next.putAll(added);
        return next;
    }

    /** A new tag map of {@code current} without {@code keys}, as {@link #withTags} gives one. */
    private static Map<String, String> withoutTags(Map<String, String> current, List<String> keys) {
        Map<String, String> next = current == null ? new HashMap<>() : new HashMap<>(current);
        keys.forEach(next::remove);
        return next;
    }

    /**
     * The tags of the function, the event source mapping or the code signing configuration stored under {@code arn}
     * in the account and Region it names, matched on the whole ARN and left as they are; a version or alias ARN has
     * its function's, as Lambda keeps tags on the function alone. Empty for an ARN naming nothing stored, or any other
     * Lambda resource.
     */
    public Map<String, String> storedTags(String arn) {
        if (LambdaCodeSigningConfigService.ownsArn(arn)) {
            return codeSigningConfigService.storedTags(arn);
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String uuid = LambdaArnUtils.eventSourceMappingUuid(parsed);
        if (uuid != null) {
            return esmStore == null ? Map.of() : esmStore.readForAccount(parsed.accountId(), uuid)
                    .filter(esm -> arn.equals(LambdaArnUtils.eventSourceMappingArn(
                            esm.getRegion(), esm.getAccountId(), esm.getUuid())))
                    .map(esm -> Map.copyOf(esm.getTags()))
                    .orElse(Map.of());
        }
        String[] function = parsed.resource().split(":", -1);
        if (function.length < 2 || function.length > 3 || !LambdaResourceType.FUNCTION.stem().equals(function[0])
                || parsed.resource().contains("/")) {
            return Map.of();
        }
        String qualifier = function.length == 3 ? function[2] : null;
        return functionStore.readForAccount(parsed.accountId(), parsed.region(), function[1], "$LATEST")
                .filter(fn -> arn.equals(qualifier == null ? fn.getFunctionArn()
                        : fn.getFunctionArn() + ":" + qualifier))
                .filter(fn -> qualifier == null || holdsQualifier(parsed, function[1], qualifier))
                .map(fn -> fn.getTags() == null ? Map.<String, String>of() : Map.copyOf(fn.getTags()))
                .orElse(Map.of());
    }

    /** Whether the function holds the version or the alias {@code qualifier} names; {@code $LATEST} it always has. */
    private boolean holdsQualifier(AwsArnUtils.Arn function, String name, String qualifier) {
        if ("$LATEST".equals(qualifier)) {
            return true;
        }
        if (functionStore.readForAccount(function.accountId(), function.region(), name, qualifier).isPresent()) {
            return true;
        }
        return aliasStore != null
                && aliasStore.readForAccount(function.accountId(), function.region(), name, qualifier).isPresent();
    }

    private record TagTarget(String region, String name) {}

    /**
     * The mapping named by an {@code event-source-mapping:} tag-endpoint ARN, or {@code null}
     * when the ARN names some other resource. An ARN in another partition, region or account
     * than the mapping's is reported as missing, as AWS does.
     */
    private EventSourceMapping taggedEventSourceMapping(String resourceArn) {
        if (!AwsArnUtils.looksLikeArn(resourceArn)) {
            return null;
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException ignored) {
            // Not a well-formed ARN, so not a mapping ARN; resolveTagTarget reports the error.
            return null;
        }
        String uuid = LambdaArnUtils.eventSourceMappingUuid(arn);
        if (uuid == null) {
            return null;
        }
        return esmStore.get(uuid)
                .filter(esm -> resourceArn.equals(LambdaArnUtils.eventSourceMappingArn(
                        esm.getRegion(), esm.getAccountId(), esm.getUuid())))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The resource you requested does not exist.", 404));
    }

    /**
     * Resolves a tag-endpoint ARN to a (region, shortName) pair. The Lambda
     * tag APIs only accept an unqualified full function ARN; reject partial
     * ARNs, bare names, and qualified ARNs.
     */
    private TagTarget resolveTagTarget(String functionArn) {
        if (functionArn == null || functionArn.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "Resource ARN is required", 400);
        }
        if (!AwsArnUtils.looksLikeArn(functionArn)) {
            throw new AwsException("InvalidParameterValueException",
                    "Resource ARN must be a full Lambda function ARN: " + functionArn, 400);
        }
        LambdaArnUtils.ResolvedFunctionRef ref = resolve(functionArn);
        if (ref.qualifier() != null) {
            throw new AwsException("InvalidParameterValueException",
                    "Tag operations require an unqualified function ARN: " + functionArn, 400);
        }
        return new TagTarget(ref.region(), ref.name());
    }

    private int toInt(Object value, int defaultValue) {
        if (value == null) return defaultValue;
        if (value instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    // -------------------------------------------------------------------------
    // EventInvokeConfig
    // -------------------------------------------------------------------------

    public FunctionEventInvokeConfig putEventInvokeConfig(String region, String functionName,
                                                          String qualifier, Map<String, Object> request) {
        return putEventInvokeConfig(region, functionName, qualifier, request, false);
    }

    /**
     * Puts the former settings back for a stack whose update failed, where there are some. The role is not asked for
     * their destinations again: the stack may not have put the role's policy back yet.
     */
    public FunctionEventInvokeConfig restoreEventInvokeConfig(String region, String functionName,
                                                              String qualifier, Map<String, Object> request) {
        return putEventInvokeConfig(region, functionName, qualifier, request, true);
    }

    private FunctionEventInvokeConfig putEventInvokeConfig(String region, String functionName, String qualifier,
                                                           Map<String, Object> request, boolean restores) {
        LambdaFunction fn = getFunction(region, functionName);
        String named = namedQualifier(functionName, qualifier);
        // Under the lock DeleteFunction holds, and re-checked there: a write that read the function
        // before a delete must not store settings the delete has already swept.
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            fn = getFunction(region, functionName);
            String role = configuredTarget(region, fn, named).getRole();
            String key = eventInvokeKey(region, fn.getFunctionArn(), named);
            if (restores) {
                getEventInvokeConfig(region, functionName, qualifier);
            }
            FunctionEventInvokeConfig cfg = new FunctionEventInvokeConfig();
            cfg.setFunctionArn(qualifiedArn(fn.getFunctionArn(), named));
            cfg.setLastModified(System.currentTimeMillis());
            applyEventInvokeRequest(cfg, request, true);
            FunctionEventInvokeConfig.DestinationConfig destinations = cfg.getDestinationConfig();
            if (destinations != null && !restores) {
                requireAllowedDestination(role, destinations.getOnSuccess(), fn.getFunctionArn());
                requireAllowedDestination(role, destinations.getOnFailure(), fn.getFunctionArn());
            }
            eventInvokeConfigs.put(key, cfg);
            return cfg;
        }
    }

    /**
     * The version the settings are for. A version or alias the request names must exist: PutFunctionEventInvokeConfig
     * lists ResourceNotFoundException for a resource that does not, so settings are never stored under a
     * name before the alias is made (and then held by the alias made later).
     */
    private LambdaFunction configuredTarget(String region, LambdaFunction fn, String named) {
        return named == null || named.startsWith("$LATEST") ? fn
                : targetResolver.resolveReadTarget(region, fn.getFunctionName(), named);
    }

    private void requireAllowedDestination(String role, FunctionEventInvokeConfig.Destination destination,
                                           String functionArn) {
        if (destination != null) {
            requireAllowedTarget(Setting.EVENT_INVOKE_CONFIG, role, destination.getDestination(), functionArn);
        }
    }

    public FunctionEventInvokeConfig updateEventInvokeConfig(String region, String functionName,
                                                             String qualifier, Map<String, Object> request) {
        LambdaFunction fn = getFunction(region, functionName);
        String named = namedQualifier(functionName, qualifier);
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            fn = getFunction(region, functionName);
            String key = eventInvokeKey(region, fn.getFunctionArn(), named);
            FunctionEventInvokeConfig existing = eventInvokeConfigs.get(key);
            if (existing == null) {
                throw new AwsException("ResourceNotFoundException",
                        "The function " + fn.getFunctionArn() + " doesn't have an EventInvokeConfig", 404);
            }
            applyEventInvokeRequest(existing, request, false);
            existing.setLastModified(System.currentTimeMillis());
            // Re-put so StorageBackedMap routes the mutation through the backend
            eventInvokeConfigs.put(key, existing);
            return existing;
        }
    }

    public FunctionEventInvokeConfig getEventInvokeConfig(String region, String functionName, String qualifier) {
        LambdaFunction fn = getFunction(region, functionName);
        String named = namedQualifier(functionName, qualifier);
        String key = eventInvokeKey(region, fn.getFunctionArn(), named);
        FunctionEventInvokeConfig cfg = eventInvokeConfigs.get(key);
        if (cfg == null) {
            throw new AwsException("ResourceNotFoundException",
                    "The function " + fn.getFunctionArn() + " doesn't have an EventInvokeConfig", 404);
        }
        return cfg;
    }

    public void deleteEventInvokeConfig(String region, String functionName, String qualifier) {
        LambdaFunction fn = getFunction(region, functionName);
        String named = namedQualifier(functionName, qualifier);
        String key = eventInvokeKey(region, fn.getFunctionArn(), named);
        if (eventInvokeConfigs.remove(key) == null) {
            throw new AwsException("ResourceNotFoundException",
                    "The function " + fn.getFunctionArn() + " doesn't have an EventInvokeConfig", 404);
        }
    }

    public List<FunctionEventInvokeConfig> listEventInvokeConfigs(String region, String functionName) {
        LambdaFunction fn = getFunction(region, functionName);
        return eventInvokeEntries(region, fn.getFunctionArn()).stream().map(Map.Entry::getValue).toList();
    }

    public Optional<FunctionEventInvokeConfig> findEventInvokeConfig(LambdaFunction fn) {
        return findEventInvokeConfig(fn, null);
    }

    /**
     * Finds the asynchronous settings for the qualifier the caller invoked, falling back to the
     * resolved version when an alias has no configuration of its own. The read runs in the
     * function owner's account because destination delivery happens on a background thread.
     */
    public Optional<FunctionEventInvokeConfig> findEventInvokeConfig(LambdaFunction fn,
                                                                      String invokedQualifier) {
        if (fn == null || fn.getFunctionArn() == null) {
            return Optional.empty();
        }
        String version = fn.getVersion() != null ? fn.getVersion() : "$LATEST";
        String functionArn = fn.getFunctionArn();
        if (functionArn.endsWith(":" + version)) {
            functionArn = functionArn.substring(0, functionArn.length() - version.length() - 1);
        }
        String region = AwsArnUtils.regionOrDefault(functionArn, null);
        String baseArn = functionArn;
        String owner = fn.getAccountId() != null
                ? fn.getAccountId()
                : AwsArnUtils.accountOrDefault(functionArn, null);
        return RequestScopes.callAs(owner, () -> {
            FunctionEventInvokeConfig config = invokedQualifier != null && !invokedQualifier.isBlank()
                    ? eventInvokeConfigs.get(eventInvokeKey(region, baseArn, invokedQualifier)) : null;
            if (config == null) {
                config = eventInvokeConfigs.get(eventInvokeKey(region, baseArn, version));
            }
            return Optional.ofNullable(config);
        });
    }

    private String eventInvokeKey(String region, String functionArn, String qualifier) {
        return eventInvokePrefix(region, functionArn) + (qualifier != null ? qualifier : "$LATEST");
    }

    private String eventInvokePrefix(String region, String functionArn) {
        return region + ":" + functionArn + ":";
    }

    /** Every stored event invoke config of one function, whatever its qualifier, as a snapshot safe to remove from. */
    private List<Map.Entry<String, FunctionEventInvokeConfig>> eventInvokeEntries(String region, String functionArn) {
        String prefix = eventInvokePrefix(region, functionArn);
        List<Map.Entry<String, FunctionEventInvokeConfig>> entries = new ArrayList<>();
        for (Map.Entry<String, FunctionEventInvokeConfig> entry : eventInvokeConfigs.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                entries.add(Map.entry(entry.getKey(), entry.getValue()));
            }
        }
        return entries;
    }

    private String qualifiedArn(String functionArn, String qualifier) {
        if (qualifier == null || qualifier.isBlank() || "$LATEST".equals(qualifier)) {
            return functionArn + ":$LATEST";
        }
        return functionArn + ":" + qualifier;
    }

    @SuppressWarnings("unchecked")
    private void applyEventInvokeRequest(FunctionEventInvokeConfig cfg, Map<String, Object> request, boolean replace) {
        if (replace || request.containsKey("MaximumRetryAttempts")) {
            Object raw = request.get("MaximumRetryAttempts");
            cfg.setMaximumRetryAttempts(raw instanceof Number ? ((Number) raw).intValue() : null);
        }
        if (replace || request.containsKey("MaximumEventAgeInSeconds")) {
            Object raw = request.get("MaximumEventAgeInSeconds");
            cfg.setMaximumEventAgeInSeconds(raw instanceof Number ? ((Number) raw).intValue() : null);
        }
        if (replace || request.containsKey("DestinationConfig")) {
            Map<String, Object> destMap = (Map<String, Object>) request.get("DestinationConfig");
            if (destMap != null) {
                FunctionEventInvokeConfig.DestinationConfig dest = new FunctionEventInvokeConfig.DestinationConfig();
                Map<String, Object> onSuccess = (Map<String, Object>) destMap.get("OnSuccess");
                if (onSuccess != null) {
                    dest.setOnSuccess(new FunctionEventInvokeConfig.Destination((String) onSuccess.get("Destination")));
                }
                Map<String, Object> onFailure = (Map<String, Object>) destMap.get("OnFailure");
                if (onFailure != null) {
                    dest.setOnFailure(new FunctionEventInvokeConfig.Destination((String) onFailure.get("Destination")));
                }
                cfg.setDestinationConfig(dest);
            } else if (replace) {
                cfg.setDestinationConfig(null);
            }
        }
    }

    /**
     * Observes S3 object updates and triggers reactive sync for any Lambda
     * functions linked to the updated object.
     */
    public void onS3ObjectUpdated(@Observes S3ObjectUpdatedEvent event) {
        if (!reactiveS3SyncEnabled()) {
            return;
        }
        LOG.debugv("Observing S3 update: {0}/{1}", event.bucketName(), event.key());
        // This runs on the CDI event thread with no RequestContext, so an ambient scan would only
        // see the default account's functions in the default Region. Every function is scanned
        // instead, and each one syncs in its own Region and account.
        List<LambdaFunction> functions = functionStore.listAllAccounts();
        boolean async = reactiveS3SyncAsync();
        // The event fires on the uploader's request, so the bucket written is the one that name resolves to in
        // the uploader's account; buckets are per account unless the global bucket namespace is on.
        String writtenOwner = bucketOwner(event.bucketName());
        for (LambdaFunction fn : functions) {
            if (!event.bucketName().equals(fn.getS3Bucket()) || !event.key().equals(fn.getS3Key())) {
                continue;
            }
            // A function reads its code from the bucket its name resolves to in the account that deployed it
            // (codeBucketOwner), so only a function whose bucket is the one written redeploys: another account's
            // same-named bucket must not replace its code.
            String ownerAccountId = ownerAccount(fn);
            if (writtenOwner == null || !writtenOwner.equals(codeBucketOwner(fn))) {
                continue;
            }
            String region = regionResolver.regionOf(fn.getFunctionArn());
            if (!async) {
                syncFromS3(fn, event.bucketName(), event.key(), region);
                continue;
            }
            // The newest upload replaces any source still waiting, and a queued sync reads its object
            // when it starts, so one queued sync per function covers every upload before it. The
            // uploader's account goes with it: S3 resolves the bucket in the caller's account, and
            // the background thread has no request of its own.
            String functionArn = fn.getFunctionArn();
            PendingReactiveSync source = new PendingReactiveSync(regionResolver.getAccountId(),
                    event.bucketName(), event.key());
            if (pendingReactiveSyncs.put(functionArn, source) == null) {
                String functionName = fn.getFunctionName();
                REACTIVE_SYNC_THREADS.execute(() -> syncQueued(ownerAccountId, region, functionName, functionArn));
            }
        }
    }

    /** The account that owns the bucket {@code bucketName} names for the current caller, or null when none does. */
    private String bucketOwner(String bucketName) {
        if (s3Service == null) {
            return null;
        }
        try {
            return s3Service.getBucketOwnerAccountId(bucketName);
        } catch (AwsException noSuchBucket) {
            return null;
        }
    }

    /**
     * The account that owns the bucket the function's code was deployed from, or null when none does: the one its name
     * resolves to in the function's own account, or in the other account that updated it from a bucket of its own.
     */
    private String codeBucketOwner(LambdaFunction fn) {
        String account = fn.getS3BucketAccountId() != null ? fn.getS3BucketAccountId() : ownerAccount(fn);
        return RequestScopes.callAs(account, () -> bucketOwner(fn.getS3Bucket()));
    }

    /** Re-reads the function, which may have been redeployed or deleted while the sync was queued. */
    private void syncQueued(String ownerAccountId, String region, String functionName, String functionArn) {
        // Marked running before the pending source is taken, so the function never reports neither.
        runningReactiveSyncs.merge(functionArn, 1, Integer::sum);
        try {
            synchronized (lockForConcurrencyOp(functionArn)) {
                PendingReactiveSync source = pendingReactiveSyncs.remove(functionArn);
                if (source == null) {
                    return;
                }
                RequestScopes.runAs(source.accountId(), () ->
                        functionStore.getForAccount(ownerAccountId, region, functionName)
                                .ifPresent(fn -> deployFromS3(fn, source.bucketName(), source.key(), region)));
            }
        } finally {
            runningReactiveSyncs.computeIfPresent(functionArn, (arn, count) -> count == 1 ? null : count - 1);
        }
    }

    private void syncFromS3(LambdaFunction fn, String bucketName, String key, String region) {
        String functionArn = fn.getFunctionArn();
        runningReactiveSyncs.merge(functionArn, 1, Integer::sum);
        try {
            synchronized (lockForConcurrencyOp(functionArn)) {
                deployFromS3(fn, bucketName, key, region);
            }
        } finally {
            runningReactiveSyncs.computeIfPresent(functionArn, (arn, count) -> count == 1 ? null : count - 1);
        }
    }

    /** Callers hold the function's lock. */
    private void deployFromS3(LambdaFunction fn, String bucketName, String key, String region) {
        if (fn.isHotReload()) {
            return;
        }
        if (bucketName.equals(fn.getS3Bucket()) && key.equals(fn.getS3Key())) {
            // An update since the upload may have deployed from another account's bucket of that name.
            if (!Objects.equals(codeBucketOwner(fn), bucketOwner(bucketName))) {
                return;
            }
            LOG.infov("Reactive S3 Sync: updating function {0} from s3://{1}/{2}",
                    fn.getFunctionName(), bucketName, key);
            try {
                // The upload has no caller of Lambda: the one who linked the function to the object was checked then.
                String had = Files.isDirectory(destination(fn, region).codePath()) ? fn.getCodeSha256() : null;
                DeploymentPackage zip = open(fn, s3Service.openObject(bucketName, key, null), region, had);
                if (zip == null) {
                    LOG.infov("Reactive S3 Sync: function {0} has this code already", fn.getFunctionName());
                } else {
                    extractZipCodePackage(fn, zip, region);
                    fn.setLastModified(Instant.now().toEpochMilli());
                    fn.revise();
                    functionStore.saveForAccount(ownerAccount(fn), region, fn);

                    // Push to warm workers
                    warmPool.pushCodeUpdate(fn);
                    warmPool.deployed(fn, null);
                }
                failedReactiveSyncs.remove(fn.getFunctionArn());
            } catch (Exception e) {
                LOG.warnv("Failed reactive sync for function {0}: {1}", fn.getFunctionName(), e.getMessage());
                failedReactiveSyncs.put(fn.getFunctionArn(), "Reactive S3 sync from s3://" + bucketName
                        + "/" + key + " failed: " + e.getMessage());
            }
        }
    }

    /**
     * The function's LastUpdateStatus, which only a reactive S3 sync moves off Successful:
     * InProgress from the upload until the re-deploy of {@code $LATEST} finishes, Failed when the
     * last one could not. Held in memory, so a restart cannot leave an update reported as running.
     */
    public String lastUpdateStatus(LambdaFunction fn) {
        if (!"$LATEST".equals(fn.getVersion())) {
            return "Successful";
        }
        String functionArn = fn.getFunctionArn();
        // Pending first: a sync marks itself running before it takes the pending source.
        if (pendingReactiveSyncs.containsKey(functionArn) || runningReactiveSyncs.containsKey(functionArn)) {
            return "InProgress";
        }
        return failedReactiveSyncs.containsKey(functionArn) ? "Failed" : "Successful";
    }

    /** Why the last reactive S3 sync of {@code $LATEST} failed, or null when it did not. */
    public String lastUpdateStatusReason(LambdaFunction fn) {
        return "Failed".equals(lastUpdateStatus(fn)) ? failedReactiveSyncs.get(fn.getFunctionArn()) : null;
    }

    private boolean reactiveS3SyncEnabled() {
        return config == null || config.services().lambda().reactiveS3Sync().enabled();
    }

    private boolean reactiveS3SyncAsync() {
        return config != null && config.services().lambda().reactiveS3Sync().async();
    }

    private record PendingReactiveSync(String accountId, String bucketName, String key) {
    }
}
