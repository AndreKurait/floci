package io.floci.aws.services.ssm;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DeadlineCharSequence;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.eks.EksAmiReleaseVersions;
import io.floci.aws.services.eventbridge.ScheduleExpressionParser;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.aws.services.iam.StoredPolicyPrincipals;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerResourceType;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import io.floci.aws.services.ssm.model.ParameterResourcePolicy;
import io.floci.aws.services.ssm.model.ParameterStringFilter;
import io.floci.aws.services.ssm.model.PatchBaselineIdentity;
import io.floci.aws.services.ssm.model.ServiceSetting;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.aws.services.ssm.model.SsmDocument;
import io.floci.aws.services.ssm.session.SessionDocumentResolver;
import io.floci.aws.services.ssm.session.SsmSessionService;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@ApplicationScoped
public class SsmService implements ResourceProvider, PassedRoleLookup {

    private static final Logger LOG = Logger.getLogger(SsmService.class);

    private static final String PUBLIC_PARAMETER_PATH = "/aws/service";
    private static final String PUBLIC_PARAMETER_PREFIX = PUBLIC_PARAMETER_PATH + "/";
    private static final String DOCUMENT_PREFIX = SsmResourceType.DOCUMENT.prefix();
    /** What ModifyDocumentPermission shares where the request names no version. */
    private static final String DEFAULT_VERSION = "$DEFAULT";
    private static final String AUTOMATION_DEFINITION_PREFIX = SsmResourceType.AUTOMATION_DEFINITION.prefix();
    private static final String PARAMETER_PREFIX = SsmResourceType.PARAMETER.prefix();
    private static final String ASSOCIATION_PREFIX = SsmResourceType.ASSOCIATION.prefix();
    private static final String ECS_AL2023_RECOMMENDED =
            "/aws/service/ecs/optimized-ami/amazon-linux-2023/recommended";
    private static final String ECS_AL2023_ARM64_RECOMMENDED =
            "/aws/service/ecs/optimized-ami/amazon-linux-2023/arm64/recommended";
    private static final String EKS_RECOMMENDED_RELEASE_VERSION = "/recommended/release_version";
    private static final DateTimeFormatter SOURCE_RESULT_DATE =
            DateTimeFormatter.ofPattern("MMM d, yyyy, h:mm:ss a", Locale.US).withZone(ZoneOffset.UTC);
    static final String SECRET_REFERENCE_PREFIX = "/aws/reference/secretsmanager/";
    // Label is a ParameterStringFilter key too, but only GetParametersByPath accepts it.
    private static final Set<String> DESCRIBE_PARAMETERS_FILTER_KEYS =
            Set.of("Name", "Type", "KeyId", "Path", "Tier", "DataType");
    private static final Set<String> GET_PARAMETERS_BY_PATH_FILTER_KEYS = Set.of("Type", "KeyId", "Label");
    private static final String DEFAULT_SSM_KEY_ID = KmsResourceType.ALIAS.resource("aws/ssm");
    // The SSM model sets no length on Value. The limits are 4 KB Standard and 8 KB Advanced, see
    // https://docs.aws.amazon.com/systems-manager/latest/userguide/parameter-store-advanced-parameters.html
    // The unit is characters: the AWS error messages say "4096 characters" and "8192 characters", as a
    // maintainer confirmed, so a multibyte value is counted by code points, not UTF-8 bytes.
    private static final int STANDARD_TIER_MAX_VALUE_CHARS = 4096;
    private static final int ADVANCED_TIER_MAX_VALUE_CHARS = 8192;
    private static final Set<String> PARAMETER_DATA_TYPES = Set.of("text", "aws:ec2:image", "aws:ssm:integration",
            "aws:region", "aws:account:id", "boolean", "integer", "float", "binary", "hostname", "email",
            "ipv4-address", "ipv6-address", "url", "json", "jsonc");
    private static final Set<String> ADVANCED_TIER_DATA_TYPES = Set.of("url", "json", "jsonc");
    private static final String DEFAULT_PARAMETER_TIER_SETTING = "/ssm/parameter-store/default-parameter-tier";
    private static final Set<String> PARAMETER_TIERS = Set.of("Standard", "Advanced", "Intelligent-Tiering");
    private static final int MAX_ALLOWED_PATTERN_LENGTH = 1024;
    private static final long ALLOWED_PATTERN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final String TAG_KEY_REGEX = "^([\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*)$";
    private static final Pattern TAG_KEY_PATTERN = Pattern.compile(TAG_KEY_REGEX);
    private static final int MAX_TAG_KEY_LENGTH = 128;
    private static final int MAX_RESOURCE_POLICY_BYTES = 1024;
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper POLICY_JSON = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final ObjectMapper DOCUMENT_JSON = JacksonConfig.jsonMapperBuilder().build();
    /** The tail AWS appends to every rejected parameter name, whichever prefix the operation reserves. */
    private static final String PARAMETER_NAME_FORMAT_RULE = "If formed as a path, it can consist of sub-paths "
            + "divided by slash symbol; each sub-path can be formed as a mix of letters, numbers and the following "
            + "3 symbols .-_";
    /** The characters a parameter name may hold: letters, numbers, {@code .-_} and the {@code /} separator. */
    private static final Pattern PARAMETER_NAME_PATTERN = Pattern.compile("[A-Za-z0-9_./-]+");
    /** A hybrid-activated managed node's ID, as a session's Target gives it. */
    private static final Pattern MANAGED_NODE_TARGET = Pattern.compile("mi-[0-9a-f]{17}");
    /**
     * The request members the generated tables read a node ID through: a session's {@code Target}, an association's
     * or a patch query's {@code InstanceId}, a list of them, and the values of a {@code Targets} entry keyed
     * {@code InstanceIds}. Tag and resource-group targets name no node until the command or association runs.
     */
    private static final Set<String> NODE_ID_MEMBERS = Set.of("Target", "InstanceId", "InstanceIds[]",
            "Targets[].Values[]");
    /** A bare name, or a path of non-empty segments; AWS also lets a colon through here. */
    private static final Pattern UNLABEL_NAME_PATTERN = Pattern.compile("[A-Za-z0-9_.:-]+|(/[A-Za-z0-9_.:-]+)+");

    /**
     * Account-default values for the service settings floci models. AWS rejects
     * unknown setting ids with ServiceSettingNotFound; so do we. The Default Host Management
     * Configuration's role is {@code $None} until an administrator names one, as AWS reads it while
     * the configuration is off.
     */
    private static final Map<String, String> SERVICE_SETTING_DEFAULTS = Map.of(
            "/ssm/documents/console/public-sharing-permission", "Enable",
            DEFAULT_PARAMETER_TIER_SETTING, "Standard",
            "/ssm/parameter-store/high-throughput-enabled", "false",
            "/ssm/managed-instance/activation-tier", "standard",
            "/ssm/managed-instance/default-ec2-instance-management-role", "$None"
    );

    /** The resource part of a service setting ARN ahead of the setting id, which supplies the slash. */
    private static final String SERVICE_SETTING_RESOURCE = SsmResourceType.SERVICE_SETTING.stem();

    private final StorageBackend<String, Parameter> parameterStore;
    private final StorageBackend<String, List<ParameterHistory>> historyStore;
    private final StorageBackend<String, List<String>> documentPermissionStore;
    private final StorageBackend<String, SsmDocument> documentStore;
    private final StorageBackend<String, ServiceSetting> serviceSettingStore;
    private final StorageBackend<String, SsmAssociation> associationStore;
    private final StorageBackend<String, ParameterResourcePolicy> opsItemPolicyStore;
    private final int maxParameterHistory;
    private final RegionResolver regionResolver;
    private final Ec2ImageCatalog imageCatalog;
    private final SecretsManagerService secretsManager;
    private final SsmEventPublisher eventPublisher;
    private final KmsService kmsService;
    private StoredPolicyPrincipals policyPrincipals = StoredPolicyPrincipals.NONE;

