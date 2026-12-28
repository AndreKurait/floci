package io.floci.aws.services.appconfig;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.StorageOperations;
import io.floci.aws.services.appconfig.model.AccountSettings;
import io.floci.aws.services.appconfig.model.Application;
import io.floci.aws.services.appconfig.model.ConfigurationContent;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.DeploymentEvent;
import io.floci.aws.services.appconfig.model.DeploymentStrategy;
import io.floci.aws.services.appconfig.model.DeploymentSummary;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersionSummary;
import io.floci.aws.services.appconfig.model.Monitor;
import io.floci.aws.services.appconfig.model.Validator;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import io.smallrye.common.annotation.Identifier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class AppConfigService implements Resettable {
    private static final Logger LOG = Logger.getLogger(AppConfigService.class);
    private static final String READY_FOR_DEPLOYMENT = "ReadyForDeployment";

    private final RegionScopedStorage<Application> applicationStore;
    private final RegionScopedStorage<Environment> environmentStore;
    private final RegionScopedStorage<ConfigurationProfile> profileStore;
    private final RegionScopedStorage<DeploymentStrategy> strategyStore;
    private final StorageBackend<String, HostedConfigurationVersion> versionStore;
    private final StorageBackend<String, Integer> versionCounters;
    private final AppConfigStorage<Deployment> deploymentStore;
    private final StorageBackend<String, ConfigurationContent> sourceContentStore;
    private final StorageBackend<String, String> activeConfigStore; // envId::profileId -> versionNumber
    private final StorageBackend<String, Integer> activeDeployments; // envId::profileId -> deployment number
    private final HostedVersionIndex hostedVersionIndex;
    private final DeletionProtection deletionProtection;
    private final Clock clock;
    private final double deploymentTimeScale;
    private final RegionResolver regions;
    private final AppConfigLambdaValidator lambdaValidator;
    private volatile boolean validationPaused;
    private final AppConfigAlarmMonitor alarms;
    private final AppConfigS3Source s3Source;
    private final AppConfigKeys keys;
    private final Map<String, DeploymentPageToken> deploymentPageTokens = new ConcurrentHashMap<>();
    private final Map<AppConfigStorage.ScopedKey, String> monitorFailures = new ConcurrentHashMap<>();
    private static final int MAX_DEPLOYMENT_PAGE_TOKENS = 1000;
    static final String HOSTED = "hosted";
    private static final String KMS_KEY_IDENTIFIER = "KmsKeyIdentifier";
    private static final int MAX_MONITORS = 5;
    private static final int MAX_VERSION_LABEL_LENGTH = 64;
    private static final int MAX_ARN_LENGTH = 2048;
    private static final String APPLICATION_RESOURCE = AppConfigResourceType.APPLICATION.segment();
    private static final String STRATEGY_RESOURCE = AppConfigResourceType.DEPLOYMENT_STRATEGY.segment();
    private static final String PREDEFINED_STRATEGY_PREFIX = "AppConfig.";
    private static final Pattern ROLE_ARN = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::\\d{12}:"
                    + IamResourceType.ROLE.prefix() + ".*");

    public AppConfigService(StorageFactory storageFactory, RegionResolver regions) {
        this(storageFactory, regions, null, null);
    }

    public AppConfigService(StorageFactory storageFactory, RegionResolver regions, AppConfigAlarmMonitor alarms,
                            AppConfigS3Source s3Source) {
        this(storageFactory, regions, Clock.systemUTC(), alarms, s3Source);
    }

    @Inject
    AppConfigService(StorageFactory storageFactory, RegionResolver regions,
                     @Identifier("appconfig") Clock clock, AppConfigAlarmMonitor alarms,
                     AppConfigS3Source s3Source, EmulatorConfig config, AppConfigLambdaValidator lambdaValidator,
                     AppConfigKeys keys) {
        this(storageFactory, regions, clock, alarms, s3Source,
                config.services().appconfig().deploymentTimeScale(), lambdaValidator, keys);
    }

    AppConfigService(StorageFactory storageFactory, RegionResolver regions, Clock clock,
                     AppConfigAlarmMonitor alarms, AppConfigS3Source s3Source) {
        this(storageFactory, regions, clock, alarms, s3Source, 1.0, null, null);
    }

    AppConfigService(StorageFactory storageFactory, RegionResolver regions, Clock clock,
                     AppConfigAlarmMonitor alarms, AppConfigS3Source s3Source, AppConfigLambdaValidator lambdaValidator) {
        this(storageFactory, regions, clock, alarms, s3Source, 1.0, lambdaValidator, null);
    }

    AppConfigService(StorageFactory storageFactory, RegionResolver regions, Clock clock,
                     AppConfigAlarmMonitor alarms, AppConfigS3Source s3Source, double deploymentTimeScale) {
        this(storageFactory, regions, clock, alarms, s3Source, deploymentTimeScale, null, null);
    }

    /** {@code keys} checks customer managed keys: a service made without it serves no data encrypted with one. */
    AppConfigService(StorageFactory storageFactory, RegionResolver regions, Clock clock,
                     AppConfigAlarmMonitor alarms, AppConfigS3Source s3Source, double deploymentTimeScale,
                     AppConfigLambdaValidator lambdaValidator, AppConfigKeys keys) {
        this.lambdaValidator = lambdaValidator;
        this.keys = keys;
        if (!Double.isFinite(deploymentTimeScale) || deploymentTimeScale <= 0 || deploymentTimeScale > 1) {
            throw new IllegalArgumentException(
                    "floci.services.appconfig.deployment-time-scale must be greater than zero and at most one");
        }
        this.clock = clock;
        this.deploymentTimeScale = deploymentTimeScale;
        this.regions = regions;
        this.alarms = alarms;
        this.s3Source = s3Source;
        this.applicationStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-applications.json", new TypeReference<>() {});
        this.environmentStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-environments.json", new TypeReference<>() {});
        this.profileStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-profiles.json", new TypeReference<>() {});
        this.strategyStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-strategies.json", new TypeReference<>() {});
        this.versionStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-versions.json", new TypeReference<>() {});
        this.versionCounters = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-version-counters.json", new TypeReference<>() {});
        this.deploymentStore = new AppConfigStorage<>(storageFactory, regions,
                "appconfig", "appconfig-deployments.json", new TypeReference<>() {});
        this.hostedVersionIndex = new HostedVersionIndex(regions, versionStore, deploymentStore,
                new RegionScopedStorage<>(storageFactory, regions, "appconfig",
                        "appconfig-last-version-numbers.json", new TypeReference<>() {}), versionCounters);
        this.activeConfigStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-active-configs.json", new TypeReference<>() {});
        this.activeDeployments = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-active-deployments.json", new TypeReference<>() {});
        this.sourceContentStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-source-content.json", new TypeReference<>() {});

        this.deletionProtection = new DeletionProtection(
                new RegionScopedStorage<>(storageFactory, regions,
                        "appconfig", "appconfig-account-settings.json", new TypeReference<>() {}),
                new RegionScopedStorage<>(storageFactory, regions,
                        "appconfig", "appconfig-activity.json", new TypeReference<>() {}), clock);
    }

    // ──────────────────────────── Application ────────────────────────────

    public Application createApplication(Map<String, Object> request) {
        Map<String, String> tags = requestTags(request);
        Application app = new Application();
        app.setId(shortId(7));
        app.setName((String) request.get("Name"));
        app.setDescription((String) request.get("Description"));
        app.setTags(tags);
        applicationStore.put(app.getId(), app);
        return app;
    }

    public Application getApplication(String idOrName) {
        return resolveApplication(idOrName);
    }

    /** {@link #getApplication} under the pins. */
    public Application getApplicationPinned(String identifier, Pins pins) {
        return pinnedApplication(identifier, pins);
    }

    /** The application whose ID or name is {@code idOrName}. */
    public Application resolveApplication(String idOrName) {
        return application(idOrName).orElseThrow(() -> applicationNotFound(idOrName));
    }

    private Optional<Application> application(String idOrName) {
        return applicationStore.get(idOrName)
                .or(() -> uniqueNamed(listApplications().stream()
                        .filter(a -> idOrName.equals(a.getName())).toList(), "Application"));
    }

    public List<Application> listApplications() {
        return applicationStore.scan(k -> true);
    }

    public PaginatedResult<Application> listApplicationsPage(Integer maxResults, String nextToken) {
        String scope = "appconfig-applications:" + regions.getAccountId() + ":" + regions.getRegion();
        return pageAppConfigList(listApplications(), Application::getId, maxResults, nextToken, scope);
    }

    /** The application whose ID is exactly {@code applicationId}; GetApplication also takes a name. */
    public Optional<Application> findApplication(String applicationId) {
        return applicationStore.get(applicationId);
    }

    private AwsException applicationNotFound(String applicationId) {
        return notFound("Application with Id " + applicationId, ".");
    }

    AwsException environmentNotFound(String applicationId, String environmentId) {
        return notFound("Environment with Application Id " + applicationId + " and Environment Id "
                + environmentId, ".");
    }

    AwsException profileNotFound(String applicationId, String profileId) {
        return notFound("Configuration Profile with Application Id " + applicationId
                + " and Configuration Profile Id " + profileId, ".");
    }

    /** AWS ends this one without a period. */
    AwsException hostedVersionNotFound(String applicationId, String profileId, int versionNumber) {
        return notFound("Hosted Configuration Version with Application Id " + applicationId
                + ", Configuration Profile Id " + profileId + ", and Version " + versionNumber, "");
    }

    AwsException deploymentNotFound(String applicationId, String environmentId, int deploymentNumber) {
        return notFound("Deployment with Application Id " + applicationId + ", Environment Id " + environmentId
                + ", and deploymentNumber " + deploymentNumber, ".");
    }

    private static AwsException strategyNotFound(String strategyId) {
        return new AwsException("ResourceNotFoundException",
                "DeploymentStrategy with Id " + strategyId + " could not be found.", 404);
    }

    private AwsException notFound(String resource, String end) {
        return new AwsException("ResourceNotFoundException",
                resource + " could not be found for account " + regions.getAccountId() + end, 404);
    }

    /** The environment {@code environmentId} of {@code applicationId} by ID alone: an ID is never read as a name. */
    private Environment requireEnvironmentById(String applicationId, String environmentId) {
        return environmentStore.get(environmentId)
                .filter(value -> applicationId.equals(value.getApplicationId()))
                .orElseThrow(() -> environmentNotFound(applicationId, environmentId));
    }

    /** The profile {@code profileId} of {@code applicationId} by ID alone. */
    private ConfigurationProfile requireProfileById(String applicationId, String profileId) {
        return profileStore.get(profileId)
                .filter(value -> applicationId.equals(value.getApplicationId()))
                .orElseThrow(() -> profileNotFound(applicationId, profileId));
    }

    /**
     * Resolves a request's parent identifiers. {@code pinned} identifiers are IDs the request already resolved (for
     * IAM, in {@link AppConfigRequestTargets}); they are looked up as IDs only, so a rename or a delete and re-create
     * under the same name between the IAM decision and the handler cannot move the request to another resource.
     */
    private Application application(String identifier, boolean pinned) {
        return pinned ? requireApplicationById(identifier) : resolveApplication(identifier);
    }

    /**
     * The IDs a request's identifiers resolved to for IAM ({@link AppConfigRequestTargets}). A method taking one acts
     * on those resources, found by ID alone, so a rename, or a delete and re-create under the same name, between the
     * IAM decision and the handler cannot move the request to another resource. The environment and profile are
     * selected with the application identifier as the request wrote it, as IAM selected them.
     */
    public interface Pins {
        String applicationId(String application);

        String environmentId(String application, String environment);

        String profileId(String application, String profile);
    }

    private Application pinnedApplication(String identifier, Pins pins) {
        return pins == null ? resolveApplication(identifier) : requireApplicationById(pins.applicationId(identifier));
    }

    private Environment pinnedEnvironment(String applicationId, String applicationIdentifier, String identifier,
                                          Pins pins) {
        return pins == null ? resolveEnvironment(applicationId, identifier)
                : requireEnvironmentById(applicationId, pins.environmentId(applicationIdentifier, identifier));
    }

    private ConfigurationProfile pinnedProfile(String applicationId, String applicationIdentifier, String identifier,
                                               Pins pins) {
        return pins == null ? resolveConfigurationProfile(applicationId, identifier)
                : requireProfileById(applicationId, pins.profileId(applicationIdentifier, identifier));
    }

    /** The environment {@code identifier} names under the pins, as {@link #resolveEnvironment} finds it without them. */
    public Environment resolveEnvironment(String applicationId, String applicationIdentifier, String identifier,
                                          Pins pins) {
        return pinnedEnvironment(applicationId, applicationIdentifier, identifier, pins);
    }

    /** The profile {@code identifier} names under the pins, as {@link #resolveConfigurationProfile} finds it without them. */
    public ConfigurationProfile resolveConfigurationProfile(String applicationId, String applicationIdentifier,
                                                            String identifier, Pins pins) {
        return pinnedProfile(applicationId, applicationIdentifier, identifier, pins);
    }

    private Environment environment(String applicationId, String identifier, boolean pinned) {
        return pinned ? requireEnvironmentById(applicationId, identifier) : resolveEnvironment(applicationId, identifier);
    }

    private ConfigurationProfile profile(String applicationId, String identifier, boolean pinned) {
        return pinned ? requireProfileById(applicationId, identifier)
                : resolveConfigurationProfile(applicationId, identifier);
    }

    private Application requireApplicationById(String applicationId) {
        return applicationStore.get(applicationId)
                .orElseThrow(() -> applicationNotFound(applicationId));
    }

    public synchronized void deleteApplication(String idOrName) {
        applicationStore.get(idOrName)
                .or(() -> listApplications().stream().filter(a -> idOrName.equals(a.getName())).findFirst())
                .ifPresent(application -> applicationStore.delete(application.getId()));
    }

    /**
     * Deletes the application whose ID is exactly {@code applicationId}; nothing happens when there
     * is no such application. Unlike {@link #deleteApplication}, it never falls back to a name, so a
     * CloudFormation delete of an application already deleted through the API leaves another
     * application named like its ID alone.
     */
    public synchronized void deleteApplicationById(String applicationId) {
        applicationStore.get(applicationId).ifPresent(application -> applicationStore.delete(applicationId));
    }

    /**
     * DeleteApplication: the application IAM resolved is the one deleted, and as on AWS one that does not exist is
     * not found. {@link #deleteApplication} leaves that a no-op.
     */
    public synchronized void deleteApplicationPinned(String identifier, Pins pins) {
        applicationStore.delete(pinnedApplication(identifier, pins).getId());
    }

    /** Updates only the application fields present in an UpdateApplication request. */
    public synchronized Application updateApplication(String applicationIdentifier, Map<String, Object> request) {
        return updateApplicationPinned(applicationIdentifier, request, null);
    }

    /** {@link #updateApplication} under the pins. */
    public synchronized Application updateApplicationPinned(String applicationIdentifier, Map<String, Object> request,
                                                            Pins pins) {
        if (request.containsKey("Name") && !(request.get("Name") instanceof String)) {
            throw new AwsException("BadRequestException", "Name must be a string", 400);
        }
        if (request.containsKey("Description") && !(request.get("Description") instanceof String)) {
            throw new AwsException("BadRequestException", "Description must be a string", 400);
        }
        Application app = pinnedApplication(applicationIdentifier, pins);
        String name = request.containsKey("Name") ? (String) request.get("Name") : app.getName();
        String description = request.containsKey("Description")
                ? (String) request.get("Description") : app.getDescription();
        return updateApplication(app.getId(), name, description);
    }

    /**
     * Sets the name and description of the application whose ID is {@code applicationId}, as a
     * CloudFormation update of {@code AWS::AppConfig::Application} does: both are written, so a null
     * description clears it.
     */
    public synchronized Application updateApplication(String applicationId, String name, String description) {
        Application app = copy(requireApplicationById(applicationId));
        app.setName(name);
        app.setDescription(description);
        applicationStore.put(app.getId(), app);
        return app;
    }

    // ──────────────────────────── Environment ────────────────────────────

    public Environment createEnvironment(String applicationIdentifier, Map<String, Object> request) {
        return createEnvironmentWith(applicationIdentifier, request, null);
    }

    /** {@link #createEnvironment} under the pins, atomic with the check that the application still exists. */
    public synchronized Environment createEnvironmentPinned(String applicationIdentifier, Map<String, Object> request,
                                                            Pins pins) {
        return createEnvironmentWith(applicationIdentifier, request, pins);
    }

    private Environment createEnvironmentWith(String applicationIdentifier, Map<String, Object> request, Pins pins) {
        List<Monitor> monitors = monitors(request.get("Monitors"));
        Map<String, String> tags = requestTags(request);
        String appId = pinnedApplication(applicationIdentifier, pins).getId();
        Environment env = new Environment();
        env.setId(shortId(7));
        env.setApplicationId(appId);
        env.setName((String) request.get("Name"));
        env.setDescription((String) request.get("Description"));
        env.setState(READY_FOR_DEPLOYMENT);
        env.setMonitors(monitors);
        env.setTags(tags);
        environmentStore.put(env.getId(), env);
        deletionProtection.created(env.getId());
        return env;
    }

    public synchronized Environment getEnvironment(String applicationIdentifier, String environmentIdentifier) {
        return withState(storedEnvironment(applicationIdentifier, environmentIdentifier));
    }

    /**
     * {@link #getEnvironment} for identifiers already resolved to IDs: the environment {@code environmentId} of
     * {@code applicationId}, with the State AppConfig reports for it, without resolving a name again. Atomic with the
     * deployments the State follows, as {@link #getEnvironment} is.
     */
    public synchronized Environment getEnvironmentById(String applicationId, String environmentId) {
        Environment environment = environmentStore.get(environmentId)
                .filter(value -> applicationId.equals(value.getApplicationId()))
                .orElseThrow(() -> environmentNotFound(applicationId, environmentId));
        return withState(environment);
    }

    /** Fails as {@link #getEnvironment} does when the environment does not exist, without deriving its state. */
    public void requireEnvironment(String applicationIdentifier, String environmentIdentifier) {
        storedEnvironment(applicationIdentifier, environmentIdentifier);
    }

    private Environment storedEnvironment(String applicationIdentifier, String environmentIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        return resolveEnvironment(appId, environmentIdentifier);
    }

    /** {@link #withState(Environment, List)} over the environment's own deployments. */
    private Environment withState(Environment env) {
        String prefix = env.getApplicationId() + "::" + env.getId() + "::";
        return withState(env, deploymentStore.scan(key -> key.startsWith(prefix)));
    }

    /**
     * A copy of the environment whose State is the one AppConfig reports for it, which follows its
     * deployments: {@code Deploying} while one is deploying or baking, otherwise the outcome of the
     * latest one. AppConfig writes this State in CamelCase ({@code ReadyForDeployment},
     * {@code RolledBack}...) even though its API model lists the values in upper case, as the
     * deployment states are.
     */
    Environment withState(Environment env, List<Deployment> deployments) {
        List<Deployment> current = deployments.stream()
                .sorted(Comparator.comparingInt(Deployment::getDeploymentNumber).reversed())
                .map(this::environmentDeployment)
                .toList();
        String state = READY_FOR_DEPLOYMENT;
        if (current.stream().anyMatch(d -> "DEPLOYING".equals(d.getState()) || "BAKING".equals(d.getState()))) {
            state = "Deploying";
        } else {
            Optional<Deployment> latest = current.stream()
                    .max(Comparator.comparingInt(Deployment::getDeploymentNumber));
            if (latest.isPresent()) {
                state = switch (String.valueOf(latest.get().getState())) {
                    case "ROLLING_BACK" -> "RollingBack";
                    case "ROLLED_BACK" -> "RolledBack";
                    case "REVERTED" -> "Reverted";
                    default -> READY_FOR_DEPLOYMENT;
                };
            }
        }
        Environment answer = copy(env);
        answer.setState(state);
        return answer;
    }

    private Deployment environmentDeployment(Deployment deployment) {
        String key = deployment.getApplicationId() + "::" + deployment.getEnvironmentId()
                + "::" + deployment.getDeploymentNumber();
        Deployment current = deploymentStore.get(key).orElse(deployment);
        try {
            return refreshDeployment(current);
        } catch (AwsException failure) {
            LOG.debugv(failure, "Retaining deployment {0} state for environment response: {1}",
                    deployment.getDeploymentNumber(), failure.getMessage());
            return deploymentStore.get(key).orElse(current);
        }
    }

    /**
     * Deletes the environment unless deletion protection, as {@code protectionCheck} asks for it, keeps it. A null
     * check leaves it to the account's setting.
     */
    public synchronized void deleteEnvironment(String applicationIdentifier, String environmentIdentifier,
                                               String protectionCheck) {
        deleteEnvironmentPinned(applicationIdentifier, environmentIdentifier, protectionCheck, null);
    }

    /** {@link #deleteEnvironment} under the pins. */
    public synchronized void deleteEnvironmentPinned(String applicationIdentifier, String environmentIdentifier,
                                                     String protectionCheck, Pins pins) {
        Application application = pinnedApplication(applicationIdentifier, pins);
        Environment environment = pinnedEnvironment(application.getId(), applicationIdentifier,
                environmentIdentifier, pins);
        deletionProtection.requireInactive(environment.getId(), "Environment " + environment.getName(), protectionCheck);
        removeEnvironment(application.getId(), environment.getId());
    }

    /**
     * Deletes the environment whose ID is exactly {@code environmentId}, with its deployments,
     * without resolving its application, which may already be deleted; nothing happens when there
     * is no such environment. The CloudFormation provisioner deletes environments this way: an
     * update that moves an environment to another application and removes the old one deletes that
     * application before the environment it displaced.
     */
    public synchronized void deleteEnvironmentById(String environmentId) {
        environmentStore.get(environmentId).ifPresent(env -> removeEnvironment(env.getApplicationId(), env.getId()));
    }

    public synchronized void deleteEnvironmentById(String applicationId, String environmentId) {
        Environment environment = environmentStore.get(environmentId)
                .filter(value -> applicationId.equals(value.getApplicationId()))
                .orElseThrow(() -> environmentNotFound(applicationId, environmentId));
        removeEnvironment(applicationId, environment.getId());
    }

    private void removeEnvironment(String appId, String envId) {
        StorageOperations.deleteByPrefix(deploymentStore, appId + "::" + envId + "::");
        StorageOperations.deleteByPrefix(activeConfigStore, envId + "::");
        StorageOperations.deleteByPrefix(activeDeployments, envId + "::");

        String deploymentScope = deploymentScope(appId, envId);
        deploymentPageTokens.entrySet().removeIf(entry -> entry.getValue().scope().equals(deploymentScope));
        environmentStore.delete(envId);
        deletionProtection.deleted(envId);
    }

    /** The environment of {@code appId} whose ID or name is {@code idOrName}. */
    public Environment resolveEnvironment(String appId, String idOrName) {
        // An exact ID always wins over another environment's name, and a direct lookup skips the scan.
        return environmentStore.get(idOrName)
                .filter(e -> appId.equals(e.getApplicationId()))
                .or(() -> uniqueNamed(listEnvironments(appId).stream()
                        .filter(e -> idOrName.equals(e.getName())).toList(), "Environment"))
                .orElseThrow(() -> environmentNotFound(appId, idOrName));
    }

    public List<Environment> listEnvironments(String applicationIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        return environmentStore.scan(k -> true).stream()
                .filter(e -> e.getApplicationId().equals(appId))
                .toList();
    }

    public synchronized PaginatedResult<Environment> listEnvironmentsPage(String applicationIdentifier,
                                                                           Integer maxResults, String nextToken) {
        return listEnvironmentsPagePinned(applicationIdentifier, maxResults, nextToken, null);
    }

    /** {@link #listEnvironmentsPage} under the pins. */
    public synchronized PaginatedResult<Environment> listEnvironmentsPagePinned(String applicationIdentifier,
                                                                                Integer maxResults, String nextToken,
                                                                                Pins pins) {
        String appId = pinnedApplication(applicationIdentifier, pins).getId();
        String scope = "appconfig-environments:" + regions.getAccountId() + ":" + regions.getRegion() + ":" + appId;
        PaginatedResult<Environment> page = pageAppConfigList(listEnvironments(appId), Environment::getId,
                maxResults, nextToken, scope);
        // One scan of the application's deployments serves the whole page.
        Map<String, List<Deployment>> deployments = deploymentStore.scan(key -> key.startsWith(appId + "::")).stream()
                .filter(deployment -> deployment.getEnvironmentId() != null)
                .collect(Collectors.groupingBy(Deployment::getEnvironmentId));
        return new PaginatedResult<>(page.items().stream()
                .map(env -> withState(env, deployments.getOrDefault(env.getId(), List.of())))
                .toList(), page.nextToken());
    }

    /** The environment whose ID is exactly {@code environmentId}, in whichever application holds it. */
    public Optional<Environment> findEnvironment(String environmentId) {
        return environmentStore.get(environmentId);
    }

    /** Applies only members supplied to the native UpdateEnvironment operation. */
    public synchronized Environment updateEnvironment(String applicationIdentifier, String environmentIdentifier,
                                                      Map<String, Object> request) {
        return updateEnvironmentPinned(applicationIdentifier, environmentIdentifier, request, null);
    }

    /** {@link #updateEnvironment} under the pins. */
    public synchronized Environment updateEnvironmentPinned(String applicationIdentifier,
                                                            String environmentIdentifier,
                                                            Map<String, Object> request, Pins pins) {
        AppConfigUpdateRequest.environment(request);
        List<Monitor> checked = monitors(request.get("Monitors"));
        if (checked != null && checked.stream().anyMatch(monitor -> monitor.alarmRoleArn() == null)) {
            // UpdateEnvironment requires the role its model leaves optional.
            throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNull("alarmRoleArn") + ".");
        }
        String appId = pinnedApplication(applicationIdentifier, pins).getId();
        Environment environment = copy(pinnedEnvironment(appId, applicationIdentifier, environmentIdentifier, pins));
        if (request.get("Name") != null) {
            environment.setName((String) request.get("Name"));
        }
        if (request.get("Description") != null) {
            environment.setDescription((String) request.get("Description"));
        }
        if (request.get("Monitors") != null) {
            environment.setMonitors(checked);
        }
        environmentStore.putAllAtomically(Map.of(environment.getId(), environment));
        return withState(environment);
    }

    /**
     * Sets the name, description and monitors of an environment, as a CloudFormation update of
     * {@code AWS::AppConfig::Environment} does: all three are written, so a null description or
     * monitor list clears it. The monitors are checked as CreateEnvironment checks them, before
     * anything is written. The native PATCH overload preserves omitted members instead.
     * The answer carries the State that {@link #getEnvironment} reports.
     */
    public synchronized Environment updateEnvironment(String applicationId, String environmentId, String name,
                                                      String description, Object monitors) {
        return storeEnvironment(applicationId, environmentId, name, description, monitors(monitors));
    }

    /** Puts an environment back as it was, for a CloudFormation update rolled back. */
    public synchronized Environment restoreEnvironment(String applicationId, String environmentId, String name,
                                                       String description, Object monitors) {
        return storeEnvironment(applicationId, environmentId, name, description, monitors(monitors));
    }

    private Environment storeEnvironment(String applicationId, String environmentId, String name, String description,
                                         List<Monitor> checked) {
        Environment env = copy(environmentStore.get(environmentId)
                .filter(e -> applicationId.equals(e.getApplicationId()))
                .orElseThrow(() -> environmentNotFound(applicationId, environmentId)));
        env.setName(name);
        env.setDescription(description);
        env.setMonitors(checked);
        environmentStore.put(env.getId(), env);
        return withState(env);
    }

    /**
     * The request's Monitors, checked against the limits AWS documents for CreateEnvironment: each needs an AlarmArn,
     * and its AlarmRoleArn is optional ("Required: No" in the API reference's Monitor), an IAM role ARN when given.
     */
    private static List<Monitor> monitors(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> entries) || entries.size() > MAX_MONITORS) {
            throw new AwsException("BadRequestException", "Monitors must be a list of at most " + MAX_MONITORS + " monitors", 400);
        }
        List<Monitor> result = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> monitor)
                    || !(monitor.get("AlarmArn") instanceof String alarmArn)
                    || alarmArn.isEmpty() || alarmArn.length() > MAX_ARN_LENGTH) {
                throw new AwsException("BadRequestException",
                        "Each monitor requires a string AlarmArn of 1 to " + MAX_ARN_LENGTH + " characters", 400);
            }
            Object role = monitor.get("AlarmRoleArn");
            if (role != null && (!(role instanceof String roleArn)
                    || roleArn.length() > MAX_ARN_LENGTH || !ROLE_ARN.matcher(roleArn).matches())) {
                throw new AwsException("BadRequestException", "AlarmRoleArn must be the ARN of an IAM role", 400);
            }
            result.add(new Monitor(alarmArn, (String) role));
        }
        return result;
    }

    // ──────────────────────────── Configuration Profile ────────────────────────────

    public ConfigurationProfile createConfigurationProfile(String applicationIdentifier, Map<String, Object> request) {
        return createConfigurationProfileWith(applicationIdentifier, request, null);
    }

    /** {@link #createConfigurationProfile} under the pins, atomic with the check that the application still exists. */
    public synchronized ConfigurationProfile createConfigurationProfilePinned(String applicationIdentifier,
                                                                              Map<String, Object> request, Pins pins) {
        return createConfigurationProfileWith(applicationIdentifier, request, pins);
    }

    private ConfigurationProfile createConfigurationProfileWith(String applicationIdentifier,
                                                                Map<String, Object> request, Pins pins) {
        String appId = pinnedApplication(applicationIdentifier, pins).getId();
        Map<String, String> tags = requestTags(request);
        ConfigurationProfile profile = new ConfigurationProfile();
        profile.setId(shortId(7));
        profile.setApplicationId(appId);
        profile.setName((String) request.get("Name"));
        profile.setDescription((String) request.get("Description"));
        profile.setLocationUri((String) request.get("LocationUri"));
        String type = (String) request.get("Type");
        profile.setType(type == null && (HOSTED.equals(profile.getLocationUri()) || AppConfigS3Source.matches(profile))
                ? "AWS.Freeform" : type);
        Object role = request.get("RetrievalRoleArn");
        if (role != null && !(role instanceof String)) {
            throw new AwsException("BadRequestException", "RetrievalRoleArn must be a string.", 400);
        }
        profile.setRetrievalRoleArn((String) role);
        setKmsKey(profile, requestText(request, KMS_KEY_IDENTIFIER, 1, 2048, true));
        AppConfigS3Source.validateProfile(profile);
        profile.setValidators(AppConfigValidators.parse(request.get("Validators"), profile.getType()));
        profile.setTags(tags);
        profileStore.put(profile.getId(), profile);
        deletionProtection.created(profile.getId());
        return profile;
    }

    public ConfigurationProfile getConfigurationProfile(String applicationIdentifier, String profileIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        return resolveConfigurationProfile(appId, profileIdentifier);
    }

    /** {@link #getConfigurationProfile} under the pins. */
    public synchronized ConfigurationProfile getConfigurationProfilePinned(String applicationIdentifier,
                                                                           String profileIdentifier, Pins pins) {
        String appId = pinnedApplication(applicationIdentifier, pins).getId();
        return pinnedProfile(appId, applicationIdentifier, profileIdentifier, pins);
    }

    /** The configuration profile of {@code appId} whose ID or name is {@code idOrName}. */
    public ConfigurationProfile resolveConfigurationProfile(String appId, String idOrName) {
        return profileStore.get(idOrName)
                .filter(p -> appId.equals(p.getApplicationId()))
                .or(() -> uniqueNamed(listConfigurationProfiles(appId).stream()
                        .filter(p -> idOrName.equals(p.getName())).toList(), "Configuration profile"))
                .orElseThrow(() -> profileNotFound(appId, idOrName));
    }

    private static <T> Optional<T> uniqueNamed(List<T> matches, String resourceType) {
        if (matches.size() > 1) {
            throw new AwsException("BadRequestException",
                    resourceType + " name is ambiguous; use its ID.", 400);
        }
        return matches.stream().findFirst();
    }

    public List<ConfigurationProfile> listConfigurationProfiles(String applicationIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        return profileStore.scan(k -> true).stream()
                .filter(p -> p.getApplicationId().equals(appId))
                .toList();
    }

    public PaginatedResult<ConfigurationProfile> listConfigurationProfilesPage(String applicationIdentifier,
                                                                                Integer maxResults, String nextToken) {
        return listConfigurationProfilesPagePinned(applicationIdentifier, maxResults, nextToken, null);
    }

    /** {@link #listConfigurationProfilesPage} under the pins. */
    public synchronized PaginatedResult<ConfigurationProfile> listConfigurationProfilesPagePinned(
            String applicationIdentifier, Integer maxResults, String nextToken, Pins pins) {
        String appId = pinnedApplication(applicationIdentifier, pins).getId();
        String scope = "appconfig-profiles:" + regions.getAccountId() + ":" + regions.getRegion() + ":" + appId;
        return pageAppConfigList(listConfigurationProfiles(appId), ConfigurationProfile::getId,
                maxResults, nextToken, scope);
    }

    /** The configuration profile whose ID is exactly {@code profileId}, in whichever application holds it. */
    public Optional<ConfigurationProfile> findConfigurationProfile(String profileId) {
        return profileStore.get(profileId);
    }

    /** Applies only supplied fields, validating the complete profile before storage. */
    public synchronized ConfigurationProfile updateConfigurationProfile(String applicationIdentifier,
                                                                        String profileIdentifier,
                                                                        Map<String, Object> request) {
        return updateConfigurationProfilePinned(applicationIdentifier, profileIdentifier, request, null);
    }

    /** {@link #updateConfigurationProfile} under the pins. */
    public synchronized ConfigurationProfile updateConfigurationProfilePinned(String applicationIdentifier,
                                                                              String profileIdentifier,
                                                                              Map<String, Object> request, Pins pins) {
        if (request.containsKey("Type")) {
            throw new AwsException("BadRequestException",
                    "The Type of a configuration profile cannot be changed.", 400);
        }
        String appId = pinnedApplication(applicationIdentifier, pins).getId();
        ConfigurationProfile profile = copy(pinnedProfile(appId, applicationIdentifier, profileIdentifier, pins));
        if (request.containsKey("Name")) {
            profile.setName(requestText(request, "Name", 1, 128, false));
        }
        if (request.containsKey("Description")) {
            profile.setDescription(requestText(request, "Description", 0, 1024, true));
        }
        if (request.containsKey("RetrievalRoleArn")) {
            profile.setRetrievalRoleArn(requestText(request, "RetrievalRoleArn", 1, 2048, true));
        }
        if (request.containsKey("Validators")) {
            profile.setValidators(AppConfigValidators.parse(request.get("Validators"), profile.getType()));
        }
        if (request.containsKey(KMS_KEY_IDENTIFIER)) {
            setKmsKey(profile, requestText(request, KMS_KEY_IDENTIFIER, 0, 2048, true));
        }
        AppConfigS3Source.validateProfile(profile);
        profileStore.put(profile.getId(), profile);
        return profile;
    }

    /**
     * Sets every mutable property of a configuration profile, as a CloudFormation update of
     * {@code AWS::AppConfig::ConfigurationProfile} does: all are written, so one {@code properties} leaves out is
     * cleared.
     */
    public synchronized ConfigurationProfile replaceConfigurationProfile(String applicationId, String profileId,
                                                                         Map<String, Object> properties) {
        ConfigurationProfile profile = copy(profileStore.get(profileId)
                .filter(value -> applicationId.equals(value.getApplicationId()))
                .orElseThrow(() -> profileNotFound(applicationId, profileId)));
        profile.setName((String) properties.get("Name"));
        profile.setDescription((String) properties.get("Description"));
        profile.setRetrievalRoleArn((String) properties.get("RetrievalRoleArn"));
        profile.setValidators(AppConfigValidators.parse(properties.get("Validators"), profile.getType()));
        setKmsKey(profile, (String) properties.get(KMS_KEY_IDENTIFIER));
        AppConfigS3Source.validateProfile(profile);
        profileStore.put(profile.getId(), profile);
        return profile;
    }

    private static String requestText(Map<String, Object> request, String field, int minimum,
                                      int maximum, boolean nullable) {
        Object value = request.get(field);
        if (value == null && nullable) {
            return null;
        }
        if (!(value instanceof String text) || text.length() < minimum || text.length() > maximum) {
            throw new AwsException("BadRequestException",
                    field + " must be a string of " + minimum + " to " + maximum + " characters.", 400);
        }
        return text;
    }

    /** An empty identifier takes the customer managed key off the profile. */
    private void setKmsKey(ConfigurationProfile profile, String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            profile.setKmsKeyIdentifier(null);
            profile.setKmsKeyArn(null);
            return;
        }
        if (!HOSTED.equals(profile.getLocationUri())) {
            throw new AwsException("BadRequestException", "KmsKeyIdentifier applies only to AppConfig hosted "
                    + "configuration data. For non-hosted configuration sources, configure encryption in the "
                    + "corresponding service.", 400);
        }
        profile.setKmsKeyIdentifier(identifier);
        profile.setKmsKeyArn(kmsKeyArn(identifier));
    }

    /** The ARN an answer gives for the key a request names by its ID or ARN, or by an alias, which stays one. */
    private String kmsKeyArn(String identifier) {
        if (AwsArnUtils.looksLikeArn(identifier)) {
            return identifier;
        }
        String resource = identifier.startsWith("alias/") ? identifier : "key/" + identifier;
        return regions.buildArn("kms", regions.getRegion(), resource);
    }

    /** Refuses the version of the profile that a validator of the profile refuses. */
    public void validateConfiguration(String applicationIdentifier, String profileIdentifier, String version) {
        validateConfiguration(applicationIdentifier, profileIdentifier, version, false);
    }

    /** {@link #validateConfiguration} for a request's already resolved application and profile IDs. */
    public void validateConfigurationById(String applicationId, String profileId, String version) {
        validateConfiguration(applicationId, profileId, version, true);
    }

    private void validateConfiguration(String applicationIdentifier, String profileIdentifier, String version,
                                       boolean pinned) {
        ConfigurationProfile profile;
        HostedConfigurationVersion hosted = null;
        ConfigurationContent source = null;
        synchronized (this) {
            String appId = application(applicationIdentifier, pinned).getId();
            profile = profile(appId, profileIdentifier, pinned);
            if (HOSTED.equals(profile.getLocationUri())) {
                hosted = validationVersion(profile, version);
            } else if (AppConfigS3Source.matches(profile)) {
                source = s3Source.retrieve(profile, version);
            }
        }
        if (hosted != null) {
            runValidators(profile, hosted);
        } else {
            AppConfigValidators.validate(profile.getValidators(), validationContent(version, source));
        }
    }

    private HostedConfigurationVersion validationVersion(ConfigurationProfile profile, String version) {
        return selectHostedVersion(profile, version).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", "Hosted configuration version not found", 404));
    }

    /** The hosted version StartDeployment names; AWS names the profile and the number or label it has none for. */
    private HostedConfigurationVersion versionToDeploy(ConfigurationProfile profile, String version) {
        return selectHostedVersion(profile, version).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "Could not find configuration " + profile.getName() + " with version "
                        + (isVersionNumber(version) ? "number " : "label ") + version, 404));
    }

    private static byte[] validationContent(String version, ConfigurationContent source) {
        if (version == null || version.isEmpty() || version.length() > 1024) {
            throw new AwsException("BadRequestException", "ConfigurationVersion must contain 1 to 1024 characters.", 400);
        }
        if (source != null) {
            return source.content();
        }
        throw new AwsException("BadRequestException", "This configuration source cannot currently be validated.", 400);
    }

    /**
     * Deletes the profile unless it still has hosted configuration versions or deletion protection, as
     * {@code protectionCheck} asks for it, keeps it. A null check leaves it to the account's setting.
     */
    public synchronized void deleteConfigurationProfile(String applicationIdentifier, String profileIdentifier,
                                                        String protectionCheck) {
        String appId = resolveApplication(applicationIdentifier).getId();
        // Unlike deleteApplication (a single, unscoped ID), a profile is nested under an
        // application - a mismatched appId must not be able to delete another application's
        // profile just because its bare profileId is guessed/known. A profileId that doesn't
        // exist at all is still an idempotent no-op, matching deleteApplication's convention;
        // only an existing-but-wrongly-scoped one is rejected.
        ConfigurationProfile exactProfile = profileStore.get(profileIdentifier).orElse(null);
        ConfigurationProfile profile = exactProfile != null && appId.equals(exactProfile.getApplicationId())
                ? exactProfile
                : listConfigurationProfiles(appId).stream()
                    .filter(candidate -> profileIdentifier.equals(candidate.getName()))
                    .findFirst()
                    .orElse(null);
        if (profile == null && exactProfile != null) {
            throw profileNotFound(appId, profileIdentifier);
        }
        if (profile == null) {
            return;
        }
        removeUnusedProfile(profile, protectionCheck);
    }

    private void removeUnusedProfile(ConfigurationProfile profile, String protectionCheck) {
        String versions = profile.getApplicationId() + "::" + profile.getId() + "::";
        if (versionStore.keys().stream().anyMatch(key -> key.startsWith(versions))) {
            throw new AwsException("BadRequestException", "Cannot delete configuration profile " + profile.getId()
                    + " because there are still hosted configuration versions existing under it.", 400);
        }
        deletionProtection.requireInactive(profile.getId(), "Configuration profile " + profile.getName(),
                protectionCheck);
        removeConfigurationProfile(profile.getApplicationId(), profile.getId());
    }

    // ──────────────────────────── Account settings ────────────────────────────

    public synchronized AccountSettings getAccountSettings() {
        return deletionProtection.settings();
    }

    public synchronized AccountSettings updateAccountSettings(JsonNode request) {
        return deletionProtection.update(request);
    }

    /** Notes that a configuration was read through the environment and the profile, for deletion protection. */
    synchronized void configurationRead(String environmentId, String profileId) {
        if (environmentStore.get(environmentId).isPresent()) {
            deletionProtection.read(environmentId);
        }
        if (profileStore.get(profileId).isPresent()) {
            deletionProtection.read(profileId);
        }
    }

    /**
     * DeleteConfigurationProfile: the profile IAM resolved is the one deleted, and as on AWS one that is not this
     * application's is not found. {@link #deleteConfigurationProfile} leaves one that does not exist a no-op.
     */
    public synchronized void deleteConfigurationProfilePinned(String applicationIdentifier, String profileIdentifier,
                                                              String protectionCheck, Pins pins) {
        String appId = pinnedApplication(applicationIdentifier, pins).getId();
        removeUnusedProfile(pinnedProfile(appId, applicationIdentifier, profileIdentifier, pins), protectionCheck);
    }

    /**
     * Deletes the configuration profile whose ID is exactly {@code profileId}, with its hosted
     * configuration versions, without resolving its application, which may already be deleted;
     * nothing happens when there is no such profile. The CloudFormation provisioner deletes profiles
     * this way: an update that moves a profile to another application and removes the old one
     * deletes that application before the profile it displaced.
     */
    public synchronized void deleteConfigurationProfileById(String profileId) {
        profileStore.get(profileId)
                .ifPresent(profile -> removeConfigurationProfile(profile.getApplicationId(), profile.getId()));
    }

    public synchronized void deleteConfigurationProfileById(String applicationId, String profileId) {
        ConfigurationProfile profile = profileStore.get(profileId).orElse(null);
        if (profile == null) {
            return;
        }
        if (!applicationId.equals(profile.getApplicationId())) {
            throw profileNotFound(applicationId, profileId);
        }
        removeConfigurationProfile(applicationId, profileId);
    }

    private void removeConfigurationProfile(String appId, String profileId) {
        // A hosted configuration version isn't independently addressable outside its profile's
        // lifecycle - cascade the delete so a caller can't still fetch versions for a profile
        // that's supposedly gone.
        StorageOperations.deleteByPrefix(versionStore, appId + "::" + profileId + "::");
        StorageOperations.deleteByPrefix(sourceContentStore, appId + "::" + profileId + "::");
        versionCounters.delete(appId + "::" + profileId);
        hostedVersionIndex.deleteProfile(appId, profileId);
        profileStore.delete(profileId);
        deletionProtection.deleted(profileId);
    }

    /**
     * Runs the validators of the profile over the version. The caller does not hold this service's lock, since a
     * Lambda validator can take seconds and can call AppConfig itself.
     */
    private void runValidators(ConfigurationProfile profile, HostedConfigurationVersion version) {
        List<Validator> validators = profile.getValidators();
        for (Validator validator : validators == null ? List.<Validator>of() : validators) {
            if (Validator.LAMBDA.equals(validator.type())) {
                if (validationPaused || lambdaValidator == null) {
                    throw new AwsException("BadRequestException", "Lambda validator execution is unavailable.", 400);
                }
                lambdaValidator.validate(validator.content(), profile, version);
            } else {
                AppConfigValidators.validate(List.of(validator), version.getContent());
            }
        }
    }

    @Override
    public synchronized void beforeReset() {
        // The writes of a deployment check this under the same monitor, so nothing validated before
        // the reset is written into the cleared storage.
        validationPaused = true;
    }

    @Override
    public synchronized void clear() {
        // StorageFactory owns the stores. The new runtime state is only the admission fence.
    }

    @Override
    public synchronized void afterReset() {
        validationPaused = false;
    }

    // ──────────────────────────── Hosted Configuration Version ────────────────────────────

    public HostedConfigurationVersion createHostedConfigurationVersion(String applicationIdentifier,
                                                                         String profileIdentifier,
                                                                         byte[] content,
                                                                         String contentType,
                                                                         String description) {
        return createHostedConfigurationVersion(applicationIdentifier, profileIdentifier,
                content, contentType, description, null, null);
    }

    /** Creates an unlabeled version with an optimistic latest-version check. */
    public synchronized HostedConfigurationVersion createHostedConfigurationVersion(
            String applicationIdentifier, String profileIdentifier, byte[] content, String contentType,
            String description, Integer latestVersionNumber) {
        return createHostedConfigurationVersion(applicationIdentifier, profileIdentifier, content, contentType,
                description, null, latestVersionNumber);
    }

    public synchronized HostedConfigurationVersion createHostedConfigurationVersion(String applicationIdentifier,
                                                                         String profileIdentifier,
                                                                         byte[] content,
                                                                         String contentType,
                                                                         String description,
                                                                         String versionLabel,
                                                                         Integer latestVersionNumber) {
        return createHostedConfigurationVersion(applicationIdentifier, profileIdentifier, content, contentType,
                description, versionLabel, latestVersionNumber, null);
    }

    /** Creates the version for {@code caller}, who has AppConfig encrypt it where the profile names a key. */
    public synchronized HostedConfigurationVersion createHostedConfigurationVersion(String applicationIdentifier,
                                                                         String profileIdentifier,
                                                                         byte[] content,
                                                                         String contentType,
                                                                         String description,
                                                                         String versionLabel,
                                                                         Integer latestVersionNumber,
                                                                         Caller caller) {
        return createHostedConfigurationVersion(applicationIdentifier, profileIdentifier, content, contentType,
                description, versionLabel, latestVersionNumber, false, caller);
    }

    /** {@link #createHostedConfigurationVersion} for a request's already resolved application and profile IDs. */
    public synchronized HostedConfigurationVersion createHostedConfigurationVersionById(String applicationId,
                                                                         String profileId,
                                                                         byte[] content,
                                                                         String contentType,
                                                                         String description,
                                                                         String versionLabel,
                                                                         Integer latestVersionNumber,
                                                                         Caller caller) {
        return createHostedConfigurationVersion(applicationId, profileId, content, contentType,
                description, versionLabel, latestVersionNumber, true, caller);
    }

    private HostedConfigurationVersion createHostedConfigurationVersion(String applicationIdentifier,
                                                                         String profileIdentifier,
                                                                         byte[] content,
                                                                         String contentType,
                                                                         String description,
                                                                         String versionLabel,
                                                                         Integer latestVersionNumber,
                                                                         boolean pinned, Caller caller) {
        String appId = application(applicationIdentifier, pinned).getId();
        ConfigurationProfile profile = profile(appId, profileIdentifier, pinned);
        String profileId = profile.getId();
        String key = appId + "::" + profileId;
        String prefix = key + "::";
        if (versionLabel != null) {
            validateNewVersionLabel(versionLabel);
        }
        HostedConfigurationVersion version = new HostedConfigurationVersion();
        int nextVersion = hostedVersionIndex.reserve(appId, profileId, latestVersionNumber, versionLabel, number -> {
            if (profile.getKmsKeyArn() != null) {
                version.setKmsKeyArn(profile.getKmsKeyArn());
                version.setDataKeyArn(keys().encryptVersion(profile.getKmsKeyArn(),
                        hostedVersionArn(appId, profileId, number), caller));
            }
        });

        version.setApplicationId(appId);
        version.setConfigurationProfileId(profileId);
        version.setVersionNumber(nextVersion);
        version.setContent(content);
        version.setContentType(contentType);
        version.setDescription(description);
        version.setVersionLabel(versionLabel);

        versionCounters.put(key, nextVersion);
        versionStore.put(prefix + nextVersion, version);
        return version;
    }

    public HostedConfigurationVersion getHostedConfigurationVersion(String applicationIdentifier,
                                                                      String profileIdentifier,
                                                                      int versionNumber) {
        return decrypted(getHostedConfigurationVersion(applicationIdentifier, profileIdentifier, versionNumber,
                false), null);
    }

    /**
     * {@link #getHostedConfigurationVersion} for a request's already resolved application and profile IDs, and for
     * {@code caller}, who has AppConfig decrypt a version encrypted with a customer managed key.
     */
    public synchronized HostedConfigurationVersion getHostedConfigurationVersionById(String applicationId,
                                                                      String profileId, int versionNumber,
                                                                      Caller caller) {
        return decrypted(getHostedConfigurationVersion(applicationId, profileId, versionNumber, true), caller);
    }

    private HostedConfigurationVersion decrypted(HostedConfigurationVersion version, Caller caller) {
        if (version.getDataKeyArn() != null) {
            keys().decryptVersion(version.getDataKeyArn(), hostedVersionArn(version), caller);
        }
        return version;
    }

    private String hostedVersionArn(HostedConfigurationVersion version) {
        return hostedVersionArn(version.getApplicationId(), version.getConfigurationProfileId(),
                version.getVersionNumber());
    }

    private String hostedVersionArn(String appId, String profileId, int number) {
        return regions.buildArn("appconfig", regions.getRegion(), AppConfigResourceType.HOSTED_CONFIGURATION_VERSION
                .resource(appId, profileId, Integer.toString(number)));
    }

    private AppConfigKeys keys() {
        return Objects.requireNonNull(keys, "A customer managed key is named and nothing here checks it");
    }

    private HostedConfigurationVersion getHostedConfigurationVersion(String applicationIdentifier,
                                                                      String profileIdentifier,
                                                                      int versionNumber, boolean pinned) {
        String appId = application(applicationIdentifier, pinned).getId();
        String profileId = profile(appId, profileIdentifier, pinned).getId();
        return versionStore.get(appId + "::" + profileId + "::" + versionNumber)
                .orElseThrow(() -> hostedVersionNotFound(appId, profileId, versionNumber));
    }

    public List<HostedConfigurationVersionSummary> listHostedConfigurationVersions(String applicationIdentifier,
                                                                                     String profileIdentifier) {
        return listHostedConfigurationVersions(applicationIdentifier, profileIdentifier, false);
    }

    private List<HostedConfigurationVersionSummary> listHostedConfigurationVersions(String applicationIdentifier,
                                                                                     String profileIdentifier,
                                                                                     boolean pinned) {
        String appId = application(applicationIdentifier, pinned).getId();
        String profileId = profile(appId, profileIdentifier, pinned).getId();
        String prefix = appId + "::" + profileId + "::";
        return versionStore.scan(k -> k.startsWith(prefix))
                .stream()
                .sorted(Comparator.comparingInt(HostedConfigurationVersion::getVersionNumber))
                .map(v -> {
                    HostedConfigurationVersionSummary s = new HostedConfigurationVersionSummary();
                    s.setApplicationId(v.getApplicationId());
                    s.setConfigurationProfileId(v.getConfigurationProfileId());
                    s.setVersionNumber(v.getVersionNumber());
                    s.setDescription(v.getDescription());
                    s.setContentType(v.getContentType());
                    s.setVersionLabel(v.getVersionLabel());
                    s.setKmsKeyArn(v.getKmsKeyArn());
                    return s;
                })
                .toList();
    }

    public PaginatedResult<HostedConfigurationVersionSummary> listHostedConfigurationVersionsPage(
            String applicationIdentifier, String profileIdentifier, Integer maxResults, String nextToken) {
        return listHostedConfigurationVersionsPage(
                applicationIdentifier, profileIdentifier, maxResults, nextToken, null);
    }

    public PaginatedResult<HostedConfigurationVersionSummary> listHostedConfigurationVersionsPage(
            String applicationIdentifier, String profileIdentifier, Integer maxResults,
            String nextToken, String versionLabel) {
        return listHostedConfigurationVersionsPage(applicationIdentifier, profileIdentifier, maxResults, nextToken,
                versionLabel, false);
    }

    /** {@link #listHostedConfigurationVersionsPage} for a request's already resolved application and profile IDs. */
    public synchronized PaginatedResult<HostedConfigurationVersionSummary> listHostedConfigurationVersionsPageById(
            String applicationId, String profileId, Integer maxResults, String nextToken, String versionLabel) {
        return listHostedConfigurationVersionsPage(applicationId, profileId, maxResults, nextToken, versionLabel, true);
    }

    private PaginatedResult<HostedConfigurationVersionSummary> listHostedConfigurationVersionsPage(
            String applicationIdentifier, String profileIdentifier, Integer maxResults,
            String nextToken, String versionLabel, boolean pinned) {
        if (versionLabel != null) {
            validateVersionLabelLength(versionLabel);
        }
        String appId = application(applicationIdentifier, pinned).getId();
        String profileId = profile(appId, profileIdentifier, pinned).getId();
        String filterScope = versionLabel == null ? "all"
                : "label-" + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(versionLabel.getBytes(StandardCharsets.UTF_8));
        String scope = "appconfig-hosted-versions:" + regions.getAccountId() + ":" + regions.getRegion()
                + ":" + appId + ":" + profileId + ":" + filterScope;
        List<HostedConfigurationVersionSummary> matching = listHostedConfigurationVersions(appId, profileId, true)
                .stream().filter(version -> matchesVersionLabel(version.getVersionLabel(), versionLabel)).toList();
        if (nextToken != null && nextToken.isEmpty()) {
            throw new AwsException("BadRequestException", "Pagination token must contain 1 to 2048 characters.", 400);
        }
        return Pagination.paginate(matching,
                version -> String.format(Locale.ROOT, "%010d", version.getVersionNumber()),
                maxResults, nextToken, 50, 50, 2048, "BadRequestException", scope, true);
    }

    private static boolean matchesVersionLabel(String label, String filter) {
        if (filter == null) {
            return true;
        }
        if (label == null) {
            return false;
        }
        return filter.endsWith("*") ? label.startsWith(filter.substring(0, filter.length() - 1))
                : label.equals(filter);
    }

    private static boolean isVersionNumber(String selector) {
        return !selector.isEmpty() && selector.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private Optional<HostedConfigurationVersion> selectHostedVersion(ConfigurationProfile profile, String selector) {
        if (selector == null || selector.isEmpty() || selector.length() > 1024) {
            throw new AwsException("BadRequestException",
                    "ConfigurationVersion must contain 1 to 1024 characters.", 400);
        }
        if (!isVersionNumber(selector)) {
            Optional<HostedConfigurationVersion> labeled = hostedVersionIndex.findLabel(
                    profile.getApplicationId(), profile.getId(), selector);
            if (labeled.isPresent()) {
                return labeled;
            }
        }
        return findDeployedVersion(profile, selector);
    }

    HostedConfigurationVersion requireDeployedVersion(ConfigurationProfile profile, String storedVersion) {
        return findDeployedVersion(profile, storedVersion).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", "Hosted configuration version not found", 404));
    }

    // Older deployments saved numeric selectors verbatim, including leading zeroes and a plus sign.
    private Optional<HostedConfigurationVersion> findDeployedVersion(ConfigurationProfile profile, String storedVersion) {
        try {
            int number = Integer.parseInt(storedVersion);
            return versionStore.get(profile.getApplicationId() + "::" + profile.getId() + "::" + number);
        } catch (NumberFormatException ignored) {
            // A legacy label alone cannot identify which version was deployed.
            return Optional.empty();
        }
    }

    private static void validateNewVersionLabel(String versionLabel) {
        validateVersionLabelLength(versionLabel);
        if (isVersionNumber(versionLabel) || versionLabel.contains("*")) {
            throw new AwsException("BadRequestException",
                    "VersionLabel must contain a non-numeric character and cannot contain an asterisk.", 400);
        }
    }

    private static void validateVersionLabelLength(String label) {
        if (label.isEmpty() || label.codePointCount(0, label.length()) > MAX_VERSION_LABEL_LENGTH) {
            throw new AwsException("BadRequestException", "VersionLabel must contain 1 to 64 characters.", 400);
        }
    }

    public synchronized void deleteHostedConfigurationVersion(String applicationIdentifier,
                                                  String profileIdentifier,
                                                  int versionNumber) {
        deleteHostedConfigurationVersion(applicationIdentifier, profileIdentifier, versionNumber, false);
    }

    /**
     * DeleteHostedConfigurationVersion for a request's already resolved application and profile IDs. As on AWS a
     * version that does not exist is not found; {@link #deleteHostedConfigurationVersion} leaves that a no-op.
     */
    public synchronized void deleteHostedConfigurationVersionById(String applicationId, String profileId,
                                                  int versionNumber) {
        getHostedConfigurationVersion(applicationId, profileId, versionNumber, true);
        deleteHostedConfigurationVersion(applicationId, profileId, versionNumber, true);
    }

    private void deleteHostedConfigurationVersion(String applicationIdentifier, String profileIdentifier,
                                                  int versionNumber, boolean pinned) {
        String appId = application(applicationIdentifier, pinned).getId();
        String profileId = profile(appId, profileIdentifier, pinned).getId();
        hostedVersionIndex.deleteVersion(appId, profileId, versionNumber);
    }

    // ──────────────────────────── Deployment Strategy ────────────────────────────

    public DeploymentStrategy createDeploymentStrategy(Map<String, Object> request) {
        Map<String, String> tags = requestTags(request);
        DeploymentStrategy strategy = new DeploymentStrategy();
        strategy.setId(shortId(7));
        strategy.setName((String) request.get("Name"));
        strategy.setDescription((String) request.get("Description"));
        strategy.setDeploymentDurationInMinutes((Integer) request.getOrDefault("DeploymentDurationInMinutes", 0));
        strategy.setGrowthFactor(((Number) request.getOrDefault("GrowthFactor", 100.0f)).floatValue());
        strategy.setFinalBakeTimeInMinutes((Integer) request.getOrDefault("FinalBakeTimeInMinutes", 0));
        strategy.setGrowthType((String) request.getOrDefault("GrowthType", "LINEAR"));
        strategy.setReplicateTo((String) request.getOrDefault("ReplicateTo", "NONE"));
        validateDeploymentTiming(strategy);
        strategy.setTags(tags);
        strategyStore.put(strategy.getId(), strategy);
        return strategy;
    }

    public DeploymentStrategy getDeploymentStrategy(String id) {
        return findDeploymentStrategy(id)
                .orElseThrow(() -> strategyNotFound(id));
    }

    /** The predefined or stored deployment strategy whose ID is {@code id}. */
    private Optional<DeploymentStrategy> findDeploymentStrategy(String id) {
        DeploymentStrategy builtin = builtinStrategy(id);
        return builtin != null ? Optional.of(builtin) : strategyStore.get(id);
    }

    public List<DeploymentStrategy> listDeploymentStrategies() {
        // Real AWS's ListDeploymentStrategies includes the predefined strategies alongside
        // custom ones (confirmed via the API reference's own sample response) - the predefined
        // ones aren't in strategyStore at all (see getDeploymentStrategy's builtinStrategy check
        // above), so they need to be added explicitly here too.
        List<DeploymentStrategy> result = new ArrayList<>(List.of(
                builtinStrategy("AppConfig.AllAtOnce"),
                builtinStrategy("AppConfig.Linear50PercentEvery30Seconds"),
                builtinStrategy("AppConfig.Canary10Percent20Minutes")));
        result.addAll(strategyStore.scan(k -> true));
        return result;
    }

    public PaginatedResult<DeploymentStrategy> listDeploymentStrategiesPage(Integer maxResults, String nextToken) {
        String scope = "appconfig-strategies:" + regions.getAccountId() + ":" + regions.getRegion();
        return pageAppConfigList(listDeploymentStrategies(), DeploymentStrategy::getId,
                maxResults, nextToken, scope);
    }

    private static <T> PaginatedResult<T> pageAppConfigList(List<T> items, Function<T, String> cursorOf,
                                                              Integer maxResults, String nextToken,
                                                              String scope) {
        return Pagination.paginate(items, cursorOf, maxResults, nextToken,
                50, 50, 2048, "BadRequestException", scope, true);
    }

    /** Applies only members supplied to the native UpdateDeploymentStrategy operation. */
    public synchronized DeploymentStrategy updateDeploymentStrategy(String id, Map<String, Object> request) {
        AppConfigUpdateRequest.strategy(id, request);
        if (id.startsWith(PREDEFINED_STRATEGY_PREFIX)) {
            throw new AwsException("BadRequestException",
                    "Cannot update predefined Deployment Strategy " + id, 400);
        }
        DeploymentStrategy strategy = copy(strategyStore.get(id)
                .orElseThrow(() -> strategyNotFound(id)));
        if (request.get("Description") != null) {
            strategy.setDescription((String) request.get("Description"));
        }
        if (request.get("DeploymentDurationInMinutes") != null) {
            strategy.setDeploymentDurationInMinutes(((Number) request.get("DeploymentDurationInMinutes")).intValue());
        }
        if (request.get("FinalBakeTimeInMinutes") != null) {
            strategy.setFinalBakeTimeInMinutes(((Number) request.get("FinalBakeTimeInMinutes")).intValue());
        }
        if (request.get("GrowthFactor") != null) {
            strategy.setGrowthFactor(((Number) request.get("GrowthFactor")).floatValue());
        }
        if (request.get("GrowthType") != null) {
            strategy.setGrowthType((String) request.get("GrowthType"));
        }
        strategyStore.putAllAtomically(Map.of(id, strategy));
        return strategy;
    }

    /**
     * Sets every mutable setting of a stored deployment strategy, as a CloudFormation update of
     * {@code AWS::AppConfig::DeploymentStrategy} does; its name and {@code ReplicateTo} are
     * create-only. The predefined strategies are not stored, so they are not found here. The native
     * PATCH overload preserves omitted members instead.
     */
    public synchronized DeploymentStrategy updateDeploymentStrategy(String id, String description,
                                                                    int deploymentDurationInMinutes,
                                                                    int finalBakeTimeInMinutes, float growthFactor,
                                                                    String growthType) {
        DeploymentStrategy strategy = copy(strategyStore.get(id)
                .orElseThrow(() -> strategyNotFound(id)));
        strategy.setDescription(description);
        strategy.setDeploymentDurationInMinutes(deploymentDurationInMinutes);
        strategy.setFinalBakeTimeInMinutes(finalBakeTimeInMinutes);
        strategy.setGrowthFactor(growthFactor);
        strategy.setGrowthType(growthType);
        validateDeploymentTiming(strategy);
        strategyStore.put(strategy.getId(), strategy);
        return strategy;
    }

    private static void validateDeploymentTiming(DeploymentStrategy strategy) {
        if (strategy.getDeploymentDurationInMinutes() < 0 || strategy.getDeploymentDurationInMinutes() > 1440
                || strategy.getFinalBakeTimeInMinutes() < 0 || strategy.getFinalBakeTimeInMinutes() > 1440
                || !Float.isFinite(strategy.getGrowthFactor())
                || strategy.getGrowthFactor() < 1 || strategy.getGrowthFactor() > 100
                || !("LINEAR".equals(strategy.getGrowthType()) || "EXPONENTIAL".equals(strategy.getGrowthType()))) {
            throw new AwsException("BadRequestException",
                    "Deployment and bake durations must be 0 to 1440 minutes, growth factor 1 to 100, "
                            + "and growth type LINEAR or EXPONENTIAL.", 400);
        }
    }

    public synchronized void deleteDeploymentStrategy(String id) {
        // Predefined strategies aren't real stored resources (see builtinStrategy above) -
        // silently no-op'ing here would report success for a delete that did nothing, and the
        // "deleted" strategy would still show up in every subsequent Get/List call.
        if (builtinStrategy(id) != null) {
            throw new AwsException("BadRequestException",
                    "Predefined deployment strategy " + id + " cannot be deleted.", 400);
        }
        strategyStore.delete(id);
    }

    private static DeploymentStrategy builtinStrategy(String id) {
        return switch (id) {
            case "AppConfig.AllAtOnce" -> {
                DeploymentStrategy s = new DeploymentStrategy();
                s.setId(id); s.setName(id);
                s.setDescription("Quick");
                s.setDeploymentDurationInMinutes(0); s.setGrowthFactor(100f);
                s.setFinalBakeTimeInMinutes(10); s.setGrowthType("LINEAR");
                s.setReplicateTo("NONE");
                yield s;
            }
            case "AppConfig.Linear50PercentEvery30Seconds" -> {
                DeploymentStrategy s = new DeploymentStrategy();
                s.setId(id); s.setName(id);
                s.setDescription("Test/Demo");
                s.setDeploymentDurationInMinutes(1); s.setGrowthFactor(50f);
                s.setFinalBakeTimeInMinutes(1); s.setGrowthType("LINEAR");
                s.setReplicateTo("NONE");
                yield s;
            }
            case "AppConfig.Canary10Percent20Minutes" -> {
                DeploymentStrategy s = new DeploymentStrategy();
                s.setId(id); s.setName(id);
                s.setDescription("AWS Recommended");
                s.setDeploymentDurationInMinutes(20); s.setGrowthFactor(10f);
                s.setFinalBakeTimeInMinutes(10); s.setGrowthType("EXPONENTIAL");
                s.setReplicateTo("NONE");
                yield s;
            }
            default -> null;
        };
    }

    // ──────────────────────────── Deployment ────────────────────────────

    /** Starts the deployment once every validator of its profile accepts the version it deploys. */
    public Deployment startDeployment(String applicationIdentifier, String environmentIdentifier,
                                      Map<String, Object> request) {
        return startDeployment(applicationIdentifier, environmentIdentifier, request, null);
    }

    /**
     * {@link #startDeployment} for {@code caller}, who has AppConfig decrypt a version encrypted with a customer
     * managed key and encrypt what is deployed with the one the request names.
     */
    public Deployment startDeployment(String applicationIdentifier, String environmentIdentifier,
                                      Map<String, Object> request, Caller caller) {
        return startDeployment(applicationIdentifier, environmentIdentifier, request, false, caller);
    }

    /**
     * {@link #startDeployment} for a request's already resolved application, environment and profile IDs; the
     * profile's ID is the request's {@code ConfigurationProfileId}.
     */
    public Deployment startDeploymentById(String applicationId, String environmentId, Map<String, Object> request,
                                          Caller caller) {
        return startDeployment(applicationId, environmentId, request, true, caller);
    }

    private Deployment startDeployment(String applicationIdentifier, String environmentIdentifier,
                                       Map<String, Object> request, boolean pinned, Caller caller) {
        String keyIdentifier = requestText(request, KMS_KEY_IDENTIFIER, 1, 2048, true);
        SelectedVersion selected = selectVersion(applicationIdentifier, environmentIdentifier, request, pinned);
        ConfigurationProfile profile = selected.profile();
        HostedConfigurationVersion hosted = selected.hosted();
        if (hosted != null && hosted.getDataKeyArn() != null) {
            if (keyIdentifier == null) {
                throw new AwsException("BadRequestException", "KmsKeyIdentifier required when deploying a hosted "
                        + "configuration version that is encrypted with a customer managed key (CMK)", 400);
            }
            keys().decryptDeployedVersion(hosted.getDataKeyArn(), hostedVersionArn(hosted), caller);
        }
        if (selected.hosted() != null) {
            runValidators(profile, selected.hosted());
        } else if (profile.getValidators() != null && !profile.getValidators().isEmpty()) {
            AppConfigValidators.validate(profile.getValidators(),
                    validationContent((String) request.get("ConfigurationVersion"), selected.source()));
        }
        return startValidatedDeployment(selected, request, keyIdentifier, caller);
    }

    /** What a deployment deploys, and where: a hosted version, or the content read from another source. */
    private record SelectedVersion(Environment environment, ConfigurationProfile profile,
                                   HostedConfigurationVersion hosted, ConfigurationContent source) {
    }

    /** Finds what the request names, so a wrong name is refused before a function runs. */
    private synchronized SelectedVersion selectVersion(String applicationIdentifier, String environmentIdentifier,
                                                       Map<String, Object> request, boolean pinned) {
        requireNoReset();
        String appId = application(applicationIdentifier, pinned).getId();
        Environment environment = environment(appId, environmentIdentifier, pinned);
        ConfigurationProfile profile = profile(appId, (String) request.get("ConfigurationProfileId"), pinned);
        String version = (String) request.get("ConfigurationVersion");
        validateDeploymentTiming(getDeploymentStrategy((String) request.get("DeploymentStrategyId")));
        deploymentAlarmMonitor(environment).ifPresent(monitor -> monitor.validateMonitors(environment.getMonitors()));
        ConfigurationContent source = AppConfigS3Source.matches(profile)
                ? Objects.requireNonNull(s3Source.retrieve(profile, version)) : null;
        HostedConfigurationVersion hosted = HOSTED.equals(profile.getLocationUri())
                ? versionToDeploy(profile, version) : null;
        return new SelectedVersion(environment, profile, hosted, source);
    }

    private void requireNoReset() {
        if (validationPaused) {
            throw new AwsException("BadRequestException", "Deployments are unavailable while a reset is in progress.", 400);
        }
    }

    /**
     * Starts the deployment of what the validators accepted. They run outside this lock, so the profile's validators
     * and the version are compared with {@code validated} first, and a change since is a conflict. The environment and
     * the profile are found by ID, so a rename since cannot move the deployment to another one.
     */
    private synchronized Deployment startValidatedDeployment(SelectedVersion validated, Map<String, Object> request,
                                                             String keyIdentifier, Caller caller) {
        requireNoReset();
        String appId = requireApplicationById(validated.profile().getApplicationId()).getId();
        Environment environment = requireEnvironmentById(appId, validated.environment().getId());
        ConfigurationProfile profile = requireProfileById(appId, validated.profile().getId());
        String envId = environment.getId();
        String profileId = profile.getId();
        String version = (String) request.get("ConfigurationVersion");
        HostedConfigurationVersion selected = validated.hosted() == null ? null : versionToDeploy(profile, version);
        // A version number is never given twice.
        if (!Objects.equals(validated.profile().getValidators(), profile.getValidators())
                || selected != null && selected.getVersionNumber() != validated.hosted().getVersionNumber()) {
            throw new AwsException("ConflictException",
                    "The configuration or its validators changed while they were being validated.", 409);
        }
        if (!Objects.equals(validated.environment().getMonitors(), environment.getMonitors())) {
            deploymentAlarmMonitor(environment).ifPresent(monitor -> monitor.validateMonitors(environment.getMonitors()));
        }
        if (selected != null) {
            version = Integer.toString(selected.getVersionNumber());
        }
        ConfigurationContent sourceContent = validated.source();
        String strategyId = (String) request.get("DeploymentStrategyId");
        DeploymentStrategy strategy = getDeploymentStrategy(strategyId);
        validateDeploymentTiming(strategy);

        Deployment deployment = new Deployment();
        deployment.setApplicationId(appId);
        deployment.setEnvironmentId(envId);
        deployment.setConfigurationProfileId(profileId);
        deployment.setConfigurationName(profile.getName());
        deployment.setConfigurationLocationUri(profile.getLocationUri());
        deployment.setConfigurationVersion(version);
        deployment.setVersionLabel(selected == null ? null : selected.getVersionLabel());
        deployment.setDeploymentStrategyId(strategyId);
        deployment.setDeploymentDurationInMinutes(strategy.getDeploymentDurationInMinutes());
        deployment.setFinalBakeTimeInMinutes(strategy.getFinalBakeTimeInMinutes());
        deployment.setGrowthFactor(strategy.getGrowthFactor());
        deployment.setGrowthType(strategy.getGrowthType());
        String environmentPrefix = appId + "::" + envId + "::";
        int nextDeploymentNumber = deploymentStore.scan(key -> key.startsWith(environmentPrefix)).stream()
                .mapToInt(Deployment::getDeploymentNumber)
                .max()
                .orElse(0) + 1;
        deployment.setDeploymentNumber(nextDeploymentNumber);
        if (keyIdentifier != null) {
            deployment.setKmsKeyIdentifier(keyIdentifier);
            deployment.setKmsKeyArn(kmsKeyArn(keyIdentifier));
            deployment.setDataKeyArn(keys().encryptDeployment(deployment.getKmsKeyArn(), deploymentArn(deployment),
                    caller));
        }
        Instant started = clock.instant();
        deployment.setStartedAt(started.toString());
        boolean gradual = strategy.getDeploymentDurationInMinutes() > 0;
        deployment.setPercentageComplete(gradual ? 0.0f : 100.0f);
        deployment.setState(gradual ? "DEPLOYING"
                : strategy.getFinalBakeTimeInMinutes() > 0 ? "BAKING" : "COMPLETE");
        if ("COMPLETE".equals(deployment.getState())) {
            deployment.setCompletedAt(started.toString());
        }
        deployment.setDescription((String) request.get("Description"));

        if (sourceContent != null) {
            sourceContentStore.put(appId + "::" + profileId + "::" + version, sourceContent);
        }
        deploymentStore.put(appId + "::" + envId + "::" + deployment.getDeploymentNumber(), deployment);

        activate(deployment);

        LOG.infov("Started deployment for app {0}, env {1}, profile {2}, version {3}. State: {4}",
                appId, envId, profileId, version, deployment.getState());
        return deployment;
    }

    public synchronized Deployment getDeployment(String applicationIdentifier,
                                    String environmentIdentifier,
                                    int deploymentNumber) {
        return getDeployment(applicationIdentifier, environmentIdentifier, deploymentNumber, false);
    }

    /** {@link #getDeployment} for a request's already resolved application and environment IDs. */
    public synchronized Deployment getDeploymentById(String applicationId, String environmentId, int deploymentNumber) {
        return getDeployment(applicationId, environmentId, deploymentNumber, true);
    }

    private Deployment getDeployment(String applicationIdentifier, String environmentIdentifier,
                                     int deploymentNumber, boolean pinned) {
        String appId = application(applicationIdentifier, pinned).getId();
        String envId = environment(appId, environmentIdentifier, pinned).getId();
        Deployment deployment = deploymentStore.get(appId + "::" + envId + "::" + deploymentNumber)
                .orElseThrow(() -> deploymentNotFound(appId, envId, deploymentNumber));
        return refreshDeployment(deployment);
    }

    public synchronized Deployment stopDeployment(String applicationIdentifier, String environmentIdentifier,
                                                   int deploymentNumber, boolean allowRevert) {
        return stopDeployment(applicationIdentifier, environmentIdentifier, deploymentNumber, allowRevert, false);
    }

    /** {@link #stopDeployment} for a request's already resolved application and environment IDs. */
    public synchronized Deployment stopDeploymentById(String applicationId, String environmentId,
                                                      int deploymentNumber, boolean allowRevert) {
        return stopDeployment(applicationId, environmentId, deploymentNumber, allowRevert, true);
    }

    private Deployment stopDeployment(String applicationIdentifier, String environmentIdentifier,
                                      int deploymentNumber, boolean allowRevert, boolean pinned) {
        String appId = application(applicationIdentifier, pinned).getId();
        String envId = environment(appId, environmentIdentifier, pinned).getId();
        Deployment stored = deploymentStore.get(appId + "::" + envId + "::" + deploymentNumber)
                .orElseThrow(() -> deploymentNotFound(appId, envId, deploymentNumber));
        // Explicit recovery must remain available when an alarm or its monitoring role is unhealthy.
        Deployment deployment = copy(refreshTiming(stored));
        String state = deployment.getState();
        boolean completed = "COMPLETE".equals(state);
        if (!"DEPLOYING".equals(state) && !(allowRevert && ("BAKING".equals(state) || completed))) {
            if ("ROLLED_BACK".equals(state) || "REVERTED".equals(state)) {
                throw new DeploymentStopException(DeploymentStopException.Reason.ALREADY_REVERTED,
                        "The deployment cannot be stopped in its current state.");
            }
            if (completed) {
                // As AWS words it, measured.
                throw new AwsException("BadRequestException", "Deployment " + deploymentNumber + " for App " + appId
                        + " and Environment " + envId + " cannot be stopped, it has a status of COMPLETE.", 400);
            }
            throw new AwsException("BadRequestException", "The deployment cannot be stopped in its current state.", 400);
        }
        if (completed && deployment.getCompletedAt() == null) {
            throw new AwsException("BadRequestException",
                    "A completed deployment can only be reverted within 72 hours of its recorded completion.", 400);
        }
        if (completed && clock.instant().isAfter(
                Instant.parse(deployment.getCompletedAt()).plus(Duration.ofHours(72)))) {
            throw new DeploymentStopException(DeploymentStopException.Reason.TOO_OLD,
                    "A completed deployment can only be reverted within 72 hours of its recorded completion.");
        }
        return restoreConfiguration(deployment, completed, null);
    }

    private Deployment restoreConfiguration(Deployment deployment, boolean completed, String alarmCause) {
        int deploymentNumber = deployment.getDeploymentNumber();
        List<Deployment> available = deploymentStore.scan(k -> true).stream()
                .filter(row -> deployment.getApplicationId().equals(row.getApplicationId()))
                .filter(row -> deployment.getEnvironmentId().equals(row.getEnvironmentId()))
                .filter(row -> deployment.getConfigurationProfileId().equals(row.getConfigurationProfileId()))
                .map(this::refreshTiming)
                .filter(row -> List.of("BAKING", "COMPLETE", "DEPLOYING").contains(row.getState()))
                .sorted(Comparator.comparingInt(Deployment::getDeploymentNumber).reversed())
                .toList();
        if (available.isEmpty() || available.getFirst().getDeploymentNumber() != deploymentNumber) {
            throw new DeploymentStopException(DeploymentStopException.Reason.NOT_LATEST,
                    "A newer deployment is active for this configuration.");
        }
        Deployment previous = available.stream()
                .filter(row -> row.getDeploymentNumber() < deploymentNumber)
                .filter(row -> !"DEPLOYING".equals(row.getState()))
                .findFirst().orElse(null);
        if (previous != null) {
            ConfigurationProfile profile = resolveConfigurationProfile(
                    deployment.getApplicationId(), deployment.getConfigurationProfileId());
            String location = previous.getConfigurationLocationUri() != null
                    ? previous.getConfigurationLocationUri() : profile.getLocationUri();
            if (HOSTED.equals(location) && findDeployedVersion(profile, previous.getConfigurationVersion()).isEmpty()) {
                throw new AwsException("BadRequestException",
                        "The previous hosted configuration version is no longer available.", 400);
            }
            if (location != null && location.startsWith("s3://")
                    && sourceContentStore.get(previous.getApplicationId() + "::"
                            + previous.getConfigurationProfileId() + "::"
                            + previous.getConfigurationVersion()).isEmpty()) {
                throw new AwsException("BadRequestException",
                        "The previous S3 configuration was not retrieved by a deployment.", 400);
            }
        }
        if (previous == null) {
            String activeKey = activeKey(deployment.getEnvironmentId(), deployment.getConfigurationProfileId());
            activeConfigStore.delete(activeKey);
            activeDeployments.delete(activeKey);
        } else {
            activate(previous);
        }
        deployment.setState(completed ? "REVERTED" : "ROLLED_BACK");
        deployment.setPercentageComplete(0.0f);
        // The event log is newest first, as AWS lists it, so each stop puts its events in front of the recorded ones.
        List<DeploymentEvent> events = new ArrayList<>();
        if (completed) {
            events.add(new DeploymentEvent("REVERT_COMPLETED", "Deployment reverted by user request",
                    clock.instant().toString(), "USER"));
        } else if (alarmCause != null) {
            String alarmEventTime = clock.instant().toString();
            events.add(new DeploymentEvent("ROLLBACK_COMPLETED", alarmCause,
                    alarmEventTime, "CLOUDWATCH_ALARM"));
            events.add(new DeploymentEvent("ROLLBACK_STARTED", alarmCause,
                    alarmEventTime, "CLOUDWATCH_ALARM"));
            // Unmeasured: an alarm rollback is taken to complete at once. A user stop leaves CompletedAt absent.
            deployment.setCompletedAt(alarmEventTime);
        } else {
            events.add(new DeploymentEvent("ROLLBACK_COMPLETED", "Deployment rolled back by user request",
                    clock.instant().toString(), "USER"));
        }
        events.addAll(deployment.getEventLog());
        deployment.setEventLog(events);
        deploymentStore.put(deployment.getApplicationId() + "::" + deployment.getEnvironmentId()
                + "::" + deploymentNumber, deployment);
        return deployment;
    }

    /** Has the environment serve what {@code deployment} deployed. */
    private void activate(Deployment deployment) {
        String activeKey = activeKey(deployment.getEnvironmentId(), deployment.getConfigurationProfileId());
        // The deployment first: a version is not to be served as one of the deployment before it, under its key.
        activeDeployments.put(activeKey, deployment.getDeploymentNumber());
        activeConfigStore.put(activeKey, deployment.getConfigurationVersion());
    }

    private static String activeKey(String envId, String profileId) {
        return envId + "::" + profileId;
    }

    private String deploymentArn(Deployment deployment) {
        return regions.buildArn("appconfig", regions.getRegion(), AppConfigResourceType.DEPLOYMENT.resource(
                deployment.getApplicationId(), deployment.getEnvironmentId(),
                Integer.toString(deployment.getDeploymentNumber())));
    }

    private Optional<AppConfigAlarmMonitor> deploymentAlarmMonitor(Environment environment) {
        if (alarms == null && environment.getMonitors() != null && !environment.getMonitors().isEmpty()) {
            throw new AwsException("BadRequestException", "Alarm monitoring is unavailable for this deployment.", 400);
        }
        return Optional.ofNullable(alarms);
    }

    private Deployment refreshDeployment(Deployment deployment) {
        if (active(deployment)) {
            Environment environment = environmentStore.get(deployment.getEnvironmentId())
                    .filter(value -> deployment.getApplicationId().equals(value.getApplicationId()))
                    .orElseThrow(() -> environmentNotFound(deployment.getApplicationId(),
                            deployment.getEnvironmentId()));
            String cause = deploymentAlarmMonitor(environment)
                    .map(monitor -> monitor.rollbackCause(environment.getMonitors())).orElse(null);
            if (cause != null) {
                return restoreConfiguration(copy(deployment), false, cause);
            }
        }
        return refreshTiming(deployment);
    }

    private static boolean active(Deployment deployment) {
        return "DEPLOYING".equals(deployment.getState()) || "BAKING".equals(deployment.getState());
    }

    void advanceDeployments() {
        Set<AppConfigStorage.ScopedKey> owners = deploymentStore.scopedKeys(AppConfigService::active);
        monitorFailures.keySet().retainAll(owners);
        for (AppConfigStorage.ScopedKey owner : owners) {
            try {
                RequestScopes.runAs(owner.accountId(), owner.region(), () -> {
                    synchronized (this) {
                        if (validationPaused) {
                            return;
                        }
                        deploymentStore.get(owner.key()).filter(AppConfigService::active)
                                .ifPresent(deployment -> {
                                    String key = deployment.getApplicationId() + "::" + deployment.getEnvironmentId()
                                            + "::" + deployment.getDeploymentNumber();
                                    if (!owner.key().equals(key)) {
                                        throw new IllegalStateException("Deployment identity does not match its stored key");
                                    }
                                    refreshDeployment(deployment);
                                });
                    }
                });
                monitorFailures.remove(owner);
            } catch (Exception failure) {
                String message = failure.toString();
                if (!message.equals(monitorFailures.put(owner, message))) {
                    LOG.warnv("AppConfig deployment {0}/{1}/{2} could not progress: {3}",
                            owner.accountId(), owner.region(), owner.key(), failure.getMessage());
                }
            }
        }
    }

    private Deployment refreshTiming(Deployment deployment) {
        if (!active(deployment)
                || deployment.getStartedAt() == null) {
            return deployment;
        }
        Instant started = Instant.parse(deployment.getStartedAt());
        int rolloutMinutes = deployment.getDeploymentDurationInMinutes() == null
                ? 0 : deployment.getDeploymentDurationInMinutes();
        int bakeMinutes = deployment.getFinalBakeTimeInMinutes() == null
                ? 0 : deployment.getFinalBakeTimeInMinutes();
        Duration rolloutDuration = deploymentDuration(rolloutMinutes);
        Instant rolledOut = started.plus(rolloutDuration);
        Instant completed = rolledOut.plus(deploymentDuration(bakeMinutes));
        Instant now = clock.instant();
        String state;
        float percentage;
        if ("DEPLOYING".equals(deployment.getState()) && now.isBefore(rolledOut)) {
            state = "DEPLOYING";
            percentage = rolloutPercentage(deployment, Duration.between(started, now).toMillis(),
                    rolloutDuration.toMillis());
            if (deployment.getPercentageComplete() != null) {
                percentage = Math.max(percentage, deployment.getPercentageComplete());
            }
        } else {
            state = now.isBefore(completed) ? "BAKING" : "COMPLETE";
            percentage = 100.0f;
        }
        if (state.equals(deployment.getState()) && Objects.equals(percentage, deployment.getPercentageComplete())) {
            return deployment;
        }
        Deployment refreshed = copy(deployment);
        refreshed.setState(state);
        refreshed.setPercentageComplete(percentage);
        if ("COMPLETE".equals(state)) {
            refreshed.setCompletedAt(completed.toString());
        }
        deploymentStore.put(refreshed.getApplicationId() + "::" + refreshed.getEnvironmentId()
                + "::" + refreshed.getDeploymentNumber(), refreshed);
        return refreshed;
    }

    private Duration deploymentDuration(int minutes) {
        return minutes == 0 ? Duration.ZERO
                : Duration.ofMillis(Math.max(1L, Math.round(Duration.ofMinutes(minutes).toMillis() * deploymentTimeScale)));
    }

    /** Growth steps are evenly spaced across the rollout; final bake begins after its full duration. */
    private static float rolloutPercentage(Deployment deployment, long elapsedMillis, long durationMillis) {
        float growth = deployment.getGrowthFactor() == null ? 100.0f : deployment.getGrowthFactor();
        boolean exponential = "EXPONENTIAL".equals(deployment.getGrowthType());
        int steps = exponential ? (int) Math.ceil(Math.log(100.0 / growth) / Math.log(2)) + 1
                : (int) Math.ceil(100.0 / growth);
        long step = Math.max(0, elapsedMillis) * steps / durationMillis;
        if (step == 0) {
            return 0.0f;
        }
        return (float) Math.min(100.0, exponential ? growth * Math.pow(2, step - 1) : growth * step);
    }

    public synchronized DeploymentPage listDeployments(String applicationIdentifier,
                                          String environmentIdentifier,
                                          Integer maxResults,
                                          String nextToken) {
        return listDeployments(applicationIdentifier, environmentIdentifier, maxResults, nextToken, false);
    }

    /** {@link #listDeployments} for a request's already resolved application and environment IDs. */
    public synchronized DeploymentPage listDeploymentsById(String applicationId, String environmentId,
                                                           Integer maxResults, String nextToken) {
        return listDeployments(applicationId, environmentId, maxResults, nextToken, true);
    }

    private DeploymentPage listDeployments(String applicationIdentifier, String environmentIdentifier,
                                           Integer maxResults, String nextToken, boolean pinned) {
        String appId = application(applicationIdentifier, pinned).getId();
        String envId = environment(appId, environmentIdentifier, pinned).getId();
        int pageSize = maxResults == null ? 50 : maxResults;
        if (pageSize < 1 || pageSize > 50) {
            throw new AwsException("BadRequestException", "max_results must be between 1 and 50", 400);
        }

        String scope = deploymentScope(appId, envId);
        Integer afterDeploymentNumber = null;
        if (nextToken != null) {
            DeploymentPageToken token = deploymentPageTokens.get(nextToken);
            if (token == null || !token.scope().equals(scope)) {
                throw new AwsException("BadRequestException", "Invalid next_token", 400);
            }
            afterDeploymentNumber = token.lastDeploymentNumber();
        }

        List<Deployment> deployments = deploymentStore.scan(k -> true).stream()
                .filter(deployment -> appId.equals(deployment.getApplicationId()))
                .filter(deployment -> envId.equals(deployment.getEnvironmentId()))
                .sorted(Comparator.comparingInt(Deployment::getDeploymentNumber).reversed())
                .toList();

        int start = 0;
        if (afterDeploymentNumber != null) {
            while (start < deployments.size()
                    && deployments.get(start).getDeploymentNumber() >= afterDeploymentNumber) {
                start++;
            }
        }

        int end = Math.min(start + pageSize, deployments.size());
        List<DeploymentSummary> items = deployments.subList(start, end).stream()
                .map(this::toDeploymentSummary)
                .toList();
        String resultToken = null;
        if (end < deployments.size()) {
            resultToken = createDeploymentPageToken(scope,
                    items.get(items.size() - 1).getDeploymentNumber());
        } else if (nextToken != null) {
            deploymentPageTokens.remove(nextToken);
        }
        return new DeploymentPage(items, resultToken);
    }

    /**
     * The deployment with the profile name and strategy settings it recorded when it started, so changing
     * the profile or the strategy, or deleting the strategy, leaves them as they were. A deployment stored
     * before Floci recorded them reads them from the profile and the strategy while those exist. The type is USER.
     */
    private DeploymentSummary toDeploymentSummary(Deployment stored) {
        Deployment deployment = refreshDeployment(stored);
        DeploymentSummary summary = new DeploymentSummary();
        summary.setConfigurationProfileId(deployment.getConfigurationProfileId());
        summary.setConfigurationVersion(deployment.getConfigurationVersion());
        summary.setVersionLabel(deployment.getVersionLabel());
        summary.setDeploymentNumber(deployment.getDeploymentNumber());
        summary.setState(deployment.getState());
        summary.setConfigurationName(deployment.getConfigurationName());
        ConfigurationProfile profile = profileStore.get(deployment.getConfigurationProfileId()).orElse(null);
        if (profile != null && deployment.getConfigurationName() == null) {
            summary.setConfigurationName(profile.getName());
        }
        // AWS reports every deployment of a user's, the ones they start and the ones they stop, with the type USER.
        summary.setType("USER");
        summary.setFinalBakeTimeInMinutes(deployment.getFinalBakeTimeInMinutes());
        if (deployment.getDeploymentDurationInMinutes() != null) {
            summary.setDeploymentDurationInMinutes(deployment.getDeploymentDurationInMinutes());
            summary.setGrowthFactor(deployment.getGrowthFactor());
            summary.setGrowthType(deployment.getGrowthType());
        } else {
            findDeploymentStrategy(deployment.getDeploymentStrategyId()).ifPresent(strategy -> {
                summary.setDeploymentDurationInMinutes(strategy.getDeploymentDurationInMinutes());
                if (deployment.getFinalBakeTimeInMinutes() == null) {
                    summary.setFinalBakeTimeInMinutes(strategy.getFinalBakeTimeInMinutes());
                }
                summary.setGrowthFactor(strategy.getGrowthFactor());
                summary.setGrowthType(strategy.getGrowthType());
            });
        }
        summary.setPercentageComplete(deployment.getPercentageComplete() != null
                ? deployment.getPercentageComplete() : "COMPLETE".equals(deployment.getState()) ? 100.0f : 0.0f);
        summary.setStartedAt(deployment.getStartedAt());
        summary.setCompletedAt(deployment.getCompletedAt());

        return summary;
    }

    private String createDeploymentPageToken(String scope, int lastDeploymentNumber) {
        while (deploymentPageTokens.size() >= MAX_DEPLOYMENT_PAGE_TOKENS) {
            deploymentPageTokens.keySet().stream().findFirst().ifPresent(deploymentPageTokens::remove);
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        deploymentPageTokens.put(token, new DeploymentPageToken(scope, lastDeploymentNumber));
        return token;
    }

    private String deploymentScope(String appId, String envId) {
        return regions.getAccountId() + "/" + regions.getRegion() + "/" + appId + "::" + envId;
    }

    private record DeploymentPageToken(String scope, int lastDeploymentNumber) {
    }

    public record DeploymentPage(List<DeploymentSummary> items, String nextToken) {
    }

    public synchronized String getActiveVersion(String envId, String profileId) {
        return activeConfigStore.get(activeKey(envId, profileId)).orElse(null);
    }

    /**
     * {@link #getActiveVersion}, once {@code caller} may have AppConfig decrypt what is deployed, where the deployment
     * that serves it named a customer managed key.
     */
    public synchronized String getActiveVersion(String appId, String envId, String profileId, Caller caller) {
        String version = getActiveVersion(envId, profileId);
        if (version != null) {
            // Deployments of an earlier Floci name no key, and none is recorded as the active one.
            activeDeployments.get(activeKey(envId, profileId))
                    .map(number -> deploymentStore.get(appId + "::" + envId + "::" + number)
                            .orElseThrow(() -> deploymentNotFound(appId, envId, number)))
                    .filter(deployment -> deployment.getDataKeyArn() != null)
                    .ifPresent(deployment -> keys().decryptDeployment(deployment.getDataKeyArn(),
                            deploymentArn(deployment), caller));
        }
        return version;
    }

    /** Reads a deployment's admitted S3 content without using its retrieval role again. */
    public ConfigurationContent getS3ConfigurationContent(String applicationId, String profileId, String version) {
        getConfigurationProfile(applicationId, profileId);
        return sourceContentStore.get(applicationId + "::" + profileId + "::" + version)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "S3 configuration content was not retrieved by a deployment.", 404));
    }

    // ──────────────────────────── Tags ────────────────────────────

    String tagResourceArn(String region, String resource) {
        if (!regions.getRegion().equals(region)) {
            throw missingTagResource();
        }
        return regions.buildArn("appconfig", region, resource);
    }

    public Map<String, String> getResourceTags(String type, String applicationId, String id) {
        return Map.copyOf(tagTarget(type, applicationId, id).tags());
    }

    public synchronized void tagResource(String type, String applicationId, String id, Map<String, String> tags) {
        TagTarget target = tagTarget(type, applicationId, id);
        Map<String, String> merged = new HashMap<>(target.tags());
        merged.putAll(validatedTags(tags));
        if (SystemTags.counted(merged) > 50) {
            throw invalidTags();
        }
        target.write().accept(merged);
    }

    public synchronized void untagResource(String type, String applicationId, String id, List<String> keys) {
        TagTarget target = tagTarget(type, applicationId, id);
        if (keys == null || keys.size() > 50) {
            throw invalidTags();
        }
        keys.forEach(AppConfigService::validateTagKey);
        Map<String, String> remaining = new HashMap<>(target.tags());
        keys.forEach(remaining::remove);
        target.write().accept(remaining);
    }

    private TagTarget tagTarget(String type, String applicationId, String id) {
        if (applicationId != null) {
            requireApplicationById(applicationId);
        }
        return switch (AppConfigResourceType.forKind(type)) {
            case APPLICATION -> tagTarget(requireApplicationById(id), Application::getTags,
                    Application::setTags, applicationStore, id);
            case ENVIRONMENT -> tagTarget(environmentStore.get(id)
                            .filter(value -> value.getApplicationId().equals(applicationId))
                            .orElseThrow(AppConfigService::missingTagResource),
                    Environment::getTags, Environment::setTags, environmentStore, id);
            case CONFIGURATION_PROFILE -> tagTarget(profileStore.get(id)
                            .filter(value -> value.getApplicationId().equals(applicationId))
                            .orElseThrow(AppConfigService::missingTagResource),
                    ConfigurationProfile::getTags, ConfigurationProfile::setTags, profileStore, id);
            case DEPLOYMENT_STRATEGY -> tagTarget(strategyStore.get(id)
                            .orElseThrow(AppConfigService::missingTagResource),
                    DeploymentStrategy::getTags, DeploymentStrategy::setTags, strategyStore, id);
            case null, default -> throw missingTagResource();
        };
    }

    private static <T> TagTarget tagTarget(T entity, Function<T, Map<String, String>> read,
                                           BiConsumer<T, Map<String, String>> set,
                                           StorageBackend<String, T> store, String id) {
        return new TagTarget(read.apply(entity), tags -> {
            T changed = copy(entity);
            set.accept(changed, tags);
            store.put(id, changed);
        });
    }

    private record TagTarget(Map<String, String> tags, Consumer<Map<String, String>> write) {}

    private static Map<String, String> requestTags(Map<String, Object> request) {
        return request.containsKey("Tags") ? validatedTags(request.get("Tags")) : Map.of();
    }

    private static Map<String, String> validatedTags(Object value) {
        if (!(value instanceof Map<?, ?> supplied) || SystemTags.counted(supplied) > 50) {
            throw invalidTags();
        }
        Map<String, String> tags = new HashMap<>();
        for (Map.Entry<?, ?> entry : supplied.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String text)
                    || text.codePointCount(0, text.length()) > 256) {
                throw invalidTags();
            }
            validateTagKey(key);
            tags.put(key, text);
        }
        return tags;
    }

    private static void validateTagKey(String key) {
        if (key == null || key.isEmpty() || key.startsWith("aws:") && !SystemTags.given(key)
                || key.codePointCount(0, key.length()) > 128) {
            throw invalidTags();
        }
    }

    private static AwsException invalidTags() {
        return new AwsException("BadRequestException",
                "Tags require at most 50 string entries, keys of 1 to 128 characters and values up to 256 characters.", 400);
    }

    private static AwsException missingTagResource() {
        return new AwsException("ResourceNotFoundException", "The AppConfig resource does not exist.", 404);
    }

    public Map<String, String> getApplicationTags(String appId) {
        return Map.copyOf(getApplication(appId).getTags());
    }

    /**
     * The ARN of the caller's application whose id or name is {@code idOrName} in the Region, as AppConfig Data finds
     * the application a session names; empty for none, or for a name two applications share, which AppConfig refuses.
     */
    public Optional<String> applicationArn(String idOrName, String region) {
        try {
            return Optional.of(regions.buildArn("appconfig", region,
                    APPLICATION_RESOURCE + resolveApplication(idOrName).getId()));
        } catch (AwsException e) {
            return Optional.empty();
        }
    }

    /**
     * The ARN of the caller's application, environment, configuration profile or configuration an ARN names in the
     * request's Region, each of its segments that names one by its name or its id written as that resource's id, as
     * AppConfig's handlers resolve a name; empty for another ARN, or one naming no resource the caller holds there.
     */
    public Optional<String> storedArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "appconfig")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        if (!parsed.region().equals(regions.getRegion()) || !parsed.accountId().equals(regions.getAccountId())
                || parts.length < 2 || !AppConfigResourceType.APPLICATION.kind().equals(parts[0])) {
            return Optional.empty();
        }
        try {
            String application = APPLICATION_RESOURCE + resolveApplication(parts[1]).getId();
            String appId = application.substring(APPLICATION_RESOURCE.length());
            String resource;
            if (parts.length == 2) {
                resource = application;
            } else if (parts.length == 4 && AppConfigResourceType.ENVIRONMENT.kind().equals(parts[2])) {
                resource = application + AppConfigResourceType.ENVIRONMENT.segment() + resolveEnvironment(appId, parts[3]).getId();
            } else if (parts.length == 4 && AppConfigResourceType.CONFIGURATION_PROFILE.kind().equals(parts[2])) {
                resource = application + AppConfigResourceType.CONFIGURATION_PROFILE.segment() + resolveConfigurationProfile(appId, parts[3]).getId();
            } else if (parts.length == 6 && AppConfigResourceType.ENVIRONMENT.kind().equals(parts[2])
                    && AppConfigResourceType.CONFIGURATION.kind().equals(parts[4])) {
                resource = application + AppConfigResourceType.ENVIRONMENT.segment() + resolveEnvironment(appId, parts[3]).getId()
                        + AppConfigResourceType.CONFIGURATION.segment() + resolveConfigurationProfile(appId, parts[5]).getId();
            } else {
                return Optional.empty();
            }
            return Optional.of(regions.buildArn("appconfig", parsed.region(), resource));
        } catch (AwsException notHeld) {
            return Optional.empty();
        }
    }

    /**
     * The tags of the application, environment, configuration profile or deployment strategy {@code arn} names by its
     * ids, read in the ARN's account and Region, which IAM gives a condition on a resource's tags; empty for any other
     * resource, for one it does not hold, or for an ARN in a partition its Region does not belong to.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "appconfig")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.partition().equals(AwsRegions.partitionFor(parsed.region()))) {
            return Map.of();
        }
        String id = parsed.resource().startsWith(APPLICATION_RESOURCE)
                ? parsed.resource().substring(APPLICATION_RESOURCE.length()) : "";
        if (parsed.resource().startsWith(STRATEGY_RESOURCE)) {
            String strategyId = parsed.resource().substring(STRATEGY_RESOURCE.length());
            return strategyStore.readInAccount(parsed.accountId(), parsed.region(), strategyId)
                    .filter(strategy -> strategyId.equals(strategy.getId()))
                    .map(DeploymentStrategy::getTags)
                    .orElse(Map.of());
        }
        String[] environmentPath = id.split("/", -1);
        if (environmentPath.length == 3 && AppConfigResourceType.ENVIRONMENT.kind().equals(environmentPath[1])) {
            return storedEnvironmentTags(parsed, environmentPath[0], environmentPath[2]);
        }
        if (environmentPath.length == 3 && AppConfigResourceType.CONFIGURATION_PROFILE.kind().equals(environmentPath[1])) {
            String appId = environmentPath[0];
            String profileId = environmentPath[2];
            return profileStore.readInAccount(parsed.accountId(), parsed.region(), profileId)
                    .filter(profile -> profileId.equals(profile.getId()) && appId.equals(profile.getApplicationId()))
                    .map(ConfigurationProfile::getTags)
                    .orElse(Map.of());
        }
        if (id.isEmpty() || id.contains("/")) {
            return Map.of();
        }
        return applicationStore.readInAccount(parsed.accountId(), parsed.region(), id)
                .filter(app -> id.equals(app.getId()))
                .map(Application::getTags)
                .orElse(Map.of());
    }

    private Map<String, String> storedEnvironmentTags(AwsArnUtils.Arn arn, String appId, String envId) {
        return environmentStore.readInAccount(arn.accountId(), arn.region(), envId)
                .filter(env -> envId.equals(env.getId()) && appId.equals(env.getApplicationId()))
                .map(Environment::getTags)
                .orElse(Map.of());
    }

    public synchronized void tagApplication(String appId, Map<String, String> tags) {
        Application app = copy(getApplication(appId));
        app.getTags().putAll(tags);
        applicationStore.put(app.getId(), app);
    }

    public synchronized void untagApplication(String appId, List<String> tagKeys) {
        Application app = copy(getApplication(appId));
        tagKeys.forEach(app.getTags()::remove);
        applicationStore.put(app.getId(), app);
    }

    public Map<String, String> getEnvironmentTags(String appId, String envId) {
        return storedEnvironment(appId, envId).getTags();
    }

    public synchronized void tagEnvironment(String appId, String envId, Map<String, String> tags) {
        Environment env = copy(storedEnvironment(appId, envId));
        env.getTags().putAll(tags);
        environmentStore.put(env.getId(), env);
    }

    public synchronized void untagEnvironment(String appId, String envId, List<String> tagKeys) {
        Environment env = copy(storedEnvironment(appId, envId));
        tagKeys.forEach(env.getTags()::remove);
        environmentStore.put(env.getId(), env);
    }

    public Map<String, String> getConfigurationProfileTags(String appId, String profileId) {
        return getConfigurationProfile(appId, profileId).getTags();
    }

    public synchronized void tagConfigurationProfile(String appId, String profileId, Map<String, String> tags) {
        ConfigurationProfile profile = copy(getConfigurationProfile(appId, profileId));
        profile.getTags().putAll(tags);
        profileStore.put(profile.getId(), profile);
    }

    public synchronized void untagConfigurationProfile(String appId, String profileId, List<String> tagKeys) {
        ConfigurationProfile profile = copy(getConfigurationProfile(appId, profileId));
        tagKeys.forEach(profile.getTags()::remove);
        profileStore.put(profile.getId(), profile);
    }

    /** A stored deployment strategy's tags; a predefined strategy holds none. */
    public Map<String, String> getDeploymentStrategyTags(String id) {
        return strategyStore.get(id).map(DeploymentStrategy::getTags).orElseGet(() -> {
            getDeploymentStrategy(id);
            return Map.of();
        });
    }

    /** Tags a stored deployment strategy. A predefined one is AWS's own, so Floci keeps no tags for it. */
    public synchronized void tagDeploymentStrategy(String id, Map<String, String> tags) {
        DeploymentStrategy strategy = storedDeploymentStrategy(id);
        if (strategy != null) {
            strategy.getTags().putAll(tags);
            strategyStore.put(strategy.getId(), strategy);
        }
    }

    public synchronized void untagDeploymentStrategy(String id, List<String> tagKeys) {
        DeploymentStrategy strategy = storedDeploymentStrategy(id);
        if (strategy != null) {
            tagKeys.forEach(strategy.getTags()::remove);
            strategyStore.put(strategy.getId(), strategy);
        }
    }

    /** A copy of the stored strategy {@code id} to change, null for a predefined one; unknown ids are not found. */
    private DeploymentStrategy storedDeploymentStrategy(String id) {
        Optional<DeploymentStrategy> stored = strategyStore.get(id);
        if (stored.isEmpty()) {
            getDeploymentStrategy(id);
            return null;
        }
        return copy(stored.get());
    }

    /**
     * Sets the tags of the application whose ID is exactly {@code applicationId} to {@code tags},
     * removing any other key, as a CloudFormation create or update of {@code Tags} does; {@code tags}
     * is not null. Unlike {@link #tagApplication} (TagResource) it never falls back to a name, so tags
     * for an application already deleted through the API fail with ResourceNotFoundException rather
     * than land on another named like its ID.
     */
    public synchronized void setApplicationTags(String applicationId, Map<String, String> tags) {
        Application app = copy(requireApplicationById(applicationId));
        app.setTags(validatedTags(tags));
        applicationStore.put(app.getId(), app);
    }

    /**
     * A copy of a stored entity for a write to change and put back. The in-memory stores hand out the
     * stored instance itself, so changing it in place would change an entity a caller read earlier,
     * such as one a GetApplication is still serializing, under that caller. The models are plain
     * Jackson beans, as storage persists them, so a round trip copies every field.
     */
    private static <T> T copy(T entity) {
        return StorageJson.copy(entity);
    }

    private static String shortId(int length) {
        return UUID.randomUUID().toString().replace("-", "").substring(0, length);
    }
}