    @Inject
    public SsmService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                      Ec2ImageCatalog imageCatalog, SecretsManagerService secretsManager,
                      SsmEventPublisher eventPublisher, KmsService kmsService) {
        this(
                storageFactory.create("ssm", "ssm-parameters.json",
                        new TypeReference<>() {
                        }),
                storageFactory.create("ssm", "ssm-history.json",
                        new TypeReference<>() {
                        }),
                storageFactory.create("ssm", "ssm-document-permissions.json",
                        new TypeReference<>() {
                        }),
                storageFactory.create("ssm", "ssm-documents.json",
                        new TypeReference<>() {
                        }),
                storageFactory.create("ssm", "ssm-service-settings.json",
                        new TypeReference<>() {
                        }),
                storageFactory.create("ssm", "ssm-associations.json",
                        new TypeReference<>() {
                        }),
                storageFactory.create("ssm", "ssm-ops-item-policies.json",
                        new TypeReference<>() {
                        }),
                config.services().ssm().maxParameterHistory(),
                regionResolver,
                imageCatalog,
                secretsManager,
                eventPublisher,
                kmsService
        );
    }

    /**
     * Package-private constructor for testing without CDI.
     */
    SsmService(StorageBackend<String, Parameter> parameterStore,
               StorageBackend<String, List<ParameterHistory>> historyStore,
               StorageBackend<String, List<String>> documentPermissionStore,
               int maxParameterHistory) {
        this(parameterStore, historyStore, documentPermissionStore, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), maxParameterHistory,
                new RegionResolver("us-east-1", "000000000000")); // partition-literal: test-shaped constructor default
    }

    /**
     * Package-private constructor for testing without CDI.
     */
    SsmService(StorageBackend<String, Parameter> parameterStore,
               StorageBackend<String, List<ParameterHistory>> historyStore,
               int maxParameterHistory) {
        this(parameterStore, historyStore, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), maxParameterHistory,
                new RegionResolver("us-east-1", "000000000000")); // partition-literal: test-shaped constructor default
    }

    SsmService(StorageBackend<String, Parameter> parameterStore,
               StorageBackend<String, List<ParameterHistory>> historyStore,
               StorageBackend<String, List<String>> documentPermissionStore,
               StorageBackend<String, SsmDocument> documentStore,
               StorageBackend<String, ServiceSetting> serviceSettingStore,
               int maxParameterHistory, RegionResolver regionResolver) {
        this(parameterStore, historyStore, documentPermissionStore, documentStore,
                serviceSettingStore, new InMemoryStorage<>(), maxParameterHistory, regionResolver);
    }

    SsmService(StorageBackend<String, Parameter> parameterStore,
               StorageBackend<String, List<ParameterHistory>> historyStore,
               StorageBackend<String, List<String>> documentPermissionStore,
               StorageBackend<String, SsmDocument> documentStore,
               StorageBackend<String, ServiceSetting> serviceSettingStore,
               StorageBackend<String, SsmAssociation> associationStore,
               int maxParameterHistory, RegionResolver regionResolver) {
        this(parameterStore, historyStore, documentPermissionStore, documentStore,
                serviceSettingStore, associationStore, maxParameterHistory, regionResolver, null, null);
    }

    /**
     * Package-private constructor for testing without CDI. A null image catalog means no
     * public parameters are answered.
     */
    SsmService(StorageBackend<String, Parameter> parameterStore,
               StorageBackend<String, List<ParameterHistory>> historyStore,
               StorageBackend<String, List<String>> documentPermissionStore,
               StorageBackend<String, SsmDocument> documentStore,
               StorageBackend<String, ServiceSetting> serviceSettingStore,
               StorageBackend<String, SsmAssociation> associationStore,
               int maxParameterHistory, RegionResolver regionResolver,
               Ec2ImageCatalog imageCatalog, SecretsManagerService secretsManager) {
        this(parameterStore, historyStore, documentPermissionStore, documentStore, serviceSettingStore,
                associationStore, maxParameterHistory, regionResolver, imageCatalog, secretsManager,
                new SsmEventPublisher(null, JacksonConfig.jsonMapper()));
    }

    SsmService(StorageBackend<String, Parameter> parameterStore,
               StorageBackend<String, List<ParameterHistory>> historyStore,
               StorageBackend<String, List<String>> documentPermissionStore,
               StorageBackend<String, SsmDocument> documentStore,
               StorageBackend<String, ServiceSetting> serviceSettingStore,
               StorageBackend<String, SsmAssociation> associationStore,
               int maxParameterHistory, RegionResolver regionResolver,
               Ec2ImageCatalog imageCatalog, SecretsManagerService secretsManager,
               SsmEventPublisher eventPublisher) {
        this(parameterStore, historyStore, documentPermissionStore, documentStore, serviceSettingStore,
                associationStore, maxParameterHistory, regionResolver, imageCatalog, secretsManager,
                eventPublisher, null);
    }

    /** A null KMS service stores SecureString values without a ciphertext. */
    SsmService(StorageBackend<String, Parameter> parameterStore,
               StorageBackend<String, List<ParameterHistory>> historyStore,
               StorageBackend<String, List<String>> documentPermissionStore,
               StorageBackend<String, SsmDocument> documentStore,
               StorageBackend<String, ServiceSetting> serviceSettingStore,
               StorageBackend<String, SsmAssociation> associationStore,
               int maxParameterHistory, RegionResolver regionResolver,
               Ec2ImageCatalog imageCatalog, SecretsManagerService secretsManager,
               SsmEventPublisher eventPublisher, KmsService kmsService) {
        this(parameterStore, historyStore, documentPermissionStore, documentStore, serviceSettingStore,
                associationStore, new InMemoryStorage<>(), maxParameterHistory, regionResolver, imageCatalog,
                secretsManager, eventPublisher, kmsService);
    }

    private SsmService(StorageBackend<String, Parameter> parameterStore,
                       StorageBackend<String, List<ParameterHistory>> historyStore,
                       StorageBackend<String, List<String>> documentPermissionStore,
                       StorageBackend<String, SsmDocument> documentStore,
                       StorageBackend<String, ServiceSetting> serviceSettingStore,
                       StorageBackend<String, SsmAssociation> associationStore,
                       StorageBackend<String, ParameterResourcePolicy> opsItemPolicyStore,
                       int maxParameterHistory, RegionResolver regionResolver,
                       Ec2ImageCatalog imageCatalog, SecretsManagerService secretsManager,
                       SsmEventPublisher eventPublisher, KmsService kmsService) {
        this.parameterStore = parameterStore;
        this.historyStore = historyStore;
        this.documentPermissionStore = documentPermissionStore;
        this.documentStore = documentStore;
        this.serviceSettingStore = serviceSettingStore;
        this.associationStore = associationStore;
        this.opsItemPolicyStore = opsItemPolicyStore;
        this.maxParameterHistory = maxParameterHistory;
        this.regionResolver = regionResolver;
        this.imageCatalog = imageCatalog;
        this.secretsManager = secretsManager;
        this.eventPublisher = eventPublisher;
        this.kmsService = kmsService;
        registerLegacyOwners();
    }

    @Inject
    void policyPrincipals(StoredPolicyPrincipals policyPrincipals) {
        this.policyPrincipals = policyPrincipals;
    }

    /**
     * A parameter saved before accounts kept their own, under a key with no account prefix, belongs to the account its
     * ARN names. A parameter's history carries no ARN and goes with its parameter, before it, so a stop between the two
     * leaves the parameter to say whose the rest is. History without such a parameter, documents and associations
     * stay the default account's. Service settings were first saved after accounts kept their own, so none is without
     * one.
     */
    private void registerLegacyOwners() {
        Function<Parameter, String> owner = parameter -> AwsArnUtils.accountOrDefault(parameter.getArn(), null);
        AccountAwareStorageBackend.moveLegacyFollowers(parameterStore, owner, historyStore, (key, parameter) -> key);
        AccountAwareStorageBackend.registerLegacyOwner(parameterStore, owner);
    }

    /**
     * Create or update a parameter.
     * Returns the version number.
     */
    public long putParameter(String name, String value, String type, String description, boolean overwrite, String region) {
        return putParameter(name, value, type, description, overwrite, null, region);
    }

    public long putParameter(String name, String value, String type, String description, boolean overwrite,
                             Map<String, String> tags, String region) {
        return putParameter(name, value, type, description, overwrite, tags, null, null, null, null, region);
    }

    public long putParameter(String name, String value, String type, String description,
                             boolean overwrite, Map<String, String> tags, String keyId, String allowedPattern,
                             String tier, List<JsonNode> policies, String region) {
        return putParameter(name, value, type, description, overwrite, tags, keyId, allowedPattern, tier, policies,
                null, region);
    }

    /**
     * Create or update a parameter, returning its version. As AWS does, surrounding spaces are removed from the
     * name before it is validated and stored. {@code lastModifiedUser} is the caller's ARN the new version reports
     * as its {@code LastModifiedUser}, or null for a write Floci makes itself.
     */
    public long putParameter(String name, String value, String type, String description,
                             boolean overwrite, Map<String, String> tags, String keyId, String allowedPattern,
                             String tier, List<JsonNode> policies, String lastModifiedUser, String region) {
        return putParameter(name, value, type, description, overwrite, tags, keyId, allowedPattern, tier, policies,
                null, lastModifiedUser, region);
    }

    /** As above, with the {@code DataType} of the request, null when it names none so an overwrite keeps the stored one. */
    public long putParameter(String name, String value, String type, String description,
                             boolean overwrite, Map<String, String> tags, String keyId, String allowedPattern,
                             String tier, List<JsonNode> policies, String dataType, String lastModifiedUser,
                             String region) {
        // Validation reads only the request, so it runs before the lock: an AllowedPattern match can take up
        // to ALLOWED_PATTERN_TIMEOUT_NANOS and must not stall other SSM writers.
        if (tier != null && !PARAMETER_TIERS.contains(tier)) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + tier + "' at 'tier' failed to satisfy constraint: "
                            + "Member must satisfy enum value set: [Standard, Advanced, Intelligent-Tiering]");
        }
        if (dataType != null && !PARAMETER_DATA_TYPES.contains(dataType)) {
            throw new AwsException("ValidationException", "The following data type is not supported: " + dataType
                    + " (Data type names are all lowercase.)", 400);
        }
        validateTagKeys(tags);
        name = withoutSurroundingSpaces(name);
        rejectInvalidName(name);
        return writeParameter(name, value, type, description, overwrite, tags, keyId, allowedPattern, tier, policies,
                dataType, lastModifiedUser, region, true);
    }

    /** The policies of a {@code Policies} text, which holds a JSON array, or null when there is no text. */
    public static List<JsonNode> parsePolicies(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        JsonNode parsed;
        try {
            parsed = JSON.readTree(text);
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", "Invalid policies input: " + e.getOriginalMessage(), 400);
        }
        if (!parsed.isArray()) {
            throw new AwsException("ValidationException", "Invalid policies input: expected a JSON array.", 400);
        }
        List<JsonNode> policies = new ArrayList<>();
        parsed.forEach(policies::add);
        return policies;
    }

    /**
     * Overwrites a parameter under the name it is stored with, without the name trimming and validation
     * {@code PutParameter} applies, so a CloudFormation rollback can restore a parameter stored before those checks.
     * That includes the tier value limit: a rollback puts back the value the parameter held, even one stored before
     * the limit was enforced, because refusing it would leave the stack unable to finish rolling back.
     * The parameter keeps the tier it has.
     * Returns the new version.
     */
    public long restoreParameter(String name, String value, String type, String description, String keyId,
                                 String allowedPattern, List<JsonNode> policies, String dataType, String region) {
        return writeParameter(name, value, type, description, true, null, keyId, allowedPattern, null, policies,
                dataType, null, region, false);
    }

    private long writeParameter(String name, String value, String type, String description,
                                boolean overwrite, Map<String, String> tags, String keyId, String allowedPattern,
                                String tier, List<JsonNode> policies, String dataType, String lastModifiedUser,
                                String region, boolean enforceValueLimit) {
        if (overwrite && tags != null && !tags.isEmpty()) {
            throw new AwsException("ValidationException",
                    "Invalid request: tags and overwrite can't be used together. To create a "
                            + "parameter with tags, please remove overwrite flag. To update tags for an "
                            + "existing parameter, please use AddTagsToResource or RemoveTagsFromResource.",
                    400);
        }

        // Terraform sends an empty AllowedPattern for every parameter; AWS treats it as no pattern.
        if (allowedPattern != null && allowedPattern.isEmpty()) {
            allowedPattern = null;
        }
        if (allowedPattern != null) {
            if (allowedPattern.length() > MAX_ALLOWED_PATTERN_LENGTH) {
                throw SmithyValidationErrors.validationException(
                        "Value at 'allowedPattern' failed to satisfy constraint: "
                                + "Member must have length less than or equal to " + MAX_ALLOWED_PATTERN_LENGTH);
            }
            Pattern pattern;
            try {
                pattern = Pattern.compile(allowedPattern);
            } catch (PatternSyntaxException e) {
                throw new AwsException("InvalidAllowedPatternException",
                        "The request doesn't meet the regular expression requirement.", 400);
            }
            boolean matches;
            try {
                // Both pattern and value come from the caller, so bound the backtracking a pattern can force.
                matches = pattern.matcher(new DeadlineCharSequence(value,
                        System.nanoTime() + ALLOWED_PATTERN_TIMEOUT_NANOS, "AllowedPattern timed out")).matches();
            } catch (IllegalStateException e) {
                throw new AwsException("InvalidAllowedPatternException",
                        "AllowedPattern took too long to evaluate against the parameter value.", 400);
            }
            if (!matches) {
                throw new AwsException("ParameterPatternMismatchException",
                        "Parameter value, cannot be validated against allowedPattern: " + allowedPattern, 400);
            }
        }

        Parameter stored;
        // Same monitor as the other synchronized SSM writers: the version read and the write are one step.
        synchronized (this) {
            stored = storeParameter(name, value, type, description, overwrite, tags, keyId, allowedPattern,
                    tier, policies, dataType, lastModifiedUser, region, enforceValueLimit);
        }
        // A new parameter starts at version 1, an overwrite never does.
        eventPublisher.parameterChanged(stored.getVersion() == 1 ? "Create" : "Update", stored, region);
        return stored.getVersion();
    }

    private Parameter storeParameter(String name, String value, String type, String description,
                                boolean overwrite, Map<String, String> tags, String keyId, String allowedPattern,
                                String tier, List<JsonNode> policies, String dataType, String lastModifiedUser,
                                String region, boolean enforceValueLimit) {
        String storageKey = regionKey(region, name);
        Parameter existing = parameterStore.get(storageKey).orElse(null);

        if (existing != null && !overwrite) {
            throw new AwsException("ParameterAlreadyExists",
                    "The parameter already exists. To overwrite this value, set the overwrite option in the request to true.",
                    400);
        }

        long version = (existing != null) ? existing.getVersion() + 1 : 1;

        String effectiveType = type;
        if (effectiveType == null) {
            // Type is not needed on an overwrite: the parameter keeps the type it has.
            effectiveType = existing != null && existing.getType() != null ? existing.getType() : "String";
        }
        Parameter parameter = new Parameter(name, value, effectiveType);
        parameter.setVersion(version);
        if (dataType != null) {
            parameter.setDataType(dataType);
        } else if (existing != null && existing.getDataType() != null) {
            parameter.setDataType(existing.getDataType());
        }
        parameter.setDescription(description);
        parameter.setKeyId(keyIdOf(parameter.getType(), keyId));
        parameter.setAllowedPattern(allowedPattern);
        // AWS keeps existing policies until new ones, or an empty list, are sent.
        if (policies == null) {
            parameter.setPolicies(existing != null ? existing.getPolicies() : null);
        } else {
            parameter.setPolicies(policies.isEmpty() ? null : List.copyOf(policies));
        }
        if (tier == null) {
            // UpdateServiceSetting stores any text, so only a tier name counts as the account's default.
            String accountDefault = getServiceSetting(DEFAULT_PARAMETER_TIER_SETTING, region).getSettingValue();
            // An overwrite keeps its stored tier, except that Intelligent-Tiering upgrades a Standard parameter
            // that needs it.
            if (PARAMETER_TIERS.contains(accountDefault)
                    && (existing == null || "Intelligent-Tiering".equals(accountDefault))) {
                tier = accountDefault;
            }
        }
        if ("Intelligent-Tiering".equals(tier)) {
            boolean advanced = (existing != null && "Advanced".equals(tierOf(existing)))
                    || parameter.getPolicies() != null
                    || ADVANCED_TIER_DATA_TYPES.contains(parameter.getDataType())
                    || characterCount(value) > STANDARD_TIER_MAX_VALUE_CHARS;
            tier = advanced ? "Advanced" : "Standard";
        }
        // AWS never moves an Advanced parameter back to Standard behind an overwrite that omits the tier
        // or asks for Intelligent-Tiering.
        parameter.setTier(tier != null ? tier : existing != null ? tierOf(existing) : "Standard");
        if (enforceValueLimit) {
            rejectValueOverTierLimit(parameter.getTier(), value);
        }
        parameter.setArn(parameterArn(name, region));
        parameter.setEncryptedValue(encryptedValueOf(parameter, region));
        parameter.setLastModifiedDate(Instant.now());
        parameter.setLastModifiedUser(lastModifiedUser);

        if (existing != null && existing.getTags() != null) {
            parameter.setTags(new HashMap<>(existing.getTags()));
        } else if (tags != null && !tags.isEmpty()) {
            parameter.setTags(new HashMap<>(tags));
        }
        if (existing != null && existing.getResourcePolicy() != null) {
            requireResourcePolicyEligible(parameter);
            parameter.setResourcePolicy(existing.getResourcePolicy());
        }

        parameterStore.put(storageKey, parameter);
        // A new parameter has no earlier values, whatever is left under its name.
        addHistory(storageKey, existing == null ? List.of() : historyStore.get(storageKey).orElse(List.of()),
                parameter);

        LOG.infov("Put parameter: {0} in region {1} (version {2})", name, region, version);
        return parameter;
    }

    /**
     * AWS encrypts a SecureString under its KMS key with the {@code PARAMETER_ARN} encryption context
     * and returns that ciphertext to a read without decryption. A key KMS cannot use, which AWS refuses
     * on PutParameter, leaves the parameter without one.
     */
    private String encryptedValueOf(Parameter parameter, String region) {
        if (kmsService == null || !"SecureString".equals(parameter.getType())) {
            return null;
        }
        try {
            byte[] ciphertext = kmsService.encrypt(parameter.getKeyId(),
                    parameter.getValue().getBytes(StandardCharsets.UTF_8), encryptionContext(parameter.getArn()),
                    region);
            return Base64.getEncoder().encodeToString(ciphertext);
        } catch (AwsException e) {
            LOG.warnv("Storing SecureString {0} without a ciphertext: KMS cannot encrypt under {1}: {2}",
                    parameter.getArn(), parameter.getKeyId(), e.getMessage());
            return null;
        }
    }

    /** The encryption context AWS encrypts and decrypts the SecureString values of a parameter with. */
    static Map<String, String> encryptionContext(String parameterArn) {
        return Map.of("PARAMETER_ARN", parameterArn);
    }

    /** The ARN of the caller's parameter {@code name} in {@code region}. */
    String parameterArn(String name, String region) {
        return regionResolver.buildArn("ssm", region, parameterResource(name));
    }

    /** AWS's form is {@code parameter/<name>} whether or not the name starts with a slash. */
    public static String parameterResource(String name) {
        return SsmResourceType.PARAMETER.stem() + (name.startsWith("/") ? name : "/" + name);
    }

    /** Reads on behalf of ECS task secrets, CodeBuild and CloudFormation ssm-secure, which decrypt and may pass an ARN. */
    public Parameter getParameter(String nameOrArn, String region) {
        return getParameter(parameterName(nameOrArn, region), true, region);
    }

    public Parameter getParameter(String nameOrArn, boolean withDecryption, String region) {
        if (nameOrArn != null && nameOrArn.startsWith(SECRET_REFERENCE_PREFIX)) {
            return secretReference(nameOrArn, withDecryption, region);
        }
        String name = parameterReadName(nameOrArn, region);
        return findParameter(name, region).orElseThrow(() -> {
            int separator = name == null ? -1 : name.lastIndexOf(':');
            if (separator > 0 && separator < name.length() - 1
                    && parameterStore.get(regionKey(region, name.substring(0, separator))).isPresent()) {
                return new AwsException("ParameterVersionNotFound",
                        "Systems Manager could not find version or label " + name.substring(separator + 1)
                                + " of " + name.substring(0, separator) + ". Verify the version and try again.", 400);
            }
            return new AwsException("ParameterNotFound", "Parameter " + name + " not found.", 400);
        });
    }

    /** A name AWS cannot answer, whatever the reason, is left out rather than failing the call. */
    public List<Parameter> getParameters(List<String> names, boolean withDecryption, String region) {
        List<Parameter> result = new ArrayList<>();
        for (String name : names) {
            try {
                result.add(getParameter(name, withDecryption, region));
            } catch (AwsException e) {
                LOG.debugv("GetParameters lists {0} as invalid: {1}", name, e.getMessage());
            }
        }
        return result;
    }

    /**
     * The resource IAM checks a reference read on: the secret's ARN, or for a secret that does not
     * exist, the ARN a GetSecretValue by that name is checked on, so a missing secret is refused too.
     * Null for a malformed name, which AWS rejects before it calls Secrets Manager.
     */
    String secretReferenceArn(String name, String region) {
        SecretReferenceName reference = SecretReferenceName.of(name);
        if (reference.malformed()) {
            return null;
        }
        String secretId = reference.secretId();
        try {
            return secretsManager.describeSecret(secretId, region).getArn();
        } catch (AwsException expected) {
            // No such secret: check the name instead, so the caller is refused either way.
            return regionResolver.buildArn("secretsmanager", region, SecretsManagerResourceType.SECRET.prefix() + secretId);
        }
    }

    /**
     * AWS answers {@code /aws/reference/secretsmanager/<secret-id>[:<version-id-or-label>]} with the
     * secret's value. The order of the checks and the error texts are what AWS sends, including the
     * missing slash and, for a secret that isn't there, Secrets Manager's own sentence at the end.
     */
    private Parameter secretReference(String name, boolean withDecryption, String region) {
        SecretReferenceName reference = SecretReferenceName.of(name);
        String secretId = reference.secretId();
        String selector = reference.selector();
        if (reference.malformed()) {
            throw new AwsException("ValidationException", "Invalid parameter name. Please use correct syntax "
                    + "for referencing a version/label  <name>:<version/label>", 400);
        }
        if (!withDecryption) {
            throw new AwsException("ValidationException",
                    "WithDecryption flag must be True for retrieving a Secret Manager secret.", 400);
        }
        Secret secret = null;
        SecretVersion version;
        try {
            secret = secretsManager.describeSecret(secretId, region);
            boolean byId = selector != null && secret.getVersions().containsKey(selector);
            // By the ARN just described, so a secret replaced in between is not found rather than read.
            // A miss still falls back to a secret named like the ARN's last part ("app-AbCdEf"), a
            // name AWS warns against, so that fallback is deliberately not guarded here.
            version = secretsManager.getSecretValue(secret.getArn(), byId ? selector : null,
                    byId ? null : selector, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                throw new AwsException("ParameterNotFound", "An error occurred (ParameterNotFound) when referencing "
                        + "Secrets Manager: Secret " + name.substring(1) + " not found."
                        + (secret == null ? " " + e.getMessage() : ""), 400);
            }
            throw new AwsException("ValidationException", "Invalid Request to Secrets Manager", 400);
        }
        Parameter parameter = new Parameter(SECRET_REFERENCE_PREFIX + secretId, version.getSecretString(), "SecureString");
        parameter.setVersion(0);
        parameter.setArn(secret.getArn());
        parameter.setLastModifiedDate(version.getCreatedDate());
        parameter.setDataType(null);
        parameter.setSelector(selector == null ? null : ":" + selector);
        parameter.setSourceResult(sourceResult(secret, version));
        parameter.setSecretVersionId(version.getVersionId());
        return parameter;
    }

    /** A secret a parameter read answers with, as the GetSecretValue Parameter Store makes for it names it. */
    record SecretRead(String secretId, String versionId, String versionStage) {
    }

    /**
     * The secret {@link #getParameter(String, String)} answers {@code nameOrArn} with; empty for a parameter, and for
     * a malformed reference, which AWS rejects before it calls Secrets Manager.
     */
    Optional<SecretRead> secretRead(String nameOrArn, String region) {
        String name = parameterName(nameOrArn, region);
        if (name == null || !name.startsWith(SECRET_REFERENCE_PREFIX)) {
            return Optional.empty();
        }
        SecretReferenceName reference = SecretReferenceName.of(name);
        if (reference.malformed()) {
            return Optional.empty();
        }
        String selector = reference.selector();
        boolean byId;
        try {
            byId = selector != null
                    && secretsManager.describeSecret(reference.secretId(), region).getVersions().containsKey(selector);
        } catch (AwsException missing) {
            // Whether the reader may learn that there is no such secret is for the check of this read to decide.
            byId = false;
        }
        return Optional.of(new SecretRead(reference.secretId(), byId ? selector : null, byId ? null : selector));
    }

    /** The secret id and the version id or staging label after the first colon, if any. */
    private record SecretReferenceName(String secretId, String selector) {
        static SecretReferenceName of(String name) {
            String reference = name.substring(SECRET_REFERENCE_PREFIX.length());
            int colon = reference.indexOf(':');
            return colon < 0 ? new SecretReferenceName(reference, null)
                    : new SecretReferenceName(reference.substring(0, colon), reference.substring(colon + 1));
        }

        /** A trailing colon or a second one, which AWS rejects before anything else. */
        boolean malformed() {
            return selector != null && (selector.isEmpty() || selector.contains(":"));
        }
    }

    /**
     * AWS's GetSecretValue result the way SSM serializes it: Gson's field names, order and default
     * US date format in UTC, with null fields left out.
     */
    private static String sourceResult(Secret secret, SecretVersion version) {
        ObjectNode result = JsonNodeFactory.instance.objectNode()
                .put("ARN", secret.getArn())
                .put("name", secret.getName())
                .put("versionId", version.getVersionId());
        if (version.getSecretString() != null) {
            result.put("secretString", version.getSecretString());
        }
        // AWS dumps a binary secret's ByteBuffer internals here; left out until a caller reads them.
        if (version.getVersionStages() != null) {
            ArrayNode stages = result.putArray("versionStages");
            version.getVersionStages().forEach(stages::add);
        }
        return result.put("createdDate", SOURCE_RESULT_DATE.format(version.getCreatedDate())).toString();
    }

    /**
     * AWS reserves the {@code aws} and {@code ssm} namespaces, with or without a leading slash
     * and regardless of case, so an account can never write over a public parameter. The rule
     * keys on the first path segment rather than a bare prefix, so a name such as
     * {@code ssm-auto-stack-Param-ABC}, which CloudFormation generates for a stack whose name
     * starts with ssm, is still accepted. A name holding anything but letters, numbers, {@code .-_} and the
     * {@code /} separator, such as an interior space or the colon that starts a read's version or label selector,
     * is rejected with the same message.
     */
    private static void rejectInvalidName(String name) {
        String bare = name == null ? "" : name.startsWith("/") ? name.substring(1) : name;
        String lower = bare.toLowerCase(Locale.ROOT);
        if (lower.equals("aws") || lower.equals("ssm") // partition-literal: reserved name prefix
                || lower.startsWith("aws/") || lower.startsWith("ssm/")
                || name == null || !PARAMETER_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("ValidationException",
                    "Parameter name: can't be prefixed with \"aws\" or \"ssm\" (case-insensitive). "
                            + PARAMETER_NAME_FORMAT_RULE, 400);
        }
    }

    private Optional<Parameter> findParameter(String name, String region) {
        Optional<Parameter> stored = parameterStore.get(regionKey(region, name));
        if (stored.isPresent()) {
            return stored;
        }
        Optional<Parameter> selected = findSelectedVersion(name, region);
        if (selected.isPresent()) {
            return selected;
        }
        return publicParameter(name, region);
    }

    /**
     * A read may name a version or label as {@code name:version} or {@code name:label}. A
     * parameter name cannot contain a colon, so the last one always starts the selector. The
     * answer is a copy built from the history entry: it carries the base name and the selector
     * as AWS returns them, and nothing is written back.
     */
    private Optional<Parameter> findSelectedVersion(String name, String region) {
        int separator = name == null ? -1 : name.lastIndexOf(':');
        if (separator <= 0 || separator == name.length() - 1) {
            return Optional.empty();
        }
        String baseName = name.substring(0, separator);
        String selector = name.substring(separator + 1);
        String storageKey = regionKey(region, baseName);
        Optional<Parameter> current = parameterStore.get(storageKey);
        if (current.isEmpty()) {
            return Optional.empty();
        }
        boolean isVersion = selector.chars().allMatch(Character::isDigit);
        // A label is unique across parameter versions because attaching it moves it from any prior version.
        return historyStore.get(storageKey).orElse(List.of()).stream()
                .filter(h -> isVersion
                        ? String.valueOf(h.getVersion()).equals(selector)
                        : h.getLabels() != null && h.getLabels().contains(selector))
                .max(Comparator.comparingLong(ParameterHistory::getVersion))
                .map(h -> {
                    Parameter parameter = historicalParameter(current.get(), h);
                    parameter.setSelector(":" + selector);
                    return parameter;
                });
    }

    private static Parameter historicalParameter(Parameter current, ParameterHistory history) {
        Parameter parameter = new Parameter(current.getName(), history.getValue(), history.getType());
        parameter.setEncryptedValue(history.getEncryptedValue());
        parameter.setVersion(history.getVersion());
        parameter.setDescription(history.getDescription());
        parameter.setLastModifiedDate(history.getLastModifiedDate());
        // Older stored history has no KeyId; only the current version can recover it reliably.
        parameter.setKeyId(history.getKeyId() != null ? history.getKeyId()
                : history.getVersion() == current.getVersion() ? current.getKeyId() : null);
        parameter.setArn(current.getArn());
        parameter.setDataType(history.getDataType() != null ? history.getDataType() : current.getDataType());
        return parameter;
    }

    /**
     * AWS publishes read-only AMI id parameters under {@code /aws/service/} in every account
     * with no setup, so a read of one of those names is answered from the EC2 image catalog.
     * Nothing is written: like on AWS the parameter is not the account's own, so it never
     * shows up in DescribeParameters or GetParameterHistory. Any other name under the prefix
     * is still ParameterNotFound.
     */
    private Optional<Parameter> publicParameter(String name, String region) {
        if (imageCatalog == null || name == null || !name.startsWith(PUBLIC_PARAMETER_PREFIX)) {
            return Optional.empty();
        }
        boolean eksReleaseVersion = name.startsWith(EksAmiReleaseVersions.OPTIMIZED_AMI_PARAMETER_PREFIX)
                && name.endsWith(EKS_RECOMMENDED_RELEASE_VERSION);
        // A custom catalog may name a Kubernetes version Floci has no node image for, and so no patch version.
        if (eksReleaseVersion && !EksAmiReleaseVersions.supports(eksKubernetesVersion(name))) {
            return Optional.empty();
        }
        return imageCatalog.findByPublicParameterName(name).map(image -> {
            String value = image.imageId;
            if (name.startsWith(ECS_AL2023_RECOMMENDED)
                    || name.startsWith(ECS_AL2023_ARM64_RECOMMENDED)) {
                ObjectNode metadata = JsonNodeFactory.instance.objectNode();
                metadata.put("schema_version", 1);
                metadata.put("image_name", image.name);
                metadata.put("image_id", image.imageId);
                metadata.put("os", "Amazon Linux 2023");
                // The catalog image is synthetic; do not claim an installed ECS agent or runtime version.
                metadata.put("ecs_agent_version", "unknown");
                metadata.put("ecs_runtime_version", "unknown");
                String recommendedName = name.startsWith(ECS_AL2023_ARM64_RECOMMENDED)
                        ? ECS_AL2023_ARM64_RECOMMENDED : ECS_AL2023_RECOMMENDED;
                value = name.equals(recommendedName) ? metadata.toString()
                        : JsonNodes.asText(metadata.required(name.substring(recommendedName.length() + 1)));
            }
            if (eksReleaseVersion) {
                value = EksAmiReleaseVersions.of(eksKubernetesVersion(name), image.creationDate);
            }
            Parameter parameter = new Parameter(name, value, "String");
            parameter.setArn(AwsArnUtils.Arn.of("ssm", region, "", parameterResource(name)).toString());
            parameter.setLastModifiedDate(Instant.parse(image.creationDate));
            return parameter;
        });
    }

    private static String eksKubernetesVersion(String name) {
        return name.substring(EksAmiReleaseVersions.OPTIMIZED_AMI_PARAMETER_PREFIX.length()).split("/")[0];
    }

    public List<Parameter> getParametersByPath(String path, boolean recursive,
                                              List<ParameterStringFilter> filters, String region) {
        filters.forEach(SsmService::validateGetParametersByPathFilter);
        List<ParameterStringFilter> matchingFilters = filters.stream().filter(filter -> !"Label".equals(filter.key())).toList();
        List<ParameterStringFilter> labelFilters = filters.stream().filter(filter -> "Label".equals(filter.key())).toList();
        if (labelFilters.isEmpty()) {
            return getParametersByPath(path, recursive, region).stream()
                    .filter(parameter -> matchingFilters.stream().allMatch(filter -> matchesParameterFilter(parameter, filter)))
                    .toList();
        }
        // Labels belong to versions, so matching only the latest parameter would lose older releases.
        return getParametersByPath(path, recursive, region).stream()
                .flatMap(parameter -> historyStore.get(regionKey(region, parameter.getName())).orElse(List.of()).stream()
                        .filter(history -> history.getLabels() != null && labelFilters.stream().allMatch(filter ->
                                filter.values().stream().anyMatch(history.getLabels()::contains)))
                        .map(history -> historicalParameter(parameter, history))
                        .filter(history -> matchingFilters.stream().allMatch(filter -> matchesParameterFilter(history, filter))))
                .toList();
    }

    public List<Parameter> getParametersByPath(String path, boolean recursive, String region) {
        String normalizedPath = path.endsWith("/") ? path : path + "/";
        String prefix = region + "::";

        List<Parameter> result = new ArrayList<>(parameterStore.scan(key -> {
            if (!key.startsWith(prefix)) {
                return false;
            }
            return underPath(key.substring(prefix.length()), normalizedPath, recursive);
        }));
        if (imageCatalog != null) {
            // The public names answer to the same path and Recursive rules as stored ones, so a
            // recursive query on an ancestor such as /aws lists them too.
            for (String name : imageCatalog.publicParameterNames()) {
                if (underPath(name, normalizedPath, recursive)) {
                    publicParameter(name, region).ifPresent(result::add);
                }
            }
        }
        return result;
    }

    private static boolean underPath(String paramName, String normalizedPath, boolean recursive) {
        if (!paramName.startsWith(normalizedPath)) {
            return false;
        }
        if (recursive) {
            return true;
        }
        return !paramName.substring(normalizedPath.length()).contains("/");
    }

    public void deleteParameter(String name, String region) {
        String storageKey = regionKey(region, name);
        Parameter removed;
        synchronized (this) {
            removed = parameterStore.get(storageKey).orElseThrow(() ->
                    new AwsException("ParameterNotFound", "Parameter " + name + " not found.", 400));
            parameterStore.delete(storageKey);
            historyStore.delete(storageKey);
        }
        eventPublisher.parameterChanged("Delete", removed, region);
        LOG.infov("Deleted parameter: {0}", name);
    }

    public List<String> deleteParameters(List<String> names, String region) {
        List<String> deleted = new ArrayList<>();
        List<Parameter> removed = new ArrayList<>();
        synchronized (this) {
            for (String name : names) {
                String storageKey = regionKey(region, name);
                Optional<Parameter> parameter = parameterStore.get(storageKey);
                if (parameter.isPresent()) {
                    parameterStore.delete(storageKey);
                    historyStore.delete(storageKey);
                    deleted.add(name);
                    removed.add(parameter.get());
                }
            }
        }
        removed.forEach(parameter -> eventPublisher.parameterChanged("Delete", parameter, region));
        return deleted;
    }

    public List<ParameterHistory> getParameterHistory(String name, String region) {
        String storageKey = regionKey(region, name);
        if (parameterStore.get(storageKey).isEmpty()) {
            throw new AwsException("ParameterNotFound",
                    "Parameter " + name + " not found.", 400);
        }
        return historyStore.get(storageKey).orElse(Collections.emptyList());
    }

    public List<Parameter> describeParameters(String region) {
        return describeParameters(List.of(), region);
    }

    /**
     * Lists the region's own parameters that pass every filter: filters combine with AND, the
     * values of one filter with OR. A key or option AWS rejects is an error rather than being
     * skipped, because dropping a filter silently widens the result.
     */
    public List<Parameter> describeParameters(List<ParameterStringFilter> filters, String region) {
        filters.forEach(SsmService::validateDescribeParametersFilter);
        String prefix = region + "::";
        return parameterStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(p -> filters.stream().allMatch(f -> matchesParameterFilter(p, f)))
                .toList();
    }

    private static void validateDescribeParametersFilter(ParameterStringFilter filter) {
        String key = filter.key();
        boolean tag = key != null && key.startsWith("tag:") && key.length() > "tag:".length();
        // Set.of rejects a null lookup, so an absent key is checked before the membership test.
        if (!tag && (key == null || !DESCRIBE_PARAMETERS_FILTER_KEYS.contains(key))) {
            throw invalidFilterKey();
        }
        if (filter.option() != null) {
            Set<String> options = "Path".equals(key) ? Set.of("Recursive", "OneLevel")
                    : "Name".equals(key) ? Set.of("Equals", "BeginsWith", "Contains")
                    : Set.of("Equals", "BeginsWith");
            if (!options.contains(filter.option())) {
                throw invalidFilterOption();
            }
        }
        // Every key but a tag needs at least one value, and a path value must be absolute.
        boolean invalidValues = !tag && filter.values().isEmpty()
                || "Path".equals(key) && filter.values().stream().anyMatch(v -> !v.startsWith("/"));
        if (invalidValues) {
            throw new AwsException("InvalidFilterValue",
                    "The filter value isn't valid. Verify the value and try again.", 400);
        }
    }

    private static void validateGetParametersByPathFilter(ParameterStringFilter filter) {
        String key = filter.key();
        if (key == null || !GET_PARAMETERS_BY_PATH_FILTER_KEYS.contains(key)) {
            throw invalidFilterKey();
        }
        if (!"Label".equals(key)) {
            validateDescribeParametersFilter(filter);
            return;
        }
        if (filter.option() != null && !"Equals".equals(filter.option())) {
            throw invalidFilterOption();
        }
        if (filter.values().isEmpty()) {
            throw new AwsException("InvalidFilterValue",
                    "The filter value isn't valid. Verify the value and try again.", 400);
        }
    }

    /** The refusal of a filter key an SSM list operation does not take. */
    static AwsException invalidFilterKey() {
        return new AwsException("InvalidFilterKey", "The specified key isn't valid.", 400);
    }

    private static AwsException invalidFilterOption() {
        return new AwsException("InvalidFilterOption",
                "The specified filter option isn't valid. Valid options are Equals and BeginsWith. "
                        + "For Path filter, valid options are Recursive and OneLevel.", 400);
    }

    private static boolean matchesParameterFilter(Parameter parameter, ParameterStringFilter filter) {
        String key = filter.key();
        if (key.startsWith("tag:")) {
            String tagValue = parameter.getTags() == null ? null
                    : parameter.getTags().get(key.substring("tag:".length()));
            // A tag filter without values matches any parameter carrying the tag key.
            return tagValue != null && (filter.values().isEmpty() || matchesAny(tagValue, filter));
        }
        if ("Path".equals(key)) {
            boolean recursive = "Recursive".equals(filter.option());
            return filter.values().stream().anyMatch(path ->
                    underPath(parameter.getName(), path.endsWith("/") ? path : path + "/", recursive));
        }
        String actual = switch (key) {
            case "Name" -> parameter.getName();
            case "Type" -> parameter.getType();
            case "DataType" -> parameter.getDataType();
            case "Tier" -> tierOf(parameter);
            case "KeyId" -> keyIdOf(parameter);
            default -> null;
        };
        return actual != null && matchesAny(actual, filter);
    }

    /** The account the current request acts in; parameter storage is partitioned by it. */
    String accountId() {
        return regionResolver.getAccountId();
    }

    private static int characterCount(String value) {
        return value.codePointCount(0, value.length());
    }

    private static void rejectValueOverTierLimit(String tier, String value) {
        boolean advanced = "Advanced".equals(tier);
        int limit = advanced ? ADVANCED_TIER_MAX_VALUE_CHARS : STANDARD_TIER_MAX_VALUE_CHARS;
        if (characterCount(value) > limit) {
            throw new AwsException("ValidationException", advanced
                    ? "The specified parameter value is too large. Advanced-tier parameters support a maximum"
                            + " parameter value of " + limit + " characters."
                    : "Standard tier parameters support a maximum parameter value of " + limit
                            + " characters. To create a larger parameter value, upgrade the parameter to use"
                            + " the advanced-parameter tier. For more information, see"
                            + " https://docs.aws.amazon.com/systems-manager/latest/userguide/"
                            + "parameter-store-advanced-parameters.html", 400);
        }
    }

    /** Parameters stored before Floci kept a tier are Standard, as AWS defaults them. */
    static String tierOf(Parameter parameter) {
        return parameter.getTier() != null ? parameter.getTier() : "Standard";
    }

    /** A SecureString put without a KeyId is encrypted with the AWS managed key. */
    static String keyIdOf(Parameter parameter) {
        return keyIdOf(parameter.getType(), parameter.getKeyId());
    }

    static String keyIdOf(String type, String keyId) {
        if (!"SecureString".equals(type)) {
            return null;
        }
        return keyId != null ? keyId : DEFAULT_SSM_KEY_ID;
    }

    private static boolean matchesAny(String actual, ParameterStringFilter filter) {
        String option = filter.option() == null ? "Equals" : filter.option();
        return filter.values().stream().anyMatch(value -> switch (option) {
            case "BeginsWith" -> actual.startsWith(value);
            case "Contains" -> actual.contains(value);
            default -> actual.equals(value);
        });
    }

    public record LabelParameterVersionResult(long parameterVersion, List<String> invalidLabels) {}

    public LabelParameterVersionResult labelParameterVersion(String name, Long parameterVersion,
                                                             List<String> labels, String region) {
        List<Runnable> events = new ArrayList<>();
        LabelParameterVersionResult result = applyLabels(name, parameterVersion, labels, region, events);
        events.forEach(Runnable::run);
        return result;
    }

    /** Collects the events instead of publishing them: EventBridge delivers to targets while it runs. */
    private synchronized LabelParameterVersionResult applyLabels(String name, Long parameterVersion,
                                                                 List<String> labels, String region,
                                                                 List<Runnable> events) {
        validateLabelList(labels);

        String storageKey = regionKey(region, name);
        Parameter current = parameterStore.get(storageKey).orElseThrow(() ->
                new AwsException("ParameterNotFound", "Parameter " + name + " not found.", 400));

        long targetVersion = parameterVersion == null
                ? current.getVersion()
                : parameterVersion;

        List<ParameterHistory> existingHistory = historyStore.get(storageKey).orElse(List.of());
        List<ParameterHistory> updatedHistory = new ArrayList<>(existingHistory.size());

        ParameterHistory targetCopy = null;
        for (ParameterHistory h : existingHistory) {
            ParameterHistory copy = new ParameterHistory(h);
            if (copy.getVersion() == targetVersion) {
                targetCopy = copy;
            }
            updatedHistory.add(copy);
        }

        if (targetCopy == null) {
            throw new AwsException("ParameterVersionNotFound",
                    "Parameter version " + targetVersion + " not found.", 400);
        }

        List<String> invalidLabels = new ArrayList<>();
        List<String> validLabels = new ArrayList<>();
        if (labels != null) {
            for (String label : labels) {
                if (isValidLabel(label)) {
                    if (!validLabels.contains(label)) {
                        validLabels.add(label);
                    }
                } else {
                    if (!invalidLabels.contains(label)) {
                        invalidLabels.add(label);
                    }
                }
            }
        }

        List<String> targetLabels = targetCopy.getLabels() != null
                ? new ArrayList<>(targetCopy.getLabels())
                : new ArrayList<>();

        int newLabelCount = targetLabels.size();
        Map<String, String> fromVersions = new LinkedHashMap<>();
        for (String validLabel : validLabels) {
            if (!targetLabels.contains(validLabel)) {
                newLabelCount++;
                fromVersions.put(validLabel, "");
            }
        }
        if (newLabelCount > 10) {
            throw new AwsException("ParameterVersionLabelLimitExceeded",
                    "The parameter version already has the maximum number of labels (10).", 400);
        }

        for (ParameterHistory h : updatedHistory) {
            if (h.getVersion() != targetVersion && h.getLabels() != null) {
                for (String label : h.getLabels()) {
                    fromVersions.computeIfPresent(label, (key, from) -> String.valueOf(h.getVersion()));
                }
                List<String> otherLabels = new ArrayList<>(h.getLabels());
                if (otherLabels.removeAll(validLabels)) {
                    h.setLabels(otherLabels);
                }
            }
        }

        for (String validLabel : validLabels) {
            if (!targetLabels.contains(validLabel)) {
                targetLabels.add(validLabel);
            }
        }
        targetCopy.setLabels(targetLabels);

        historyStore.put(storageKey, updatedHistory);
        ParameterHistory labelled = targetCopy;
        fromVersions.forEach((label, from) ->
                events.add(() -> eventPublisher.labelChanged(current.getArn(), labelled, label, from, region)));
        LOG.infov("Labeled parameter {0} version {1} with labels {2}", name, targetVersion, validLabels);
        return new LabelParameterVersionResult(targetVersion, invalidLabels);
    }

    public LabelParameterVersionResult labelParameterVersion(String name, long parameterVersion,
                                                             List<String> labels, String region) {
        return labelParameterVersion(name, Long.valueOf(parameterVersion), labels, region);
    }

    public record UnlabelParameterVersionResult(List<String> removedLabels, List<String> invalidLabels) {}

    /**
     * Detaches labels from one version. A label that is not on that version, including one
     * attached to a different version, is reported in {@code invalidLabels} and left in place.
     * As on AWS, {@code removedLabels} follows the order the labels are stored on the version,
     * {@code invalidLabels} the order of the request, and error messages echo the name as sent
     * although the lookup ignores surrounding whitespace.
     */
    public UnlabelParameterVersionResult unlabelParameterVersion(String name, long parameterVersion,
                                                                List<String> labels, String region) {
        List<Runnable> events = new ArrayList<>();
        UnlabelParameterVersionResult result = removeLabels(name, parameterVersion, labels, region, events);
        events.forEach(Runnable::run);
        return result;
    }

    /** Collects the event instead of publishing it, as {@link #applyLabels} does. */
    private synchronized UnlabelParameterVersionResult removeLabels(String name, long parameterVersion,
                                                                    List<String> labels, String region,
                                                                    List<Runnable> events) {
        validateLabelList(labels);
        String trimmed = name.strip();
        if (AwsArnUtils.isArn(trimmed)) {
            throw new AwsException("ValidationException", "Parameter ARN is not supported for this operation.", 400);
        }
        String bare = trimmed.startsWith("/") ? trimmed.substring(1) : trimmed;
        String lower = bare.toLowerCase(Locale.ROOT);
        if (!UNLABEL_NAME_PATTERN.matcher(trimmed).matches() || lower.startsWith("ssm")) {
            throw new AwsException("ValidationException",
                    "Parameter name: can't be prefixed with \"ssm\" (case-insensitive). "
                            + PARAMETER_NAME_FORMAT_RULE, 400);
        }
        if (lower.startsWith("aws")) { // partition-literal: reserved parameter name prefix
            throw new AwsException("AccessDeniedException",
                    "No access to reserved parameter name: " + bare + ".", 400);
        }

        String storageKey = regionKey(region, trimmed);
        Parameter current = parameterStore.get(storageKey).orElseThrow(() ->
                new AwsException("ParameterNotFound", "Parameter " + name + " not found.", 400));

        List<ParameterHistory> existingHistory = historyStore.get(storageKey).orElse(List.of());
        List<ParameterHistory> updatedHistory = new ArrayList<>(existingHistory.size());
        ParameterHistory targetCopy = null;
        for (ParameterHistory h : existingHistory) {
            ParameterHistory copy = new ParameterHistory(h);
            if (copy.getVersion() == parameterVersion) {
                targetCopy = copy;
            }
            updatedHistory.add(copy);
        }
        if (targetCopy == null) {
            throw new AwsException("ParameterVersionNotFound",
                    "Systems Manager could not find version " + parameterVersion + " of " + name
                            + ". Verify the version and try again.", 400);
        }

        List<String> targetLabels = targetCopy.getLabels() != null
                ? new ArrayList<>(targetCopy.getLabels())
                : new ArrayList<>();
        Set<String> requested = new LinkedHashSet<>(labels);
        List<String> removedLabels = targetLabels.stream().filter(requested::contains).toList();
        List<String> invalidLabels = requested.stream().filter(l -> !targetLabels.contains(l)).toList();

        if (!removedLabels.isEmpty()) {
            targetLabels.removeAll(requested);
            targetCopy.setLabels(targetLabels);
            historyStore.put(storageKey, updatedHistory);
            ParameterHistory unlabelled = targetCopy;
            events.add(() -> eventPublisher.labelsRemoved(current.getArn(), unlabelled, removedLabels, region));
            LOG.infov("Removed labels {0} from parameter {1} version {2}", removedLabels, trimmed, parameterVersion);
        }
        return new UnlabelParameterVersionResult(removedLabels, invalidLabels);
    }

    private static void validateLabelList(List<String> labels) {
        String violation = labelListViolation(labels);
        if (violation != null) {
            throw validationErrors(List.of(violation));
        }
    }

    /**
     * The constraint a {@code ParameterLabelList} breaks, worded as AWS words it, or null. AWS
     * renders the list with Java's {@code List.toString}, so {@code [""]} reads {@code '[]'}.
     */
    static String labelListViolation(List<String> labels) {
        if (labels == null) {
            return SmithyValidationErrors.notNull("labels");
        }
        String prefix = "Value '" + labels + "' at 'labels' failed to satisfy constraint: ";
        if (labels.isEmpty()) {
            return prefix + "Member must have length greater than or equal to 1";
        }
        if (labels.size() > 10) {
            return prefix + "Member must have length less than or equal to 10";
        }
        boolean memberOutOfRange = labels.stream()
                .anyMatch(label -> label == null || label.isEmpty() || label.length() > 100);
        if (memberOutOfRange) {
            return prefix + "Member must satisfy constraint: [Member must have length less than or equal to 100, "
                    + "Member must have length greater than or equal to 1]";
        }
        return null;
    }

    static AwsException validationErrors(List<String> violations) {
        return SmithyValidationErrors.validationException(violations);
    }

    private static boolean isValidLabel(String label) {
        if (label == null || label.isEmpty() || label.length() > 100) {
            return false;
        }
        if (Character.isDigit(label.charAt(0))) {
            return false;
        }
        String lower = label.toLowerCase(Locale.ROOT);
        if (lower.startsWith("aws") || lower.startsWith("ssm")) {
            return false;
        }
        for (int i = 0; i < label.length(); i++) {
            char c = label.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_')) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code AddTagsToResource} on the resource of {@code resourceType}: a document by its name, an
     * association by its ID, and a parameter by its name or ARN.
     */
    public synchronized void addTagsToResource(String resourceType, String resourceId, Map<String, String> tags,
                                               String region) {
        validateTagKeys(tags);
        if (!updateTags(resourceType, resourceId, region, current -> current.putAll(tags))) {
            addTagsToResource(resourceId, tags, region);
        }
    }

    /** {@code ListTagsForResource} on the resource of {@code resourceType}. */
    public Map<String, String> listTagsForResource(String resourceType, String resourceId, String region) {
        return switch (resourceType) {
            case "Document" -> taggableDocument(resourceId, region).getTags();
            case "Association" -> taggableAssociation(resourceId, region).getTags();
            default -> listTagsForResource(resourceId, region);
        };
    }

    /** {@code RemoveTagsFromResource} on the resource of {@code resourceType}; a key it lacks is ignored. */
    public synchronized void removeTagsFromResource(String resourceType, String resourceId, List<String> tagKeys,
                                                    String region) {
        if (!updateTags(resourceType, resourceId, region, current -> tagKeys.forEach(current::remove))) {
            removeTagsFromResource(resourceId, tagKeys, region);
        }
    }

    /**
     * Applies {@code change} to a copy of the tags of the document or association {@code resourceId} names, puts the
     * copy in place of the held map and stores it; {@code false}, changing nothing, for any other
     * {@code resourceType}.
     */
    private boolean updateTags(String resourceType, String resourceId, String region,
                               Consumer<Map<String, String>> change) {
        String storageKey = regionKey(region, resourceId);
        switch (resourceType) {
            case "Document" -> {
                SsmDocument document = taggableDocument(resourceId, region);
                // A store that refuses the write leaves the document the tags it had: IAM reads them.
                Map<String, String> previous = document.getTags();
                Map<String, String> updated = new LinkedHashMap<>(previous);
                change.accept(updated);
                document.setTags(updated);
                TagCommits.put(documentStore, storageKey, document, previous, document::setTags);
            }
            case "Association" -> {
                SsmAssociation association = taggableAssociation(resourceId, region);
                Map<String, String> previous = association.getTags();
                Map<String, String> updated = new LinkedHashMap<>(previous);
                change.accept(updated);
                association.setTags(updated);
                TagCommits.put(associationStore, storageKey, association, previous, association::setTags);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private SsmDocument taggableDocument(String name, String region) {
        return documentStore.get(regionKey(region, name)).orElseThrow(() -> resourceNotFound(name));
    }

    private SsmAssociation taggableAssociation(String associationId, String region) {
        return associationStore.get(regionKey(region, associationId)).orElseThrow(() -> resourceNotFound(associationId));
    }

    private static AwsException resourceNotFound(String resourceId) {
        return new AwsException("InvalidResourceId", "Resource " + resourceId + " not found.", 400);
    }

    public synchronized void addTagsToResource(String resourceId, Map<String, String> tags, String region) {
        validateTagKeys(tags);
        String storageKey = regionKey(region, parameterTagName(resourceId, region));
        Parameter param = parameterStore.get(storageKey)
                .orElseThrow(() -> new AwsException("InvalidResourceId",
                        "Resource " + resourceId + " not found.", 400));

        // A store that refuses the write leaves the parameter the tags it had: IAM reads them.
        Map<String, String> previous = param.getTags();
        param.setTags(TagCommits.with(previous, tags));
        TagCommits.put(parameterStore, storageKey, param, previous, param::setTags);
        LOG.debugv("Added tags to parameter: {0}", resourceId);
    }

    /**
     * Removes leading and trailing ASCII spaces. Other whitespace is preserved for the operation's validation.
     */
    public static String withoutSurroundingSpaces(String name) {
        if (name == null) {
            return null;
        }
        int start = 0;
        int end = name.length();
        while (start < end && name.charAt(start) == ' ') {
            start++;
        }
        while (end > start && name.charAt(end - 1) == ' ') {
            end--;
        }
        return name.substring(start, end);
    }

    /**
     * The key constraint AWS checks before any lookup, naming the offending key by its 1-based
     * position in the request's {@code Tags} list.
     */
    public static void validateTagKeys(Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        int position = 0;
        for (String key : tags.keySet()) {
            position++;
            String constraint;
            if (key.isEmpty()) {
                constraint = "Member must have length greater than or equal to 1";
            } else if (key.codePointCount(0, key.length()) > MAX_TAG_KEY_LENGTH) {
                constraint = "Member must have length less than or equal to " + MAX_TAG_KEY_LENGTH;
            } else if (!TAG_KEY_PATTERN.matcher(key).matches()) {
                constraint = "Member must satisfy regular expression pattern: " + TAG_KEY_REGEX;
            } else {
                continue;
            }
            throw SmithyValidationErrors.validationException("Value at 'tags."
                    + position + ".member.key' failed to satisfy constraint: " + constraint);
        }
    }

    public Map<String, String> listTagsForResource(String resourceId, String region) {
        String storageKey = regionKey(region, parameterTagName(resourceId, region));
        Parameter param = parameterStore.get(storageKey)
                .orElseThrow(() -> new AwsException("InvalidResourceId",
                        "Resource " + resourceId + " not found.", 400));
        return param.getTags() != null ? param.getTags() : Map.of();
    }

    public synchronized void removeTagsFromResource(String resourceId, List<String> tagKeys, String region) {
        String storageKey = regionKey(region, parameterTagName(resourceId, region));
        Parameter param = parameterStore.get(storageKey)
                .orElseThrow(() -> new AwsException("InvalidResourceId",
                        "Resource " + resourceId + " not found.", 400));

        Map<String, String> previous = param.getTags();
        if (previous != null) {
            param.setTags(TagCommits.without(previous, tagKeys));
            TagCommits.put(parameterStore, storageKey, param, previous, param::setTags);
        }
        LOG.debugv("Removed tags from parameter: {0}", resourceId);
    }

    /**
     * The tags held on the parameter, document or association stored under {@code arn}, in the account and Region it
     * names, read in place and matched on the whole ARN; empty for an ARN naming nothing stored. A parameter ARN names
     * {@code /<name>} before {@code <name>}, as the tagging operations read it.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "ssm")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String region = parsed.region();
        String resource = parsed.resource();
        if (account.isEmpty() || !arn.equals(AwsArnUtils.Arn.of("ssm", region, account, resource).toString())) {
            return Map.of();
        }
        Map<String, String> tags = null;
        if (resource.startsWith(PARAMETER_PREFIX)) {
            String name = resource.substring(PARAMETER_PREFIX.length());
            tags = AccountAwareStorageBackend.readInAccount(parameterStore, account, regionKey(region, "/" + name))
                    .or(() -> AccountAwareStorageBackend.readInAccount(parameterStore, account,
                            regionKey(region, name)))
                    .filter(parameter -> arn.equals(parameter.getArn()))
                    .map(Parameter::getTags).orElse(null);
        } else if (resource.startsWith(DOCUMENT_PREFIX)) {
            tags = storedDocument(arn).map(SsmDocument::getTags).orElse(null);
        } else if (resource.startsWith(ASSOCIATION_PREFIX)) {
            tags = AccountAwareStorageBackend.readInAccount(associationStore, account,
                    regionKey(region, resource.substring(ASSOCIATION_PREFIX.length()))).map(SsmAssociation::getTags)
                    .orElse(null);
        }
        Map<String, String> held = new LinkedHashMap<>();
        if (tags != null) {
            tags.forEach((key, value) -> {
                if (key != null && value != null) {
                    held.put(key, value);
                }
            });
        }
        return held;
    }

    /**
     * Attaches or replaces the resource policy of a parameter or of the Region's OpsItem group. Each holds one policy,
     * so replacing it takes the current {@code policyId} and {@code policyHash}, which keeps two
     * writers from overwriting each other.
     */
    public synchronized ParameterResourcePolicy putResourcePolicy(String resourceArn, String policy,
                                                                  String policyId, String policyHash,
                                                                  String region) {
        boolean opsItems = isOpsItemGroup(resourceArn, region);
        if (!opsItems) {
            requireResourcePolicyEligible(resourcePolicyParameter(resourceArn, region));
        }
        if (policy.getBytes(StandardCharsets.UTF_8).length > MAX_RESOURCE_POLICY_BYTES) {
            throw new AwsException("ResourcePolicyLimitExceededException",
                    "A policy can't be greater than " + MAX_RESOURCE_POLICY_BYTES + " bytes in size.", 400);
        }
        if (!isJsonObject(policy)) {
            throw new AwsException("MalformedResourcePolicyDocumentException",
                    "The specified policy document is malformed or invalid.", 400);
        }

        ParameterResourcePolicy current = resourcePolicy(resourceArn, region);
        String id;
        if (current == null) {
            if (policyId != null) {
                throw resourcePolicyNotFound();
            }
            id = UUID.randomUUID().toString();
        } else {
            if (policyId == null) {
                throw resourcePolicyConflict();
            }
            requireCurrentPolicy(current, policyId, policyHash);
            id = current.policyId();
        }

        ParameterResourcePolicy updated = new ParameterResourcePolicy(id, policyHash(policy), policy);
        if (opsItems) {
            opsItemPolicyStore.put(region, updated);
        } else {
            setResourcePolicy(resourceArn, updated, region);
        }
        policyPrincipals.keep(resourceArn, policy);
        LOG.debugv("Put resource policy {0} on {1}", id, resourceArn);
        return updated;
    }

    /** AWS has one OpsItem group in each Region of an account, which its policy lets other accounts work with. */
    private boolean isOpsItemGroup(String resourceArn, String region) {
        return AwsArnUtils.Arn.of("ssm", region, regionResolver.getAccountId(),
                SsmResourceType.OPS_ITEM_GROUP.resource("default")).toString().equals(resourceArn);
    }

    private ParameterResourcePolicy resourcePolicy(String resourceArn, String region) {
        return isOpsItemGroup(resourceArn, region) ? opsItemPolicyStore.get(region).orElse(null)
                : resourcePolicyParameter(resourceArn, region).getResourcePolicy();
    }

    private void setResourcePolicy(String parameterArn, ParameterResourcePolicy policy, String region) {
        Parameter parameter = resourcePolicyParameter(parameterArn, region);
        parameter.setResourcePolicy(policy);
        parameterStore.put(regionKey(region, parameter.getName()), parameter);
    }

    public List<ParameterResourcePolicy> getResourcePolicies(String resourceArn, String region) {
        ParameterResourcePolicy policy = resourcePolicy(resourceArn, region);
        return policy == null ? List.of() : List.of(new ParameterResourcePolicy(policy.policyId(), policy.policyHash(),
                policyPrincipals.shown(resourceArn, policy.policy())));
    }

    public synchronized void deleteResourcePolicy(String resourceArn, String policyId, String policyHash,
                                                  String region) {
        ParameterResourcePolicy current = resourcePolicy(resourceArn, region);
        if (current == null) {
            throw resourcePolicyNotFound();
        }
        requireCurrentPolicy(current, policyId, policyHash);
        if (isOpsItemGroup(resourceArn, region)) {
            opsItemPolicyStore.delete(region);
        } else {
            setResourcePolicy(resourceArn, null, region);
        }
        policyPrincipals.keep(resourceArn, null);
        LOG.debugv("Deleted resource policy {0} from {1}", policyId, resourceArn);
    }

    /**
     * The resource policy of the parameter {@code arn} names, read in the account and Region the ARN names, as its tags
     * are, whichever account asks; empty for another ARN, a parameter SSM does not hold, or one with no policy.
     */
    public Optional<String> storedParameterPolicy(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "ssm")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String region = parsed.region();
        String resource = parsed.resource();
        if (account.isEmpty() || !resource.startsWith(PARAMETER_PREFIX)) {
            return Optional.empty();
        }
        String name = resource.substring(PARAMETER_PREFIX.length());
        return AccountAwareStorageBackend.readInAccount(parameterStore, account, regionKey(region, "/" + name))
                .or(() -> AccountAwareStorageBackend.readInAccount(parameterStore, account, regionKey(region, name)))
                .filter(parameter -> arn.equals(parameter.getArn()))
                .map(Parameter::getResourcePolicy)
                .map(policy -> policyPrincipals.shown(arn, policy.policy()));
    }

    /** Only a parameter ARN in the caller's account and region addresses a parameter here. */
    private Parameter resourcePolicyParameter(String resourceArn, String region) {
        Optional<Parameter> parameter = AwsArnUtils.isArnFor(resourceArn, "ssm")
                ? parameterStore.get(regionKey(region, parameterReadName(resourceArn, region)))
                : Optional.empty();
        return parameter.orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "The specified parameter to be shared could not be found.", 400));
    }

    /**
     * Only an advanced-tier parameter, and not a SecureString under the default aws/ssm key, can have a
     * resource policy, whether one is being attached or an overwrite would keep one.
     */
    private static void requireResourcePolicyEligible(Parameter parameter) {
        if (!"Advanced".equals(tierOf(parameter))) {
            throw new AwsException("ResourcePolicyInvalidParameterException",
                    "Only parameters in the advanced tier can have a resource policy.", 400);
        }
        if (isDefaultSsmKey(keyIdOf(parameter))) {
            throw new AwsException("ResourcePolicyInvalidParameterException",
                    "A SecureString parameter encrypted with the default aws/ssm key can't have a resource policy.",
                    400);
        }
    }

    /** The AWS managed aws/ssm key, named by its alias or by the alias's ARN. */
    private static boolean isDefaultSsmKey(String keyId) {
        return DEFAULT_SSM_KEY_ID.equals(keyId)
                || keyId != null && AwsArnUtils.isArnFor(keyId, "kms") && keyId.endsWith(":" + DEFAULT_SSM_KEY_ID);
    }

    private static void requireCurrentPolicy(ParameterResourcePolicy current, String policyId, String policyHash) {
        if (!current.policyId().equals(policyId)) {
            throw resourcePolicyNotFound();
        }
        if (!current.policyHash().equals(policyHash)) {
            throw resourcePolicyConflict();
        }
    }

    private static AwsException resourcePolicyConflict() {
        return new AwsException("ResourcePolicyConflictException",
                "The hash provided in the call doesn't match the stored hash.", 400);
    }

    private static AwsException resourcePolicyNotFound() {
        return new AwsException("ResourcePolicyNotFoundException",
                "No policies with the specified policy ID and hash could be found.", 400);
    }

    private static boolean isJsonObject(String policy) {
        try {
            JsonNode document = POLICY_JSON.readTree(policy);
            return document != null && document.isObject();
        } catch (JacksonException e) {
            return false;
        }
    }

    /** AWS documents the hash only as a value to send back; this one changes whenever the document does. */
    private static String policyHash(String policy) {
        return Digests.sha256Hex(policy);
    }

    /**
     * The stored name a parameter name or ARN addresses. The ARN carries a leading slash the stored name may
     * lack, so {@code parameter/foo} falls back to {@code foo} when only {@code foo} is stored, but
     * {@code parameter//foo} names {@code //foo} and never falls back to {@code /foo}. A version or label selector
     * after the last colon is kept, but the fallback checks the name without it.
     */
    private String parameterName(String nameOrArn, String region) {
        return parameterName(nameOrArn, region, false);
    }

    String parameterReadName(String nameOrArn, String region) {
        return parameterName(nameOrArn, region, true);
    }

    /** Whether a read names a stored parameter in the caller's scope, including a version or label selector. */
    boolean hasStoredParameter(String nameOrArn, String region) {
        if (nameOrArn.startsWith(SECRET_REFERENCE_PREFIX)) {
            return false;
        }
        String name = parameterReadName(nameOrArn, region);
        if (AwsArnUtils.looksLikeArn(name)) {
            return false;
        }
        return hasStoredParameterByName(name, region);
    }

    private boolean hasStoredParameterByName(String name, String region) {
        if (parameterStore.get(regionKey(region, name)).isPresent()) {
            return true;
        }
        int separator = name.lastIndexOf(':');
        if (separator <= 0 || separator == name.length() - 1
                || name.substring(separator + 1).indexOf(' ') >= 0) {
            return false;
        }
        return parameterStore.get(regionKey(region, name.substring(0, separator))).isPresent();
    }

    /** A legacy hierarchy is readable only while the caller's account and region contain a parameter below it. */
    boolean hasStoredParametersUnderPath(String path, String region) {
        String normalizedPath = path.endsWith("/") ? path : path + "/";
        String prefix = regionKey(region, normalizedPath);
        return parameterStore.keys().stream().anyMatch(key -> key.startsWith(prefix));
    }

    /**
     * The stored name a tagging {@code ResourceId} addresses. A legacy {@code parameter<name>} ARN of the request's
     * partition, region and account is read as {@code parameter/<name>}; see {@link #withLegacyParameterSlash}.
     */
    private String parameterTagName(String resourceId, String region) {
        return parameterReadName(withLegacyParameterSlash(resourceId,
                regionResolver.partitionForRegion(region), region, regionResolver.getAccountId()), region);
    }

    /**
     * The {@code parameter/<name>} ARN for a legacy {@code parameter<name>} ARN of the given partition, region and
     * account. Floci gave a top-level parameter that form before its ARNs matched AWS, and tagging still resolves
     * it. Any other value, including a legacy ARN of another partition, region or account, is returned as is.
     */
    private static String withLegacyParameterSlash(String resourceId, String partition, String region,
                                                   String accountId) {
        if (resourceId == null || !AwsArnUtils.looksLikeArn(resourceId)) {
            return resourceId;
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceId);
        } catch (IllegalArgumentException e) {
            return resourceId;
        }
        if (!"ssm".equals(arn.service()) || !arn.resource().startsWith(SsmResourceType.PARAMETER.stem())) {
            return resourceId;
        }
        String name = arn.resource().substring(SsmResourceType.PARAMETER.stem().length());
        if (name.isEmpty() || name.startsWith("/") || !arn.partition().equals(partition)
                || !arn.region().equals(region) || !arn.accountId().equals(accountId)) {
            return resourceId;
        }
        return new AwsArnUtils.Arn(arn.partition(), arn.service(), arn.region(), arn.accountId(),
                SsmResourceType.PARAMETER.prefix() + name).toString();
    }

    private String parameterName(String nameOrArn, String region, boolean parameterRead) {
        if (AwsArnUtils.looksLikeArn(nameOrArn)) {
            try {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(nameOrArn);
                if ("ssm".equals(arn.service()) && arn.resource().startsWith(SsmResourceType.PARAMETER.stem())) {
                    if (parameterRead) {
                        if (!arn.resource().startsWith(SsmResourceType.PARAMETER.prefix())
                                || arn.resource().startsWith(SsmResourceType.PARAMETER.stem() + SECRET_REFERENCE_PREFIX)
                                || !arn.region().equals(region)
                                || !arn.partition().equals(regionResolver.partitionForRegion(region))) {
                            return nameOrArn;
                        }
                        String candidate = arn.resource().substring(SsmResourceType.PARAMETER.stem().length());
                        boolean publicParameter = candidate.startsWith(PUBLIC_PARAMETER_PREFIX)
                                && !hasStoredParameterByName(candidate, region);
                        boolean expectedAccount = publicParameter
                                ? arn.accountId().isEmpty()
                                : arn.accountId().equals(regionResolver.getAccountId());
                        if (!expectedAccount) {
                            return nameOrArn;
                        }
                    }
                    String name = arn.resource().substring(SsmResourceType.PARAMETER.stem().length());
                    int separator = name.lastIndexOf(':');
                    String baseName = separator > 0 ? name.substring(0, separator) : name;
                    if (baseName.startsWith("/") && !baseName.startsWith("//")
                            && parameterStore.get(regionKey(region, baseName)).isEmpty()
                            && parameterStore.get(regionKey(region, baseName.substring(1))).isPresent()) {
                        return name.substring(1);
                    }
                    return name;
                }
            } catch (IllegalArgumentException e) {
                // Not a valid ARN; use it as a name so the caller reports its usual not-found error.
                LOG.debugv("Failed to parse resourceId as ARN: {0}", nameOrArn);
            }
        }
        return nameOrArn;
    }

    // ──────────────────────── Documents and Share Permissions ────────────────
    // Documents live in documentStore; share state is kept alongside it in
    // documentPermissionStore so callers like LZA's Custom::SSMShareDocument handler
    // can round-trip ModifyDocumentPermission -> DescribeDocumentPermission.
    // Both permission operations resolve the document first, so an unknown document
    // raises InvalidDocument instead of silently minting or reporting share state for
    // a document that does not exist.

    /**
     * The accounts the document of that name in the owner's account and Region is shared with; empty when there is no
     * such document.
     */
    List<String> documentSharedWith(String ownerAccountId, String name, String region) {
        String key = regionKey(region, name);
        if (AccountAwareStorageBackend.readInAccount(documentStore, ownerAccountId, key).isEmpty()) {
            return List.of();
        }
        return AccountAwareStorageBackend.readInAccount(documentPermissionStore, ownerAccountId, key)
                .map(List::copyOf).orElse(List.of());
    }

    /**
     * The document an association runs: an AWS-managed Command document by its name, the caller's by its
     * name or ARN, or, by its ARN, one another account shared with the caller. A document of another
     * account not shared with the caller does not exist for it.
     */
    private SsmDocument associatedDocument(String nameOrArn, String region) {
        return document(nameOrArn, region, BuiltinAwsDocuments::findAssociable);
    }

    /**
     * A document of any type the caller reads at {@code version}, by the same names as {@link #associatedDocument}. Of
     * another account's document it reads what the owner shares: the default version, the latest one, or any.
     */
    SsmDocument readableDocument(String nameOrArn, String version, String region) {
        SsmDocument document = document(nameOrArn, region, BuiltinAwsDocuments::find);
        String shared = !isAnotherAccounts(nameOrArn) ? "$ALL"
                : document.getSharedVersions().getOrDefault(regionResolver.getAccountId(), DEFAULT_VERSION);
        if (!"$ALL".equals(shared) && !versionNumber(document, shared).equals(versionNumber(document, version))) {
            throw new AwsException("InvalidDocumentVersion",
                    "The document version is not valid or does not exist.", 400);
        }
        return document;
    }

    /** Whether the caller reads the document's latest version, which another account may not have shared with it. */
    boolean readsLatestVersion(String nameOrArn, String region) {
        try {
            readableDocument(nameOrArn, "$LATEST", region);
            return true;
        } catch (AwsException unshared) {
            return false;
        }
    }

    /**
     * The version of its document an association runs. AWS on CreateAssociation: "State Manager always runs the default
     * version of a document if shared from another account".
     */
    String runVersion(SsmAssociation association) {
        return association.getDocumentVersion() == null || isAnotherAccounts(association.getName())
                ? DEFAULT_VERSION : association.getDocumentVersion();
    }

    private boolean isAnotherAccounts(String nameOrArn) {
        String caller = regionResolver.getAccountId();
        return !AwsArnUtils.accountOrDefault(nameOrArn, caller).equals(caller);
    }

    private SsmDocument document(String nameOrArn, String region, Function<String, Optional<SsmDocument>> builtin) {
        if (!AwsArnUtils.looksLikeArn(nameOrArn)) {
            return builtin.apply(nameOrArn)
                    .orElseGet(() -> requireOwnedDocument(nameOrArn, region));
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(nameOrArn);
        } catch (IllegalArgumentException e) {
            LOG.debugv("Failed to parse document name as ARN: {0}", nameOrArn);
            return requireOwnedDocument(nameOrArn, region);
        }
        if (!"ssm".equals(arn.service()) || !arn.resource().startsWith(DOCUMENT_PREFIX)
                || !arn.region().equals(region) || !arn.partition().equals(regionResolver.partitionForRegion(region))) {
            return requireOwnedDocument(nameOrArn, region);
        }
        String name = arn.resource().substring(DOCUMENT_PREFIX.length());
        if (arn.accountId().isEmpty()) {
            return builtin.apply(name).orElseThrow(() -> missingDocument(nameOrArn));
        }
        String caller = regionResolver.getAccountId();
        if (arn.accountId().equals(caller)) {
            return requireOwnedDocument(name, region);
        }
        if (!documentSharedWith(arn.accountId(), name, region).contains(caller)) {
            throw new AwsException("InvalidDocument", "Document " + nameOrArn + " does not exist.", 400);
        }
        return AccountAwareStorageBackend.readInAccount(documentStore, arn.accountId(), regionKey(region, name))
                .orElseThrow(() -> new AwsException("InvalidDocument", "Document " + nameOrArn + " does not exist.",
                        400));
    }

    public SsmDocument getDocument(String name, String region) {
        return findDocument(name, region).orElseThrow(() -> missingDocument(name));
    }

    public Optional<SsmDocument> findDocument(String name, String region) {
        return BuiltinAwsDocuments.find(name).or(() -> findOwnedDocument(name, region));
    }

    /**
     * The content of the Automation runbook an automation runs, by the name or ARN its request gives, at the version it
     * gives (the document's default one for none, which an update leaves as it was), for the {@code iam:PassRole}
     * check of the role its {@code assumeRole} gives; empty for a document the caller cannot run, one of another type,
     * or a version whose content Floci did not keep.
     */
    @Override
    public Optional<String> runbook(String name, String version, String region) {
        SsmDocument document;
        try {
            document = associatedDocument(name, region);
        } catch (AwsException expected) {
            // A runbook the caller cannot run passes no role: the operation refuses the request for it on its own.
            return Optional.empty();
        }
        if (!"Automation".equals(document.getDocumentType())) {
            return Optional.empty();
        }
        String run = version == null || "$DEFAULT".equals(version) ? String.valueOf(document.getDefaultVersion())
                : "$LATEST".equals(version) ? String.valueOf(document.getDocumentVersion()) : version;
        return Optional.ofNullable(document.getContentForVersion(run));
    }

    public static String documentArn(String region, String accountId, String name) {
        String owner = BuiltinAwsDocuments.contains(name) ? "" : accountId;
        return AwsArnUtils.Arn.of("ssm", region, owner, DOCUMENT_PREFIX + name).toString();
    }

    private SsmDocument requireOwnedDocument(String name, String region) {
        return findOwnedDocument(name, region).orElseThrow(() -> missingDocument(name));
    }

    private Optional<SsmDocument> findOwnedDocument(String name, String region) {
        return documentStore.get(regionKey(region, name)).map(document -> {
            if (document.getOwner() == null) {
                document.setOwner(regionResolver.getAccountId());
            }
            return document;
        });
    }

    private static AwsException missingDocument(String name) {
        return new AwsException("InvalidDocument", "Document " + name + " does not exist.", 400);
    }

    /** What AWS answers for a version that was deleted, and for a version name no version has. */
    static AwsException missingDocumentVersion(String name, String version) {
        return new AwsException("InvalidDocument",
                "Document with name " + name + " with version " + version + " does not exist.", 400);
    }

    public synchronized SsmDocument createDocument(String name, String content, String documentType, String region) {
        return createDocument(name, content, documentType, Map.of(), region);
    }

    public synchronized SsmDocument createDocument(String name, String content, String documentType, String region,
                                                   Map<String, String> tags) {
        return createDocument(name, content, documentType, tags, region);
    }

    public synchronized SsmDocument createDocument(String name, String content, String documentType,
                                                   Map<String, String> tags, String region) {
        validateTagKeys(tags);
        if (BuiltinAwsDocuments.contains(name)) {
            throw new AwsException("InvalidDocumentName", "Document name " + name + " is reserved.", 400);
        }
        String storageKey = regionKey(region, name);
        if (documentStore.get(storageKey).isPresent()) {
            throw new AwsException("DocumentAlreadyExists",
                    "Document " + name + " already exists.", 400);
        }
        SsmDocument document = new SsmDocument(name, content, documentType);
        document.setOwner(regionResolver.getAccountId());
        document.setTags(tags);
        documentStore.put(storageKey, document);
        return document;
    }

    public synchronized Map<String, String> listDocumentTags(String name, String region) {
        return documentForTags(name, region).getTags();
    }

    public synchronized void addDocumentTags(String name, Map<String, String> tags, String region) {
        validateTagKeys(tags);
        SsmDocument document = documentForTags(name, region);
        Map<String, String> previous = document.getTags();
        document.setTags(TagCommits.with(previous, tags));
        TagCommits.put(documentStore, regionKey(region, name), document, previous, document::setTags);
    }

    public synchronized void removeDocumentTags(String name, List<String> keys, String region) {
        SsmDocument document = documentForTags(name, region);
        Map<String, String> previous = document.getTags();
        document.setTags(TagCommits.without(previous, keys));
        TagCommits.put(documentStore, regionKey(region, name), document, previous, document::setTags);
    }

    private SsmDocument documentForTags(String name, String region) {
        return documentStore.get(regionKey(region, name))
                .orElseThrow(() -> new AwsException("InvalidResourceId",
                        "Document " + name + " does not exist.", 400));
    }

    /** The built-in Session documents StartSession starts are owned by AWS; their ARNs have no account. */
    public static boolean isAwsSessionDocument(String name) {
        return BuiltinAwsDocuments.isSession(name) || SsmSessionDocument.isAwsSessionDocument(name);
    }

    /** The built-in command documents this emulator executes are owned by AWS. */
    public static boolean isAwsCommandDocument(String name) {
        return "AWS-RunShellScript".equals(name) || "AWS-RunPowerShellScript".equals(name);
    }

    public synchronized SsmDocument updateDocument(String name, String content, String region) {
        String storageKey = regionKey(region, name);
        SsmDocument document = documentStore.get(storageKey)
                .orElseThrow(() -> new AwsException("InvalidDocument",
                        "Document " + name + " does not exist.", 400));
        if (Objects.equals(document.getContent(), content)) {
            throw new AwsException("DuplicateDocumentContent",
                    "The content of the association document matches another document. "
                            + "Change the content of the document and try again.", 400);
        }
        long newVersion = document.nextVersion();
        document.getVersions();
        document.setDefaultVersion(document.getDefaultVersion());
        document.setContent(content);
        document.setDocumentVersion(newVersion);
        document.getVersions().put(String.valueOf(newVersion), content);
        documentStore.put(storageKey, document);
        return document;
    }

    public synchronized SsmDocument updateDocumentDefaultVersion(String name, String version, String region) {
        SsmDocument document = getDocument(name, region);
        long selectedVersion;
        try {
            selectedVersion = Long.parseLong(version);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidDocumentVersion",
                    "The document version is not valid or does not exist.", 400);
        }
        if (document.isDeletedVersion(version)) {
            throw missingDocumentVersion(name, version);
        }
        if (selectedVersion < 1 || !Long.toString(selectedVersion).equals(version) || !document.hasVersion(version)) {
            throw new AwsException("InvalidDocumentVersion",
                    "The document version is not valid or does not exist.", 400);
        }
        document.setDefaultVersion(selectedVersion);
        documentStore.put(regionKey(region, name), document);
        return document;
    }

    /**
     * Lists the accounts a document is shared with. AWS raises InvalidDocument for a
     * document that does not exist rather than returning an empty list, so the document
     * is resolved first.
     */
    public List<String> describeDocumentPermission(String name, String region) {
        requireOwnedDocument(name, region);
        return documentPermissionStore.get(regionKey(region, name))
                .map(List::copyOf)
                .orElse(List.of());
    }

    /** The version the document is shared at with each account, in the order it was shared. */
    public Map<String, String> documentSharedVersions(String name, String region) {
        Map<String, String> versions = requireOwnedDocument(name, region).getSharedVersions();
        Map<String, String> shared = new LinkedHashMap<>();
        describeDocumentPermission(name, region).forEach(
                accountId -> shared.put(accountId, versions.getOrDefault(accountId, DEFAULT_VERSION)));
        return shared;
    }

    /** Shares the document's default version, as a request that names no version does. */
    public void modifyDocumentPermission(String name, List<String> accountIdsToAdd,
                                         List<String> accountIdsToRemove, String region) {
        modifyDocumentPermission(name, accountIdsToAdd, accountIdsToRemove, DEFAULT_VERSION, region);
    }

    /**
     * Shares (or un-shares) a document with other accounts.
     *
     * <p>Only the document's owner may share it. Ownership here <em>is</em> the storage
     * partition: {@code documentStore} is an {@code AccountAwareStorageBackend}, whose key
     * prefix is the caller's account from {@code RequestContext} — the same resolution
     * {@code RegionResolver.getAccountId()} performs — so {@link #requireOwnedDocument} can only
     * resolve a document in the caller's own partition. A caller that does not own the
     * document therefore gets InvalidDocument, which is AWS's answer for a document the
     * caller cannot see. Deriving the check from the partition rather than a second stored
     * owner field keeps the guard and the storage scope from ever disagreeing.
     */
    public synchronized void modifyDocumentPermission(String name, List<String> accountIdsToAdd,
                                         List<String> accountIdsToRemove, String sharedVersion, String region) {
        SsmDocument document = requireOwnedDocument(name, region);
        String storageKey = regionKey(region, name);
        Map<String, String> sharedVersions = new LinkedHashMap<>(document.getSharedVersions());
        accountIdsToAdd.forEach(accountId -> sharedVersions.put(accountId, sharedVersion));
        accountIdsToRemove.forEach(sharedVersions::remove);
        sharedVersions.values().removeIf(DEFAULT_VERSION::equals);
        if (!sharedVersions.equals(document.getSharedVersions())) {
            document.setSharedVersions(sharedVersions);
            documentStore.put(storageKey, document);
        }
        List<String> accountIds = new ArrayList<>(
                documentPermissionStore.get(storageKey).orElse(List.of()));
        for (String accountId : accountIdsToAdd) {
            if (!accountIds.contains(accountId)) {
                accountIds.add(accountId);
            }
        }
        accountIds.removeAll(accountIdsToRemove);
        documentPermissionStore.put(storageKey, accountIds);
        LOG.debugv("Modified document permission for {0}: {1} account(s) shared", name, accountIds.size());
    }

    public List<SsmDocument> listDocuments(String region, Map<String, List<String>> filters) {
        String prefix = regionKey(region, "");
        List<SsmDocument> docs = new ArrayList<>(documentStore.scan(k -> k.startsWith(prefix)));
        String accountId = regionResolver.getAccountId();
        for (SsmDocument d : docs) {
            if (d.getOwner() == null) {
                d.setOwner(accountId);
            }
        }
        docs.addAll(BuiltinAwsDocuments.list());
        if (filters == null || filters.isEmpty()) {
            return docs;
        }

        List<String> nameFilters = findFilterValues(filters, "Name");
        List<String> typeFilters = findFilterValues(filters, "DocumentType");
        List<String> ownerFilters = findFilterValues(filters, "Owner");
        List<String> platformFilters = findFilterValues(filters, "PlatformTypes");

        return docs.stream()
                .filter(d -> nameFilters.isEmpty()
                        || nameFilters.contains(d.getName())
                        || nameFilters.stream().anyMatch(n -> !n.isEmpty() && d.getName() != null && d.getName().startsWith(n)))
                .filter(d -> typeFilters.isEmpty()
                        || typeFilters.stream().anyMatch(t -> t.equalsIgnoreCase(d.getDocumentType())))
                .filter(d -> ownerFilters.isEmpty()
                        || ownerFilters.stream().anyMatch(o -> matchesOwner(o, d.getOwner(), accountId)))
                .filter(d -> platformFilters.isEmpty()
                        || (d.getPlatformTypes() != null && platformFilters.stream()
                                .anyMatch(p -> d.getPlatformTypes().stream().anyMatch(p::equalsIgnoreCase))))
                .toList();
    }

    private boolean matchesOwner(String filterValue, String documentOwner, String accountId) {
        return switch (filterValue.toLowerCase(Locale.ROOT)) {
            case "all" -> true;
            case "self", "private" -> accountId.equals(documentOwner);
            case "amazon" -> BuiltinAwsDocuments.OWNER.equals(documentOwner);
            case "public", "thirdparty" -> false;
            default -> filterValue.equals(documentOwner);
        };
    }

    private List<String> findFilterValues(Map<String, List<String>> filters, String targetKey) {
        if (filters == null) {
            return List.of();
        }
        for (Map.Entry<String, List<String>> entry : filters.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(targetKey) && entry.getValue() != null) {
                return entry.getValue();
            }
        }
        return List.of();
    }

    /**
     * Rejects a {@code DocumentVersion} that cannot resolve on the target document.
     * Stored document versions are retained across updates, so numeric versions are accepted
     * when they exist in the document's version history; {@code $LATEST}/{@code $DEFAULT}
     * reference the latest or selected default version. {@link SsmDocument#hasVersion} also accepts a
     * numeric version that predates the retained history (see its javadoc) rather than rejecting
     * a version that legitimately existed just because its content was never captured.
     * Non-existent versions or malformed inputs throw {@code InvalidDocumentVersion}, matching
     * AWS SSM behavior.
     */
    private void validateDocumentVersion(SsmDocument document, String documentVersion) {
        if (documentVersion == null || documentVersion.isBlank()
                || "$LATEST".equals(documentVersion) || "$DEFAULT".equals(documentVersion)) {
            return;
        }
        if (!document.hasVersion(documentVersion)) {
            throw new AwsException("InvalidDocumentVersion",
                    "The document version is not valid or does not exist.", 400);
        }
    }

    // ──────────────────────── Associations ───────────────────────────────────

    public SsmAssociation createAssociation(
            String name,
            String associationName,
            String documentVersion,
            String instanceId,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String region) {
        return createAssociation(name, associationName, documentVersion, instanceId, targets, parameters,
                scheduleExpression, null, null, null, region);
    }

    public SsmAssociation createAssociation(
            String name,
            String associationName,
            String documentVersion,
            String instanceId,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String maxErrors,
            String maxConcurrency,
            String complianceSeverity,
            String region) {
        return createAssociation(name, associationName, documentVersion, instanceId, targets, parameters,
                scheduleExpression, maxErrors, maxConcurrency, complianceSeverity, Map.of(), region);
    }

    public SsmAssociation createAssociation(
            String name,
            String associationName,
            String documentVersion,
            String instanceId,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String maxErrors,
            String maxConcurrency,
            String complianceSeverity,
            Map<String, String> tags,
            String region) {
        return createAssociation(name, associationName, documentVersion, instanceId, targets, parameters,
                scheduleExpression, maxErrors, maxConcurrency, complianceSeverity, false, tags, region);
    }

    public SsmAssociation createAssociation(
            String name,
            String associationName,
            String documentVersion,
            String instanceId,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String maxErrors,
            String maxConcurrency,
            String complianceSeverity,
            boolean applyOnlyAtCronInterval,
            Map<String, String> tags,
            String region) {
        validateTagKeys(tags);
        requireAllowedParameters(name, documentVersion, parameters, region);
        return storeAssociation(name, associationName, documentVersion, instanceId, targets, parameters,
                scheduleExpression, maxErrors, maxConcurrency, complianceSeverity, applyOnlyAtCronInterval, tags,
                region);
    }

    private synchronized SsmAssociation storeAssociation(
            String name,
            String associationName,
            String documentVersion,
            String instanceId,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String maxErrors,
            String maxConcurrency,
            String complianceSeverity,
            boolean applyOnlyAtCronInterval,
            Map<String, String> tags,
            String region) {
        SsmDocument document = associatedDocument(name, region);
        validateDocumentVersion(document, documentVersion);
        validateScheduleAndCronFlag(scheduleExpression, applyOnlyAtCronInterval);

        if (instanceId != null && !instanceId.isBlank()) {
            boolean duplicate = listAssociations(region).stream()
                    .anyMatch(a -> Objects.equals(a.getName(), name) && Objects.equals(a.getInstanceId(), instanceId));
            if (duplicate) {
                throw new AwsException("AssociationAlreadyExists",
                        "An association already exists for instance " + instanceId + " and document " + name + ".", 400);
            }
        } else if (targets != null && !targets.isEmpty()) {
            boolean duplicate = listAssociations(region).stream()
                    .anyMatch(a -> Objects.equals(a.getName(), name) && Objects.equals(a.getTargets(), targets));
            if (duplicate) {
                throw new AwsException("AssociationAlreadyExists",
                        "An association already exists for document " + name + " with the given targets.", 400);
            }
        }

        String associationId = UUID.randomUUID().toString();
        Instant now = Instant.now();

        SsmAssociation association = new SsmAssociation();
        association.setAssociationId(associationId);
        association.setAssociationName(associationName);
        association.setName(name);
        association.setDocumentVersion(documentVersion);
        association.setInstanceId(instanceId);
        association.setTargets(targets);
        association.setParameters(parameters);
        association.setScheduleExpression(scheduleExpression);
        association.setMaxErrors(maxErrors);
        association.setMaxConcurrency(maxConcurrency);
        association.setComplianceSeverity(complianceSeverity);
        association.setApplyOnlyAtCronInterval(applyOnlyAtCronInterval);
        association.setAssociationVersion("1");
        association.setTags(tags);
        // Execution starts only when a targeted agent discovers this association, or when
        // SsmStateManagerService runs it for a node with no connected agent.
        association.setStatus(new SsmAssociation.AssociationStatus(
                "Pending", "Awaiting association execution", now, null));
        association.setOverview(new SsmAssociation.AssociationOverview("Pending", "Creating"));
        association.setCreatedDate(now);
        association.setLastUpdateAssociationDate(now);

        associationStore.put(regionKey(region, associationId), association);
        LOG.infov("Created association {0} ({1}) for document {2} in region {3}",
                associationId, associationName, name, region);
        return association;
    }

    public SsmAssociation updateAssociation(
            String associationId,
            String associationName,
            String documentVersion,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String maxErrors,
            String maxConcurrency,
            String complianceSeverity,
            String region) {
        return updateAssociation(associationId, associationName, documentVersion, targets, parameters,
                scheduleExpression, maxErrors, maxConcurrency, complianceSeverity, null, region);
    }

    public SsmAssociation updateAssociation(
            String associationId,
            String associationName,
            String documentVersion,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String maxErrors,
            String maxConcurrency,
            String complianceSeverity,
            Boolean applyOnlyAtCronInterval,
            String region) {
        return updateAssociation(associationId, null, associationName, documentVersion, targets, parameters,
                scheduleExpression, maxErrors, maxConcurrency, complianceSeverity, applyOnlyAtCronInterval, null,
                region);
    }

    public SsmAssociation updateAssociation(
            String associationId,
            String name,
            String associationName,
            String documentVersion,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String maxErrors,
            String maxConcurrency,
            String complianceSeverity,
            Boolean applyOnlyAtCronInterval,
            String expectedAssociationVersion,
            String region) {
        String checkedVersion = null;
        if (parameters != null && !parameters.isEmpty()) {
            SsmAssociation current = requireAssociation(associationId, region);
            checkedVersion = current.getAssociationVersion();
            boolean documentChanged = name != null && !name.equals(current.getName());
            requireAllowedParameters(name == null ? current.getName() : name,
                    documentVersion == null && !documentChanged ? current.getDocumentVersion() : documentVersion,
                    parameters, region);
        }
        return storeAssociationUpdate(associationId, name, associationName, documentVersion, targets, parameters,
                scheduleExpression, maxErrors, maxConcurrency, complianceSeverity, applyOnlyAtCronInterval,
                expectedAssociationVersion, checkedVersion, region);
    }

    /** Runs without the lock: a document's pattern may take a second to decide. */
    private void requireAllowedParameters(String name, String documentVersion, Map<String, List<String>> parameters,
                                          String region) {
        if (parameters == null || parameters.isEmpty()) {
            return;
        }
        SsmDocument document = associatedDocument(name, region);
        validateDocumentVersion(document, documentVersion);
        SsmCommandDocument.requireAllowedParameters(DOCUMENT_JSON, document, documentVersion, parameters);
    }

    private SsmAssociation requireAssociation(String associationId, String region) {
        return associationStore.get(regionKey(region, associationId))
                .orElseThrow(() -> new AwsException("AssociationDoesNotExist",
                        "The specified association does not exist.", 400));
    }

    private synchronized SsmAssociation storeAssociationUpdate(
            String associationId,
            String name,
            String associationName,
            String documentVersion,
            List<SsmAssociation.Target> targets,
            Map<String, List<String>> parameters,
            String scheduleExpression,
            String maxErrors,
            String maxConcurrency,
            String complianceSeverity,
            Boolean applyOnlyAtCronInterval,
            String expectedAssociationVersion,
            String checkedVersion,
            String region) {
        String storageKey = regionKey(region, associationId);
        SsmAssociation association = requireAssociation(associationId, region);
        if (checkedVersion != null && !checkedVersion.equals(association.getAssociationVersion())) {
            throw new AwsException("TooManyUpdates",
                    "There are concurrent updates for a resource that supports one update at a time.", 400);
        }

        long currentVersion = parseAssociationVersion(association.getAssociationVersion());
        if (expectedAssociationVersion != null && !"$LATEST".equals(expectedAssociationVersion)
                && !Long.toString(currentVersion).equals(expectedAssociationVersion)) {
            throw new AwsException("InvalidAssociationVersion",
                    "The association version must match the latest version.", 400);
        }

        String selectedName = name == null ? association.getName() : name;
        boolean documentChanged = !Objects.equals(selectedName, association.getName());
        String selectedVersion = documentVersion;
        if (selectedVersion == null) {
            selectedVersion = documentChanged ? "$DEFAULT" : association.getDocumentVersion();
        }
        if (name != null || documentVersion != null) {
            validateDocumentVersion(associatedDocument(selectedName, region), selectedVersion);
        }
        boolean cronOnly = Boolean.TRUE.equals(applyOnlyAtCronInterval);
        validateScheduleAndCronFlag(scheduleExpression, cronOnly);

        // Validate against the new document before mutating the stored association.
        if (name != null) association.setName(name);
        association.setAssociationName(associationName);
        if (documentVersion != null || documentChanged) association.setDocumentVersion(selectedVersion);
        if (targets != null) association.setTargets(targets);
        association.setParameters(parameters);
        association.setScheduleExpression(scheduleExpression);
        association.setMaxErrors(maxErrors);
        association.setMaxConcurrency(maxConcurrency);
        association.setComplianceSeverity(complianceSeverity);
        association.setApplyOnlyAtCronInterval(cronOnly);

        association.setAssociationVersion(String.valueOf(currentVersion + 1));
        Instant now = Instant.now();
        association.setStatus(new SsmAssociation.AssociationStatus(
                "Pending", "Awaiting association execution", now, null));
        association.setOverview(new SsmAssociation.AssociationOverview("Pending", "Creating"));
        association.setLastUpdateAssociationDate(now);

        associationStore.put(storageKey, association);
        LOG.infov("Updated association {0} in region {1}", associationId, region);
        return association;
    }

    synchronized void saveAssociation(SsmAssociation association, String region) {
        if (association == null || association.getAssociationId() == null) {
            return;
        }
        associationStore.put(regionKey(region, association.getAssociationId()), association);
    }

    record StoredAssociation(String accountId, String region, SsmAssociation association) {}

    List<StoredAssociation> listAllStoredAssociations() {
        List<StoredAssociation> result = new ArrayList<>();
        if (associationStore instanceof AccountAwareStorageBackend<SsmAssociation> aware) {
            for (AccountAwareStorageBackend.AccountEntry<SsmAssociation> entry : aware.scanAllAccountEntries(k -> true)) {
                String region = regionFromKey(entry.key());
                if (region != null && entry.value() != null) {
                    result.add(new StoredAssociation(entry.accountId(), region, entry.value()));
                }
            }
            return result;
        }
        String accountId = regionResolver != null ? regionResolver.getAccountId() : "000000000000";
        for (String key : associationStore.keys()) {
            String region = regionFromKey(key);
            if (region != null) {
                associationStore.get(key).ifPresent(assoc -> result.add(new StoredAssociation(accountId, region, assoc)));
            }
        }
        return result;
    }

    private static String regionFromKey(String storageKey) {
        if (storageKey == null) {
            return null;
        }
        int sep = storageKey.indexOf("::");
        return sep > 0 ? storageKey.substring(0, sep) : null;
    }

    private static void validateScheduleAndCronFlag(String scheduleExpression, boolean applyOnlyAtCronInterval) {
        if (!applyOnlyAtCronInterval) {
            return;
        }
        if (scheduleExpression == null || !ScheduleExpressionParser.isCronExpression(scheduleExpression)) {
            throw new AwsException("InvalidSchedule",
                    "ApplyOnlyAtCronInterval can only be enabled with a cron schedule expression.", 400);
        }
        try {
            ScheduleExpressionParser.validate(scheduleExpression);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidSchedule",
                    "Invalid cron schedule expression: " + e.getMessage(), 400);
        }
    }

    private static long parseAssociationVersion(String version) {
        try {
            return version == null ? 1 : Long.parseLong(version);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    public List<SsmAssociation> listAssociations(String region) {
        return listAssociations(region, Map.of());
    }

    synchronized void recordAssociationExecution(String associationId, String expectedVersion, String instanceId,
                                                 SsmAssociation.InstanceExecution execution,
                                                 Set<String> targetedInstances, String region) {
        SsmAssociation association = describeAssociation(associationId, null, null, region);
        if (!Objects.equals(expectedVersion, associationVersion(association))) {
            throw new AwsException("InvalidAssociationVersion",
                    "The association version must match the latest version.", 400);
        }
        Map<String, SsmAssociation.InstanceExecution> executions = new HashMap<>(association.getInstanceExecutions());
        if (supersedes(executions.get(instanceId), execution)) {
            return;
        }
        executions.put(instanceId, execution);
        association.setInstanceExecutions(executions);
        SsmAssociation.AssociationOverview overview = executionOverview(association, targetedInstances);
        Instant last = association.getLastExecutionDate();
        if (last == null || execution.executionDate().isAfter(last)) {
            association.setLastExecutionDate(execution.executionDate());
        }
        association.setStatus(new SsmAssociation.AssociationStatus(
                overview.getStatus(), "Latest execution reported by targeted agents",
                association.getLastExecutionDate(), null));
        association.setOverview(overview);
        associationStore.put(regionKey(region, associationId), association);
    }

    /**
     * Records what a simulated run of {@code association}'s {@code version} answered for its nodes. Only their
     * executions are merged into the stored ones, so a report {@link #recordAssociationExecution} took since the run
     * began stays, and the association's status counts it: over {@code targeted}, or the run's own
     * {@code runStatus} where that is empty, no node running its own agent. Nothing is recorded for an association
     * deleted or updated since; an update's own run follows it. {@code association} is left as stored.
     */
    synchronized void recordSimulatedExecutions(SsmAssociation association, String version,
                                                Map<String, SsmAssociation.InstanceExecution> simulated,
                                                Set<String> targeted, String runStatus,
                                                Map<String, Integer> statusCounts, Instant executedAt,
                                                String region) {
        String storageKey = regionKey(region, association.getAssociationId());
        SsmAssociation stored = associationStore.get(storageKey).orElse(null);
        if (stored == null || !version.equals(associationVersion(stored))) {
            return;
        }
        Map<String, SsmAssociation.InstanceExecution> executions = new HashMap<>(stored.getInstanceExecutions());
        simulated.forEach((instanceId, execution) -> {
            if (!supersedes(executions.get(instanceId), execution)) {
                executions.put(instanceId, execution);
            }
        });
        stored.setInstanceExecutions(executions);
        String status = targeted.isEmpty() ? runStatus : executionOverview(stored, targeted).getStatus();
        Instant last = stored.getLastExecutionDate();
        if (last == null || executedAt.isAfter(last)) {
            stored.setLastExecutionDate(executedAt);
        }
        if ("Success".equals(runStatus)) {
            stored.setLastSuccessfulExecutionDate(executedAt);
        }
        stored.setStatus(new SsmAssociation.AssociationStatus(status, status, stored.getLastExecutionDate(), null));
        stored.setOverview(new SsmAssociation.AssociationOverview(
                status, status, statusCounts.isEmpty() ? null : statusCounts));
        associationStore.put(storageKey, stored);

        association.setInstanceExecutions(stored.getInstanceExecutions());
        association.setLastExecutionDate(stored.getLastExecutionDate());
        association.setLastSuccessfulExecutionDate(stored.getLastSuccessfulExecutionDate());
        association.setStatus(stored.getStatus());
        association.setOverview(stored.getOverview());
    }

    /** Whether {@code previous} is the later report of the same version of the association, so it stays. */
    private static boolean supersedes(SsmAssociation.InstanceExecution previous,
                                      SsmAssociation.InstanceExecution execution) {
        return previous != null && Objects.equals(execution.associationVersion(), previous.associationVersion())
                && (previous.executionDate().isAfter(execution.executionDate())
                || (previous.executionDate().equals(execution.executionDate())
                && isTerminalExecution(previous.status()) && !isTerminalExecution(execution.status())));
    }

    /** What the targeted nodes' executions of the association's current version add up to. */
    static SsmAssociation.AssociationOverview executionOverview(SsmAssociation association,
                                                                Set<String> targetedInstances) {
        String version = associationVersion(association);
        List<String> statuses = targetedInstances.stream().map(id -> {
            SsmAssociation.InstanceExecution reported = association.getInstanceExecutions().get(id);
            return reported != null && version.equals(reported.associationVersion()) ? reported.status() : "Pending";
        }).toList();
        boolean failed = statuses.stream().anyMatch(status ->
                isTerminalExecution(status) && !"Success".equals(status));
        String status = failed ? "Failed"
                : !statuses.isEmpty() && statuses.stream().allMatch("Success"::equals) ? "Success" : "Pending";
        String detail = "Pending".equals(status) && statuses.contains("InProgress") ? "InProgress" : status;
        return new SsmAssociation.AssociationOverview(status, detail);
    }

    private static boolean isTerminalExecution(String status) {
        return !"Pending".equals(status) && !"InProgress".equals(status);
    }

    static String associationVersion(SsmAssociation association) {
        return Long.toString(parseAssociationVersion(association.getAssociationVersion()));
    }

    /** The number of the version a request names, the default one for none. */
    private static String versionNumber(SsmDocument document, String requested) {
        if (requested == null || requested.isBlank() || DEFAULT_VERSION.equals(requested)) {
            return String.valueOf(document.getDefaultVersion());
        }
        return "$LATEST".equals(requested) ? String.valueOf(document.getDocumentVersion()) : requested;
    }

    static String resolveDocumentVersion(SsmDocument document, String requested) {
        String version = versionNumber(document, requested);
        if (document.isDeletedVersion(version)) {
            throw missingDocumentVersion(document.getName(), version);
        }
        if (!document.hasRetainedContent(version)) {
            throw new AwsException("InvalidDocumentVersion",
                    "The document version is not valid or does not exist.", 400);
        }
        return version;
    }

    public List<SsmAssociation> listAssociations(String region, Map<String, List<String>> filters) {
        String prefix = regionKey(region, "");
        List<SsmAssociation> associations = associationStore.scan(k -> k.startsWith(prefix));
        if (filters == null || filters.isEmpty()) {
            return associations;
        }

        List<String> instanceIdFilters = findFilterValues(filters, "InstanceId");
        List<String> associationIdFilters = findFilterValues(filters, "AssociationId");
        List<String> nameFilters = findFilterValues(filters, "Name");
        List<String> associationNameFilters = findFilterValues(filters, "AssociationName");

        return associations.stream()
                .filter(a -> instanceIdFilters.isEmpty() || instanceIdFilters.contains(a.getInstanceId()))
                .filter(a -> associationIdFilters.isEmpty() || associationIdFilters.contains(a.getAssociationId()))
                .filter(a -> nameFilters.isEmpty() || nameFilters.contains(a.getName()))
                .filter(a -> associationNameFilters.isEmpty() || associationNameFilters.contains(a.getAssociationName()))
                .toList();
    }

    public SsmAssociation describeAssociation(String associationId, String name, String instanceId, String region) {
        if (associationId != null && !associationId.isBlank()) {
            return associationStore.get(regionKey(region, associationId))
                    .orElseThrow(() -> new AwsException("AssociationDoesNotExist",
                            "The specified association does not exist.", 400));
        }
        if (name != null && instanceId != null) {
            return associationOf(name, instanceId, region)
                    .orElseThrow(() -> new AwsException("AssociationDoesNotExist",
                            "The specified association does not exist.", 400));
        }
        throw new AwsException("ValidationException",
                "Either AssociationId or both Name and InstanceId must be specified.", 400);
    }

    /** The association {@code name} holds on {@code instanceId}, as a request naming both acts on it. */
    private Optional<SsmAssociation> associationOf(String name, String instanceId, String region) {
        String prefix = regionKey(region, "");
        return associationStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(a -> Objects.equals(a.getName(), name) && Objects.equals(a.getInstanceId(), instanceId))
                .findFirst();
    }

    /**
     * The ARN of the association {@code name} holds on {@code instanceId}, which a request naming both, and no
     * {@code AssociationId}, acts on, or none when it holds no such association.
     */
    Optional<String> associationArnOf(String name, String instanceId, String region) {
        return associationOf(name, instanceId, region)
                .map(association -> AwsArnUtils.Arn.of("ssm", region, regionResolver.getAccountId(),
                        ASSOCIATION_PREFIX + association.getAssociationId()).toString());
    }

    public synchronized void deleteAssociation(String associationId, String name, String instanceId, String region) {
        SsmAssociation association = describeAssociation(associationId, name, instanceId, region);
        associationStore.delete(regionKey(region, association.getAssociationId()));
        LOG.infov("Deleted association {0} in region {1}", association.getAssociationId(), region);
    }

    // ──────────────────────────── Patch Baselines ────────────────────────────
    // AWS provides a fixed set of AWS-owned predefined patch baselines (one default per operating
    // system). These are static reference data, not customer state, so they live in-memory only.

    private static final List<PatchBaselineIdentity> PREDEFINED_BASELINES = buildPredefinedBaselines();

    private static List<PatchBaselineIdentity> buildPredefinedBaselines() {
        String[][] defs = {
                {"WINDOWS", "AWS-DefaultPatchBaseline", "Windows"},
                {"AMAZON_LINUX", "AWS-AmazonLinuxDefaultPatchBaseline", "Amazon Linux"},
                {"AMAZON_LINUX_2", "AWS-AmazonLinux2DefaultPatchBaseline", "Amazon Linux 2"},
                {"AMAZON_LINUX_2022", "AWS-AmazonLinux2022DefaultPatchBaseline", "Amazon Linux 2022"},
                {"AMAZON_LINUX_2023", "AWS-AmazonLinux2023DefaultPatchBaseline", "Amazon Linux 2023"},
                {"UBUNTU", "AWS-UbuntuDefaultPatchBaseline", "Ubuntu"},
                {"REDHAT_ENTERPRISE_LINUX", "AWS-RedHatDefaultPatchBaseline", "Red Hat Enterprise Linux"},
                {"SUSE", "AWS-SuseDefaultPatchBaseline", "SUSE Linux Enterprise Server"},
                {"CENTOS", "AWS-CentOSDefaultPatchBaseline", "CentOS"},
                {"ORACLE_LINUX", "AWS-OracleLinuxDefaultPatchBaseline", "Oracle Linux"},
                {"DEBIAN", "AWS-DebianDefaultPatchBaseline", "Debian Server"},
                {"MACOS", "AWS-MacOSDefaultPatchBaseline", "macOS"},
                {"RASPBIAN", "AWS-RaspbianDefaultPatchBaseline", "Raspbian"},
                {"ROCKY_LINUX", "AWS-RockyLinuxDefaultPatchBaseline", "Rocky Linux"},
                {"ALMA_LINUX", "AWS-AlmaLinuxDefaultPatchBaseline", "AlmaLinux"},
        };
        List<PatchBaselineIdentity> baselines = new ArrayList<>();
        for (String[] def : defs) {
            String os = def[0];
            String name = def[1];
            String description = "Default Patch Baseline for " + def[2] + " Provided by AWS.";
            baselines.add(new PatchBaselineIdentity(stableBaselineId(name), name, os, description, true));
        }
        return List.copyOf(baselines);
    }

    /** Deterministic AWS-style baseline id (pb-<17 hex>) derived from the baseline name. */
    private static String stableBaselineId(String name) {
        long h = 1125899906842597L;
        for (int i = 0; i < name.length(); i++) {
            h = 31 * h + name.charAt(i);
        }
        String hex = String.format("%016x", h & 0x0FFFFFFFFFFFFFFFL);
        return "pb-0" + hex;
    }

    /**
     * Return AWS-owned predefined patch baselines matching the given DescribePatchBaselines filters
     * (supported keys: OWNER, OPERATING_SYSTEM, NAME_PREFIX).
     * SsmPatchBaselineService owns customer baselines and combines their identities with this catalog.
     */
    public List<PatchBaselineIdentity> describePatchBaselines(Map<String, List<String>> filters) {
        List<String> owners = filters.getOrDefault("OWNER", List.of());
        // This catalog contains only AWS-owned baseline identities.
        if (!owners.isEmpty() && !owners.contains("AWS") && !owners.contains("All")) {
            return List.of();
        }

        List<String> operatingSystems = filters.getOrDefault("OPERATING_SYSTEM", List.of());
        List<String> namePrefixes = filters.getOrDefault("NAME_PREFIX", List.of());

        return PREDEFINED_BASELINES.stream()
                .filter(b -> operatingSystems.isEmpty() || operatingSystems.contains(b.operatingSystem()))
                .filter(b -> namePrefixes.isEmpty()
                        || namePrefixes.stream().anyMatch(prefix -> b.baselineName().startsWith(prefix)))
                .toList();
    }

    /** Return the default patch baseline id for an operating system (defaults to WINDOWS). */
    public String getDefaultPatchBaseline(String operatingSystem) {
        String os = (operatingSystem == null || operatingSystem.isBlank()) ? "WINDOWS" : operatingSystem;
        return PREDEFINED_BASELINES.stream()
                .filter(b -> b.operatingSystem().equals(os))
                .findFirst()
                .map(PatchBaselineIdentity::baselineId)
                .orElseThrow(() -> new AwsException("DoesNotExistException",
                        "No default patch baseline exists for operating system " + os, 400));
    }

    /**
     * Read a service setting for the calling account. Never-customized settings
     * report their account default with status "Default".
     */
    public ServiceSetting getServiceSetting(String settingIdOrArn, String region) {
        String settingId = resolveSettingId(settingIdOrArn, region);
        String defaultValue = requireKnownSetting(settingId);
        return serviceSettingStore.get(settingKey(region, settingId))
                .map(stored -> withCurrentArn(stored, region))
                .orElseGet(() -> defaultSetting(settingId, defaultValue, region));
    }

    /**
     * A stored setting reports the ARN this request would mint, not the one saved with it: a record
     * customized before ARNs followed the deployment's partition holds an {@code aws} ARN, which
     * this request would then refuse as {@code SettingId}.
     */
    private ServiceSetting withCurrentArn(ServiceSetting stored, String region) {
        ServiceSetting setting = new ServiceSetting(stored.getSettingId(), stored.getSettingValue(),
                settingArn(stored.getSettingId(), region), stored.getStatus(), stored.getLastModifiedUser());
        setting.setLastModifiedDate(stored.getLastModifiedDate());
        return setting;
    }

    public void updateServiceSetting(String settingIdOrArn, String settingValue, String region) {
        String settingId = resolveSettingId(settingIdOrArn, region);
        requireKnownSetting(settingId);
        ServiceSetting setting = new ServiceSetting(settingId, settingValue,
                settingArn(settingId, region), "Customized",
                regionResolver.buildGlobalArn("iam", IamResourceType.ROOT.prefix()));
        serviceSettingStore.put(settingKey(region, settingId), setting);
    }

    public ServiceSetting resetServiceSetting(String settingIdOrArn, String region) {
        String settingId = resolveSettingId(settingIdOrArn, region);
        String defaultValue = requireKnownSetting(settingId);
        serviceSettingStore.delete(settingKey(region, settingId));
        return defaultSetting(settingId, defaultValue, region);
    }

    /**
     * AWS takes {@code SettingId} as either the bare id ({@code /ssm/parameter-store/...}) or the
     * setting's full ARN, which is what the Terraform provider sends. An ARN resolves to its id
     * only when it names this caller's partition, region and account; AWS answers every other
     * ARN with a ValidationException, worded per failure as below and checked in this order.
     */
    private String resolveSettingId(String settingIdOrArn, String region) {
        if (!AwsArnUtils.looksLikeArn(settingIdOrArn)) {
            return settingIdOrArn;
        }
        if (!AwsArnUtils.isArn(settingIdOrArn)) {
            throw new AwsException("ValidationException", "Invalid arn: " + settingIdOrArn, 400);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(settingIdOrArn);
        if (!arn.resource().startsWith(SERVICE_SETTING_RESOURCE)) {
            throw new AwsException("ValidationException",
                    "Invalid settingId in ARN format. Relative Id must start with \" servicesetting\" . ", 400);
        }
        boolean callersSetting = "ssm".equals(arn.service())
                && arn.region().equals(region)
                && arn.partition().equals(regionResolver.partitionForRegion(region))
                && arn.accountId().equals(regionResolver.getAccountId());
        if (!callersSetting) {
            throw new AwsException("ValidationException", "Invalid settingId : " + settingIdOrArn + ".", 400);
        }
        String settingId = arn.resource().substring(SERVICE_SETTING_RESOURCE.length());
        if (!settingId.startsWith("/")) {
            throw new AwsException("ValidationException",
                    "The setting id must have fully qualified setting path.", 400);
        }
        return settingId;
    }

    private String requireKnownSetting(String settingId) {
        String defaultValue = SERVICE_SETTING_DEFAULTS.get(settingId);
        if (defaultValue == null) {
            throw new AwsException("ServiceSettingNotFound", null, 400);
        }
        return defaultValue;
    }

    private ServiceSetting defaultSetting(String settingId, String defaultValue, String region) {
        return new ServiceSetting(settingId, defaultValue, settingArn(settingId, region),
                "Default", "System");
    }

    /**
     * Service settings are per-account per-region: LZA assumes a role into each
     * member account before updating, so the caller's resolved account scopes the key.
     */
    private String settingKey(String region, String settingId) {
        return regionResolver.getAccountId() + "::" + regionKey(region, settingId);
    }

    private String settingArn(String settingId, String region) {
        // Setting ids begin with "/", so concatenation yields .../servicesetting/ssm/...
        return regionResolver.buildArn("ssm", region, SERVICE_SETTING_RESOURCE + settingId);
    }

    private static String regionKey(String region, String name) {
        return region + "::" + name;
    }

    private void addHistory(String storageKey, List<ParameterHistory> earlier, Parameter parameter) {
        List<ParameterHistory> history = new ArrayList<>(earlier);
        history.add(new ParameterHistory(parameter));

        while (history.size() > maxParameterHistory) {
            history.removeFirst();
        }

        historyStore.put(storageKey, history);
    }

    /** Deletes a document with every version. One that is still shared stays, as the guide's sharing page says. */
    public synchronized void deleteDocument(String name, String region) {
        String storageKey = regionKey(region, name);
        if (documentStore.get(storageKey).isEmpty()) {
            throw missingDocument(name);
        }
        if (!documentPermissionStore.get(storageKey).orElse(List.of()).isEmpty()) {
            throw new AwsException("InvalidDocumentOperation", "You attempted to delete a document while it is still "
                    + "shared. You must stop sharing the document before you can delete it.", 400);
        }
        documentStore.delete(storageKey);
        documentPermissionStore.delete(storageKey);
    }

    /**
     * Deletes the one version of a document the request names, by its number or by {@code $DEFAULT} or
     * {@code $LATEST}, and keeps the others. The default version stays, as AWS refuses to delete it.
     */
    public synchronized void deleteDocumentVersion(String name, String requested, String region) {
        String storageKey = regionKey(region, name);
        SsmDocument document = documentStore.get(storageKey).orElseThrow(() -> missingDocument(name));
        String version = "$DEFAULT".equals(requested) ? String.valueOf(document.getDefaultVersion())
                : "$LATEST".equals(requested) ? String.valueOf(document.getDocumentVersion()) : requested;
        if (!document.hasVersion(version)) {
            throw missingDocumentVersion(name, version);
        }
        if (version.equals(String.valueOf(document.getDefaultVersion()))) {
            throw new AwsException("InvalidDocumentOperation", "Default version of the document can't be deleted.",
                    400);
        }
        document.deleteVersion(Long.parseLong(version));
        documentStore.put(storageKey, document);
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Parameter parameter : parameterStore.scan(k -> true)) {
            String arn = parameter.getArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "ssm:parameter", "ssm",
                    parsed.region(), parsed.accountId(),
                    parameter.getLastModifiedDate() != null ? parameter.getLastModifiedDate() : Instant.now(),
                    parameter.getTags() != null ? parameter.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("ssm:parameter", "ssm", true));
    }

    /** A document another account owns, which {@code CreateAssociation} runs from that account when it is shared. */
    boolean reachedInItsAccount(String arn, String accountId) {
        return resourceArn(arn)
                .filter(parsed -> !parsed.accountId().isEmpty() && !parsed.accountId().equals(accountId)
                        && parsed.resource().startsWith(DOCUMENT_PREFIX))
                .flatMap(this::storedDocument).isPresent();
    }

    /**
     * The document {@code arn} names, in the account and Region it names, or the one an automation definition's ARN,
     * {@code automation-definition/<document name>:<version>}, runs; an AWS-owned one by its ARN without an account.
     * Read in place; empty for an ARN naming none.
     */
    Optional<SsmDocument> storedDocument(String arn) {
        return resourceArn(arn).flatMap(this::storedDocument);
    }

    /** The Systems Manager ARN {@code arn} is, in its Region's partition; empty for any other text. */
    Optional<AwsArnUtils.Arn> resourceArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "ssm")
                ? Optional.of(AwsArnUtils.parse(arn)).filter(regionResolver::inRegionPartition) : Optional.empty();
    }

    private Optional<SsmDocument> storedDocument(AwsArnUtils.Arn parsed) {
        String resource = parsed.resource();
        String name;
        if (resource.startsWith(DOCUMENT_PREFIX)) {
            name = resource.substring(DOCUMENT_PREFIX.length());
        } else if (resource.startsWith(AUTOMATION_DEFINITION_PREFIX)) {
            String definition = resource.substring(AUTOMATION_DEFINITION_PREFIX.length());
            int version = definition.indexOf(':');
            name = version < 0 ? definition : definition.substring(0, version);
        } else {
            return Optional.empty();
        }
        return parsed.accountId().isEmpty() ? BuiltinAwsDocuments.find(name)
                : AccountAwareStorageBackend.readInAccount(documentStore, parsed.accountId(),
                        regionKey(parsed.region(), name));
    }

    private static boolean isPublicParameterPath(String path) {
        return path != null && (path.equals(PUBLIC_PARAMETER_PATH) || path.startsWith(PUBLIC_PARAMETER_PREFIX));
    }

    private boolean hasPublicParametersUnderPath(String path, String region) {
        if (imageCatalog == null || !isPublicParameterPath(path)) {
            return false;
        }
        String normalizedPath = path.endsWith("/") ? path : path + "/";
        return imageCatalog.publicParameterNames().stream()
                .anyMatch(candidate -> candidate.startsWith(normalizedPath)
                        && publicParameter(candidate, region).isPresent());
    }

    /**
     * The {@code parameter/<name>} ARN a legacy {@code parameter<name>} ARN of the caller's partition, Region and
     * account names, which the tagging operations act on as {@link #parameterTagName} reads it, the account-less ARN
     * of a public image-catalog parameter or path under {@code /aws/service} that no stored parameter takes, or the ARN
     * of an AWS-owned managed document. Other resource identifiers use their regular ARN template.
     */
    Optional<String> find(String type, List<String> names, String region) {
        if (names.size() != 1) {
            return Optional.empty();
        }
        String name = names.getFirst();
        if (SsmResourceType.DOCUMENT.stem().equals(type) && BuiltinAwsDocuments.contains(name)) {
            return Optional.of(documentArn(region, regionResolver.getAccountId(), name));
        }
        if (!SsmResourceType.PARAMETER.stem().equals(type)) {
            return Optional.empty();
        }
        String arn = withLegacyParameterSlash(name, regionResolver.partitionForRegion(region), region,
                regionResolver.getAccountId());
        if (arn != null && !arn.equals(name)) {
            return Optional.of(arn);
        }
        String fullName = "/" + name;
        if (isPublicParameterPath(fullName) && !hasStoredParameterByName(fullName, region)) {
            Optional<Parameter> catalogParameter = publicParameter(fullName, region);
            if (catalogParameter.isPresent()) {
                return Optional.of(catalogParameter.get().getArn());
            }
            if (!hasStoredParametersUnderPath(fullName, region)
                    && hasPublicParametersUnderPath(fullName, region)) {
                return Optional.of(AwsArnUtils.Arn.of("ssm", region, "", parameterResource(fullName)).toString());
            }
        }
        return Optional.empty();
    }

    /** The AWS-owned document {@code SendCommand} runs by its name, whose ARN names no account. */
    Optional<String> resolveNamedForOperation(String operation, String type, String name, String region) {
        if ("ssm:SendCommand".equals(operation) && SsmResourceType.DOCUMENT.stem().equals(type) && isAwsCommandDocument(name)) {
            return Optional.of(new AwsArnUtils.Arn(regionResolver.partitionForRegion(region), "ssm", region,
                    "", SsmResourceType.DOCUMENT.prefix() + name).toString());
        }
        return Optional.empty();
    }

    /** The document {@code StartSession} runs when its request names none. */
    Optional<String> findDefault(String type, String region) {
        return SsmResourceType.DOCUMENT.stem().equals(type)
                ? Optional.of(regionResolver.buildArn("ssm", region,
                        DOCUMENT_PREFIX + SessionDocumentResolver.DEFAULT_DOCUMENT_NAME))
                : Optional.empty();
    }

    /**
     * The node a node-ID member ({@code NODE_ID_MEMBERS}) names: an EC2 instance, or a hybrid-activated managed node,
     * whose IDs the Session Manager guide distinguishes by their "mi-" prefix, as the {@code managed-instance} type's
     * ARN names it.
     */
    List<String> through(String member, String value, String region) {
        if (!NODE_ID_MEMBERS.contains(member) || value == null || !isNodeId(value)) {
            return List.of();
        }
        return List.of(SsmSessionService.isEc2Target(value)
                ? regionResolver.buildArn("ec2", region, Ec2ResourceType.INSTANCE.prefix() + value)
                : regionResolver.buildArn("ssm", region, SsmResourceType.MANAGED_INSTANCE.prefix() + value));
    }

    /** Whether {@code value} is a node's ID. {@link #through} names a node for each of these, so IAM enforcement checks it. */
    static boolean isNodeId(String value) {
        return SsmSessionService.isEc2Target(value) || MANAGED_NODE_TARGET.matcher(value).matches();
    }
}
