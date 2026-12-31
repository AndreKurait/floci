package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.codedeploy.model.Application;
import io.floci.aws.services.codedeploy.model.ApplicationRevision;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.codedeploy.model.DeploymentConfig;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import io.floci.aws.services.codedeploy.model.OnPremisesInstance;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ecs.EcsResourceType;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaResourceType;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.ssm.SsmCommandService;
import io.floci.core.storage.StorageBackedMap;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class CodeDeployService {

    private static final Logger LOG = Logger.getLogger(CodeDeployService.class);

    // Lambda/ECS validation hooks must call PutLifecycleEventHookExecutionStatus within one hour.
    private static final Duration DEFAULT_HOOK_CALLBACK_TIMEOUT = Duration.ofHours(1);
    private static final Duration STOP_POLL_INTERVAL = Duration.ofMillis(200);
    private static final Duration SSM_POLL_INTERVAL = Duration.ofMillis(500);
    private static final String LAUNCH_CREATOR = "autoScaling";
    private static final String LAUNCH_FOLLOWUP_CREATOR = "CodeDeploy";
    private static final String ROLLBACK_CREATOR = "codeDeployRollback";

    private final ServiceRoleCallAuthorizer roleAuthorizer;
    private final ServiceRoleAuthorizer serviceRoles;
    private final LambdaService lambdaService;
    private final EcsService ecsService;
    private final ElbV2Service elbV2Service;
    private final SsmCommandService ssmCommandService;
    private final Ec2Service ec2Service;
    private final CodeDeployAgentDeployment agentDeployment;
    private final CodeDeployLaunchHooks launchHooks;
    private final ObjectMapper mapper;
    private final ObjectMapper yamlMapper;
    private final RegionResolver regionResolver;
    private final StorageFactory storageFactory;
    private final Duration hookCallbackTimeout;
    private final Clock clock;
    private final CodeDeployTimer timer;

    public CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                             ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                             Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                             StorageFactory storageFactory,
                      ServiceRoleCallAuthorizer roleAuthorizer, ServiceRoleAuthorizer serviceRoles) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, DEFAULT_HOOK_CALLBACK_TIMEOUT, Clock.systemUTC(),
                roleAuthorizer, serviceRoles);
    }

    CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                      ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                      Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                      StorageFactory storageFactory, Duration hookCallbackTimeout, Clock clock,
                      ServiceRoleCallAuthorizer roleAuthorizer, ServiceRoleAuthorizer serviceRoles) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, hookCallbackTimeout, clock, null, roleAuthorizer, serviceRoles);
    }

    public CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                             ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                             Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                             StorageFactory storageFactory, CodeDeployAgentDeployment agentDeployment,
                      ServiceRoleCallAuthorizer roleAuthorizer, ServiceRoleAuthorizer serviceRoles) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, DEFAULT_HOOK_CALLBACK_TIMEOUT, Clock.systemUTC(), agentDeployment,
                roleAuthorizer, serviceRoles);
    }

    CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                      ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                      Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                      StorageFactory storageFactory, Duration hookCallbackTimeout, Clock clock,
                      CodeDeployAgentDeployment agentDeployment,
                      ServiceRoleCallAuthorizer roleAuthorizer, ServiceRoleAuthorizer serviceRoles) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, hookCallbackTimeout, clock, agentDeployment, null,
                roleAuthorizer, serviceRoles);
    }

    @Inject
    public CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                             ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                             Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                             StorageFactory storageFactory, CodeDeployAgentDeployment agentDeployment,
                             CodeDeployLaunchHooks launchHooks,
                      ServiceRoleCallAuthorizer roleAuthorizer, ServiceRoleAuthorizer serviceRoles) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, DEFAULT_HOOK_CALLBACK_TIMEOUT, Clock.systemUTC(),
                agentDeployment, launchHooks, roleAuthorizer, serviceRoles);
    }

    CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                      ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                      Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                      StorageFactory storageFactory, Duration hookCallbackTimeout, Clock clock,
                      CodeDeployAgentDeployment agentDeployment, CodeDeployLaunchHooks launchHooks,
                      ServiceRoleCallAuthorizer roleAuthorizer, ServiceRoleAuthorizer serviceRoles) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, hookCallbackTimeout, clock, agentDeployment,
                launchHooks, CodeDeployTimer.SYSTEM, roleAuthorizer, serviceRoles);
    }

    CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                      ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                      Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                      StorageFactory storageFactory, Duration hookCallbackTimeout, Clock clock,
                      CodeDeployAgentDeployment agentDeployment, CodeDeployLaunchHooks launchHooks,
                      CodeDeployTimer timer,
                      ServiceRoleCallAuthorizer roleAuthorizer, ServiceRoleAuthorizer serviceRoles) {
        this.roleAuthorizer = roleAuthorizer;
        this.serviceRoles = serviceRoles;
        this.launchHooks = launchHooks;
        this.lambdaService = lambdaService;
        this.ecsService = ecsService;
        this.elbV2Service = elbV2Service;
        this.ssmCommandService = ssmCommandService;
        this.ec2Service = ec2Service;
        this.agentDeployment = agentDeployment;
        this.mapper = mapper;
        this.yamlMapper = JacksonConfig.yamlMapper();
        this.regionResolver = regionResolver;
        this.storageFactory = storageFactory;
        this.hookCallbackTimeout = hookCallbackTimeout;
        this.clock = clock;
        this.timer = timer;
    }

    public CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                      ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                      Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                      StorageFactory storageFactory, CodeDeployAgentDeployment agentDeployment,
                      ServiceRoleCallAuthorizer roleAuthorizer, ServiceRoleAuthorizer serviceRoles,
                      CodeDeployLaunchHooks launchHooks) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, agentDeployment, launchHooks, roleAuthorizer, serviceRoles);
    }

    CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                      ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                      Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                      StorageFactory storageFactory, Duration hookCallbackTimeout, Clock clock,
                      CodeDeployAgentDeployment agentDeployment, ServiceRoleCallAuthorizer roleAuthorizer,
                      ServiceRoleAuthorizer serviceRoles, CodeDeployLaunchHooks launchHooks) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, hookCallbackTimeout, clock, agentDeployment, launchHooks,
                roleAuthorizer, serviceRoles);
    }

    CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                      ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                      Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                      StorageFactory storageFactory, Duration hookCallbackTimeout, Clock clock,
                      CodeDeployAgentDeployment agentDeployment, ServiceRoleCallAuthorizer roleAuthorizer,
                      ServiceRoleAuthorizer serviceRoles, CodeDeployLaunchHooks launchHooks,
                      CodeDeployTimer timer) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, hookCallbackTimeout, clock, agentDeployment, launchHooks, timer,
                roleAuthorizer, serviceRoles);
    }

    // ---- Durable (persisted) ----
    /** CreateApplication's constraints from the CodeDeploy API reference. */
    private static final Pattern APPLICATION_NAME = Pattern.compile("[A-Za-z0-9+=,.@_-]{1,100}");
    private static final int MAX_BATCH_REVISIONS = 25;
    private static final Set<String> COMPUTE_PLATFORMS = Set.of("Server", "Lambda", "ECS", "Kubernetes");
    private static final String TARGET_STATUS_FILTER = "TargetStatus";
    private static final String SERVER_INSTANCE_LABEL_FILTER = "ServerInstanceLabel";
    private static final String INSTANCE_LABEL = "instanceLabel";
    private static final Set<String> TARGET_STATUSES =
            Set.of("Pending", "InProgress", "Succeeded", "Failed", "Skipped", "Unknown", "Ready");

    // key: region -> name -> application
    private Map<String, Map<String, Application>> applications = new ConcurrentHashMap<>();
    // key: region -> appName -> groupName -> group
    private Map<String, Map<String, Map<String, DeploymentGroup>>> deploymentGroups = new ConcurrentHashMap<>();
    private AccountAwareStorageBackend<Map<String, Map<String, DeploymentGroup>>> deploymentGroupsStore;
    // key: region -> configName -> config (pre-seeded with built-ins)
    private Map<String, Map<String, DeploymentConfig>> deploymentConfigs = new ConcurrentHashMap<>();
    // key: resourceArn -> tags
    private Map<String, Map<String, String>> tags = new ConcurrentHashMap<>();
    // key: region -> instanceName -> OnPremisesInstance
    private Map<String, Map<String, OnPremisesInstance>> onPremisesInstances = new ConcurrentHashMap<>();
    private Map<String, SuccessfulAgentRevision> successfulAgentRevisions = new ConcurrentHashMap<>();
    // key: deploymentId -> the deployment, written when it starts, when a lifecycle event of it starts and when it ends
    private AccountAwareStorageBackend<StoredDeployment> deploymentStore =
            AccountAwareStorageBackend.inMemory("000000000000");
    // the deployments the last run of Floci left without an outcome
    private List<AccountAwareStorageBackend.AccountEntry<StoredDeployment>> interruptedDeployments = List.of();

    // key: region -> appName -> revision key -> revision; a write replaces the maps it changes
    private Map<String, Map<String, Map<String, ApplicationRevision>>> revisions = new ConcurrentHashMap<>();

    // ---- Transient runtime state (in memory only, the deployments filled from their store at start) ----
    // key: account/region -> deploymentId -> Deployment
    private final ConcurrentHashMap<RuntimeScope, ConcurrentHashMap<String, Deployment>> deployments =
            new ConcurrentHashMap<>();
    // key: account/region -> deploymentId -> targetId -> DeploymentTarget wrapper
    private final ConcurrentHashMap<RuntimeScope,
            ConcurrentHashMap<String, ConcurrentHashMap<String, Map<String, Object>>>> deploymentTargets =
            new ConcurrentHashMap<>();
    // key: lifecycleEventHookExecutionId -> CompletableFuture<status>
    private final ConcurrentHashMap<String, CompletableFuture<String>> hookFutures = new ConcurrentHashMap<>();
    // key: deploymentId -> stop flag
    private final ConcurrentHashMap<String, AtomicBoolean> stopFlags = new ConcurrentHashMap<>();
    private final StripedLocks agentGroupLocks = new StripedLocks(256);
    private final ConcurrentHashMap<AgentGroupScope, String> activeAgentDeployments = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AgentDeploymentContext> agentDeploymentContexts = new ConcurrentHashMap<>();

    private record RuntimeScope(String account, String region) {}
    private record AgentGroupScope(String account, String region, String groupId) {
        String historyKey() {
            return account + ":" + region + ":" + groupId;
        }
    }

    @RegisterForReflection
    public record SuccessfulAgentRevision(String deploymentId, Map<String, Object> revision,
                                           String fileExistsBehavior, String configName) {}

    /**
     * A deployment as its store keeps it. Its outcome is written before any caller sees the deployment end, so one that
     * has none when Floci starts was interrupted.
     *
     * @param agentGroupId the deployment group of an S3 agent deployment, null for every other one
     * @param ecsTraffic what an ECS deployment moves traffic with, null for every other one
     */
    @RegisterForReflection
    public record StoredDeployment(String region, Deployment deployment, Map<String, Map<String, Object>> targets,
                                   String agentGroupId, EcsTraffic ecsTraffic,
                                   CodeDeployAgentDeployment.Outcome outcome, Double completeTime) {
        StoredDeployment ended(CodeDeployAgentDeployment.Outcome result, double at) {
            return new StoredDeployment(region, deployment, targets, agentGroupId, ecsTraffic, result, at);
        }
    }

    @RegisterForReflection
    public record EcsTraffic(String clusterName, String serviceName, String blueTargetGroupArn,
                             String greenTargetGroupArn, List<String> listenerArns, List<String> testListenerArns,
                             String serviceRoleArn, String deploymentGroupArn) {}

    private record AgentDeploymentContext(AgentGroupScope scope, SuccessfulAgentRevision revision,
                                          AgentRollbackPolicy policy, boolean rollback, AtomicBoolean stop,
                                          AtomicBoolean rollbackRequested, boolean automatic) {}

    private record AgentRollbackPolicy(boolean enabled, List<String> events) {
        static AgentRollbackPolicy from(Map<String, Object> configuration) {
            if (configuration == null) {
                return new AgentRollbackPolicy(false, List.of());
            }
            Object enabled = configuration.getOrDefault("enabled", false);
            Object events = configuration.getOrDefault("events", List.of());
            if (!(enabled instanceof Boolean) || !(events instanceof List<?> values)
                    || values.stream().anyMatch(value -> !(value instanceof String)
                            || !Set.of("DEPLOYMENT_FAILURE", "DEPLOYMENT_STOP_ON_ALARM",
                                    "DEPLOYMENT_STOP_ON_REQUEST").contains(value))) {
                throw new AwsException("InvalidAutoRollbackConfigException",
                        "Rollback configuration requires a boolean enabled and valid event names", 400);
            }
            List<String> names = values.stream().map(String.class::cast).toList();
            if (Boolean.TRUE.equals(enabled) && names.stream().anyMatch(value -> !"DEPLOYMENT_FAILURE".equals(value))) {
                throw new AwsException("UnsupportedOperationException",
                        "S3 agent deployments support failure rollback; use StopDeployment for an explicit rollback. "
                                + "Automatic alarm and request-stop triggers are not implemented", 400);
            }
            return new AgentRollbackPolicy((Boolean) enabled, names);
        }

        Map<String, Object> configuration() {
            return Map.of("enabled", enabled, "events", events);
        }
    }

    private record AutomaticTarget(String instanceId, boolean followup) {}

    /** The service role of a deployment group and the group's ARN, which the role's trust policy sees as its source. */
    private record GroupRole(String roleArn, String groupArn) {
        String account() {
            return AwsArnUtils.parse(groupArn).accountId();
        }
    }

    @PostConstruct
    void initializeStorage() {
        if (storageFactory == null) {
            return; // keeps non-CDI unit tests working
        }
        this.applications = storageBacked("codedeploy-applications.json",
                new TypeReference<Map<String, Map<String, Application>>>() {});
        this.deploymentGroupsStore = storageFactory.create("codedeploy", "codedeploy-deployment-groups.json",
                new TypeReference<Map<String, Map<String, Map<String, DeploymentGroup>>>>() {});
        this.deploymentGroups = new StorageBackedMap<>(deploymentGroupsStore);
        this.deploymentConfigs = storageBacked("codedeploy-deployment-configs.json",
                new TypeReference<Map<String, Map<String, DeploymentConfig>>>() {});
        this.tags = storageBacked("codedeploy-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.onPremisesInstances = storageBacked("codedeploy-on-premises-instances.json",
                new TypeReference<Map<String, Map<String, OnPremisesInstance>>>() {});
        this.successfulAgentRevisions = storageBacked("codedeploy-agent-successes.json",
                new TypeReference<Map<String, SuccessfulAgentRevision>>() {});
        this.deploymentStore = storageFactory.create("codedeploy", "codedeploy-deployments.json",
                new TypeReference<Map<String, StoredDeployment>>() {}, WriteProfile.APPEND_HEAVY);
        this.revisions = storageBacked("codedeploy-revisions.json",
                new TypeReference<Map<String, Map<String, Map<String, ApplicationRevision>>>>() {});
        normalizeRegionMaps(applications);
        normalizeDeploymentGroups();
        normalizeRegionMaps(deploymentConfigs);
        normalizeRegionMaps(tags);
        normalizeRegionMaps(onPremisesInstances);
        purgeDeregisteredOnPremisesInstances();
        reconcileBuiltInConfigs();
        loadDeployments();
    }

    private void loadDeployments() {
        List<AccountAwareStorageBackend.AccountEntry<StoredDeployment>> interrupted = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<StoredDeployment> entry
                : deploymentStore.scanAllAccountEntries(id -> true)) {
            StoredDeployment stored = entry.value();
            if (stored.outcome() == null) {
                interrupted.add(entry);
            } else {
                stored.outcome().publish(stored.deployment(), stored.completeTime());
            }
            RuntimeScope scope = new RuntimeScope(entry.accountId(), stored.region());
            deploymentTargets.computeIfAbsent(scope, ignored -> new ConcurrentHashMap<>())
                    .put(entry.key(), new ConcurrentHashMap<>(stored.targets()));
            deployments.computeIfAbsent(scope, ignored -> new ConcurrentHashMap<>())
                    .put(entry.key(), stored.deployment());
        }
        interruptedDeployments = interrupted;
    }

    /**
     * Ends every deployment that Floci's restart interrupted as {@code Failed}: nothing runs it any more, so whoever
     * waits for it would wait for ever. What a failing deployment puts back is put back, too.
     */
    void endInterruptedDeployments() {
        List<AccountAwareStorageBackend.AccountEntry<StoredDeployment>> interrupted = interruptedDeployments;
        interruptedDeployments = List.of();
        for (AccountAwareStorageBackend.AccountEntry<StoredDeployment> entry : interrupted) {
            StoredDeployment stored = entry.value();
            LOG.infov("Deployment {0} was interrupted by a restart and ends as Failed", entry.key());
            try {
                RequestScopes.runAs(entry.accountId(), stored.region(), () -> endInterrupted(stored));
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not put back what the interrupted deployment {0} had changed", entry.key());
            }
        }
    }

    private void endInterrupted(StoredDeployment stored) {
        Deployment deployment = stored.deployment();
        CodeDeployAgentDeployment.Outcome outcome = new CodeDeployAgentDeployment.Outcome("Failed", "INTERNAL_ERROR",
                "There was an internal error: a restart interrupted the deployment.");
        failUnfinishedTargets(stored.targets(), outcome.message());
        if (stored.agentGroupId() != null) {
            endInterruptedAgentDeployment(stored, outcome);
            return;
        }
        try {
            if (stored.ecsTraffic() != null) {
                putBackInterruptedEcsDeployment(stored);
            }
        } finally {
            end(deployment, outcome);
        }
    }

    @SuppressWarnings("unchecked")
    private void failUnfinishedTargets(Map<String, Map<String, Object>> targets, String message) {
        for (Map<String, Object> wrapper : targets.values()) {
            for (Object value : wrapper.values()) {
                if (!(value instanceof Map<?, ?>)) {
                    continue;
                }
                Map<String, Object> target = (Map<String, Object>) value;
                for (Map<String, Object> event : (List<Map<String, Object>>) target.get("lifecycleEvents")) {
                    if ("InProgress".equals(event.get("status"))) {
                        finishLifecycleEvent(event, "Failed", "UnknownError", message);
                    }
                }
                if ("InProgress".equals(target.get("status"))) {
                    updateTargetStatus(target, "Failed");
                } else if ("Pending".equals(target.get("status"))) {
                    updateTargetStatus(target, "Skipped");
                }
            }
        }
    }

    /** Resumes the Auto Scaling processes the deployment had suspended and starts its rollback when it asks for one. */
    private void endInterruptedAgentDeployment(StoredDeployment stored, CodeDeployAgentDeployment.Outcome outcome) {
        Deployment deployment = stored.deployment();
        String creator = deployment.getCreator();
        AgentGroupScope scope = new AgentGroupScope(regionResolver.getAccountId(), stored.region(),
                stored.agentGroupId());
        boolean automatic = LAUNCH_CREATOR.equals(creator) || LAUNCH_FOLLOWUP_CREATOR.equals(creator);
        AgentDeploymentContext context = new AgentDeploymentContext(scope, null,
                AgentRollbackPolicy.from(deployment.getAutoRollbackConfiguration()),
                ROLLBACK_CREATOR.equals(creator), new AtomicBoolean(), new AtomicBoolean(), automatic);
        agentDeploymentContexts.put(deployment.getDeploymentId(), context);
        DeploymentGroup group = findAgentGroup(scope);
        try {
            if (launchHooks != null && group != null && !automatic && "InProgress".equals(deployment.getStatus())) {
                launchHooks.resumeProcesses(stored.region(), group);
            }
        } finally {
            completeAgentDeployment(deployment, context, outcome);
        }
    }

    /**
     * Moves the traffic of an interrupted deployment back and then deletes the task set it had made. Neither when that
     * is the service's primary one already, and the task set stays while a listener may still send traffic to it.
     */
    private void putBackInterruptedEcsDeployment(StoredDeployment stored) {
        EcsTraffic traffic = stored.ecsTraffic();
        EcsService.ServiceTarget target = ecsService.findServiceTarget(traffic.clusterName(), traffic.serviceName(),
                stored.region()).orElse(null);
        if (target == null) {
            return;
        }
        GroupRole serviceRole = new GroupRole(traffic.serviceRoleArn(), traffic.deploymentGroupArn());
        String deploymentId = stored.deployment().getDeploymentId();
        TaskSet replacementTaskSet = ecsService.describeTaskSets(target.clusterName(), target.serviceName(), null,
                stored.region()).stream().filter(ts -> deploymentId.equals(ts.getExternalId())).findFirst().orElse(null);
        if (replacementTaskSet != null && ecsService.settlePrimaryTaskSet(target.clusterName(), target.serviceName(),
                replacementTaskSet.getTaskSetArn(), stored.region())) {
            return;
        }
        boolean restored = traffic.blueTargetGroupArn() == null || traffic.greenTargetGroupArn() == null
                || restoreInterruptedTraffic(stored, target, serviceRole);
        if (replacementTaskSet != null && restored) {
            discardTaskSet(stored.region(), serviceRole, target, replacementTaskSet);
        }
    }

    /** Moves the listeners the deployment had begun to move back to its service's production target group. */
    private boolean restoreInterruptedTraffic(StoredDeployment stored, EcsService.ServiceTarget target,
                                              GroupRole serviceRole) {
        EcsTraffic traffic = stored.ecsTraffic();
        EcsLoadBalancer serving = servingLoadBalancer(target, traffic.blueTargetGroupArn(),
                traffic.greenTargetGroupArn(), stored.region());
        boolean servesGreen = serving != null && serving.getTargetGroupArn().equals(traffic.greenTargetGroupArn());
        String production = servesGreen ? traffic.greenTargetGroupArn() : traffic.blueTargetGroupArn();
        String replacement = servesGreen ? traffic.blueTargetGroupArn() : traffic.greenTargetGroupArn();
        boolean restored = true;
        if (startedLifecycleEvent(stored, "AllowTraffic")) {
            restored = restoreTraffic(stored.region(), serviceRole, traffic.listenerArns(), replacement, production);
        }
        if (startedLifecycleEvent(stored, "TestTraffic")) {
            restored &= restoreTraffic(stored.region(), serviceRole, traffic.testListenerArns(), replacement,
                    production);
        }
        return restored;
    }

    @SuppressWarnings("unchecked")
    private static boolean startedLifecycleEvent(StoredDeployment stored, String name) {
        return stored.targets().values().stream()
                .map(wrapper -> (Map<String, Object>) wrapper.get("ecsTarget"))
                .flatMap(target -> ((List<Map<String, Object>>) target.get("lifecycleEvents")).stream())
                .anyMatch(event -> name.equals(event.get("lifecycleEventName")));
    }

    private <V> Map<String, V> storageBacked(String fileName, TypeReference<Map<String, V>> typeReference) {
        return new StorageBackedMap<>(storageFactory.create("codedeploy", fileName, typeReference));
    }

    /** After load, re-wrap persisted inner maps as {@link ConcurrentHashMap} (Jackson reads them as
     *  plain maps) so per-key mutation stays thread-safe. For two-level region maps. */
    private <V> void normalizeRegionMaps(Map<String, Map<String, V>> resources) {
        for (Map.Entry<String, Map<String, V>> entry : new ArrayList<>(resources.entrySet())) {
            if (!(entry.getValue() instanceof ConcurrentHashMap)) {
                resources.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
            }
        }
    }

    /** Older versions kept a Deregistered record; AWS purges it, and it would now block re-registration. */
    private void purgeDeregisteredOnPremisesInstances() {
        for (String region : new ArrayList<>(onPremisesInstances.keySet())) {
            if (onPremisesInstances.get(region).values()
                    .removeIf(i -> "Deregistered".equals(i.getRegistrationStatus()))) {
                persistRegion(onPremisesInstances, region);
            }
        }
    }

    /** Three-level normalization for deploymentGroups (region -> app -> group). */
    private void normalizeDeploymentGroups() {
        for (AccountAwareStorageBackend.AccountEntry<Map<String, Map<String, DeploymentGroup>>> regionEntry
                : deploymentGroupsStore.scanAllAccountEntries(region -> true)) {
            Map<String, Map<String, DeploymentGroup>> appMap = new ConcurrentHashMap<>();
            for (Map.Entry<String, Map<String, DeploymentGroup>> appEntry : regionEntry.value().entrySet()) {
                appMap.put(appEntry.getKey(), new ConcurrentHashMap<>(appEntry.getValue()));
            }
            deploymentGroupsStore.putForAccount(regionEntry.accountId(), regionEntry.key(), appMap);
        }
    }

    /** Top up any built-in deployment configs missing from already-loaded regions (forward-compat
     *  if the built-in list grows between Floci versions). Built-ins themselves are persisted. */
    private void reconcileBuiltInConfigs() {
        for (String region : new ArrayList<>(deploymentConfigs.keySet())) {
            Map<String, DeploymentConfig> store = deploymentConfigs.get(region);
            if (store == null) {
                continue;
            }
            double now = EpochSeconds.fromInstant(clock.instant());
            boolean changed = false;
            for (String name : BUILT_IN_CONFIG_NAMES) {
                if (!store.containsKey(name)) {
                    store.put(name, buildBuiltInConfig(name, now));
                    changed = true;
                }
            }
            if (changed) {
                deploymentConfigs.put(region, store);
            }
        }
    }

    /** {@link StorageBackedMap} only flushes on a top-level put, so an in-place mutation of an
     *  inner map must be written back by re-putting the region entry. */
    private <V> void persistRegion(Map<String, Map<String, V>> resources, String region) {
        Map<String, V> regionResources = resources.get(region);
        if (regionResources != null) {
            resources.put(region, regionResources);
        }
    }

    private static final class AppSpecInfo {
        String functionName;
        String aliasName;
        String currentVersion;
        String targetVersion;
        String beforeAllowTraffic;
        String afterAllowTraffic;
    }

    private static final class ServerAppSpecInfo {
        String os;
        Map<String, List<Map<String, Object>>> hooks; // hookName → [{location, timeout, runas}]
    }

    private static final class EcsAppSpecInfo {
        String taskDefinition;
        String containerName;
        int containerPort;
        String beforeInstall;
        String afterInstall;
        String afterAllowTestTraffic;
        String beforeAllowTraffic;
        String afterAllowTraffic;
    }

    private static final class TrafficRoutingInfo {
        final String type;
        final int percentage;
        final int intervalSeconds;

        TrafficRoutingInfo(String type, int percentage, int intervalSeconds) {
            this.type = type;
            this.percentage = percentage;
            this.intervalSeconds = intervalSeconds;
        }
    }

    private static final List<String> BUILT_IN_CONFIG_NAMES = List.of(
            "CodeDeployDefault.OneAtATime",
            "CodeDeployDefault.HalfAtATime",
            "CodeDeployDefault.AllAtOnce",
            "CodeDeployDefault.LambdaAllAtOnce",
            "CodeDeployDefault.LambdaCanary10Percent5Minutes",
            "CodeDeployDefault.LambdaCanary10Percent10Minutes",
            "CodeDeployDefault.LambdaCanary10Percent15Minutes",
            "CodeDeployDefault.LambdaCanary10Percent30Minutes",
            "CodeDeployDefault.LambdaLinear10PercentEvery1Minute",
            "CodeDeployDefault.LambdaLinear10PercentEvery2Minutes",
            "CodeDeployDefault.LambdaLinear10PercentEvery3Minutes",
            "CodeDeployDefault.LambdaLinear10PercentEvery10Minutes",
            "CodeDeployDefault.ECSAllAtOnce",
            "CodeDeployDefault.ECSCanary10Percent5Minutes",
            "CodeDeployDefault.ECSCanary10Percent15Minutes",
            "CodeDeployDefault.ECSLinear10PercentEvery1Minutes",
            "CodeDeployDefault.ECSLinear10PercentEvery3Minutes"
    );

    private Map<String, Application> applicationsFor(String region) {
        return applications.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, Map<String, DeploymentGroup>> deploymentGroupsFor(String region) {
        return deploymentGroups.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, DeploymentConfig> deploymentConfigsFor(String region) {
        return deploymentConfigs.computeIfAbsent(region, r -> {
            ConcurrentHashMap<String, DeploymentConfig> store = new ConcurrentHashMap<>();
            double now = EpochSeconds.fromInstant(clock.instant());
            for (String name : BUILT_IN_CONFIG_NAMES) {
                store.put(name, buildBuiltInConfig(name, now));
            }
            return store;
        });
    }

    private DeploymentConfig buildBuiltInConfig(String name, double now) {
        DeploymentConfig cfg = new DeploymentConfig();
        cfg.setDeploymentConfigId("d-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase());
        cfg.setDeploymentConfigName(name);
        cfg.setCreateTime(now);

        if (name.startsWith("CodeDeployDefault.Lambda")) {
            cfg.setComputePlatform("Lambda");
            if (name.equals("CodeDeployDefault.LambdaAllAtOnce")) {
                cfg.setTrafficRoutingConfig(Map.of("type", "AllAtOnce"));
            } else if (name.contains("Canary")) {
                int pct = 10;
                int minutes = extractMinutes(name);
                cfg.setTrafficRoutingConfig(Map.of("type", "TimeBasedCanary",
                        "timeBasedCanary", Map.of("canaryPercentage", pct, "canaryInterval", minutes)));
            } else if (name.contains("Linear")) {
                int pct = 10;
                int minutes = extractMinutes(name);
                cfg.setTrafficRoutingConfig(Map.of("type", "TimeBasedLinear",
                        "timeBasedLinear", Map.of("linearPercentage", pct, "linearInterval", minutes)));
            }
        } else if (name.startsWith("CodeDeployDefault.ECS")) {
            cfg.setComputePlatform("ECS");
            if (name.equals("CodeDeployDefault.ECSAllAtOnce")) {
                cfg.setTrafficRoutingConfig(Map.of("type", "AllAtOnce"));
            } else if (name.contains("Canary")) {
                int pct = 10;
                int minutes = extractMinutes(name);
                cfg.setTrafficRoutingConfig(Map.of("type", "TimeBasedCanary",
                        "timeBasedCanary", Map.of("canaryPercentage", pct, "canaryInterval", minutes)));
            } else if (name.contains("Linear")) {
                int pct = 10;
                int minutes = extractMinutes(name);
                cfg.setTrafficRoutingConfig(Map.of("type", "TimeBasedLinear",
                        "timeBasedLinear", Map.of("linearPercentage", pct, "linearInterval", minutes)));
            }
        } else {
            cfg.setComputePlatform("Server");
            if (name.equals("CodeDeployDefault.AllAtOnce")) {
                cfg.setMinimumHealthyHosts(Map.of("type", "FLEET_PERCENT", "value", 0));
            } else if (name.equals("CodeDeployDefault.HalfAtATime")) {
                cfg.setMinimumHealthyHosts(Map.of("type", "FLEET_PERCENT", "value", 50));
            } else {
                cfg.setMinimumHealthyHosts(Map.of("type", "HOST_COUNT", "value", 1));
            }
        }
        return cfg;
    }

    private int extractMinutes(String name) {
        // e.g. "…Every1Minute" -> 1, "…5Minutes" -> 5
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)Minute").matcher(name);
        return m.find() ? Integer.parseInt(m.group(1)) : 1;
    }

    // ---- Applications ----

    public Application createApplication(String region, String name, String computePlatform,
                                          List<Map<String, String>> tags) {
        requireApplicationName(name);
        if (!APPLICATION_NAME.matcher(name).matches()) {
            throw new AwsException("InvalidApplicationNameException",
                    "The application name was specified in an invalid format.", 400);
        }
        if (computePlatform != null && !COMPUTE_PLATFORMS.contains(computePlatform)) {
            throw new AwsException("InvalidComputePlatformException",
                    "The computePlatform is invalid. The computePlatform should be Lambda, Server, or ECS.", 400);
        }
        Map<String, Application> store = applicationsFor(region);
        if (store.containsKey(name)) {
            throw new AwsException("ApplicationAlreadyExistsException",
                    name + " already exists.", 400);
        }
        Application app = new Application();
        app.setApplicationId(UUID.randomUUID().toString());
        app.setApplicationName(name);
        app.setCreateTime(EpochSeconds.fromInstant(clock.instant()));
        app.setLinkedToGitHub(false);
        app.setComputePlatform(computePlatform != null ? computePlatform : "Server");
        store.put(name, app);
        persistRegion(applications, region);

        if (tags != null && !tags.isEmpty()) {
            String arn = applicationArn(region, name);
            tagResource(arn, tags);
        }
        return app;
    }

    private static void requireApplicationName(String name) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("ApplicationNameRequiredException", "Application name is missing", 400);
        }
    }

    public Application getApplication(String region, String name) {
        requireApplicationName(name);
        if (name.isBlank()) {
            throw new AwsException("InvalidApplicationNameException",
                    "The application name was specified in an invalid format.", 400);
        }
        Application app = applicationsFor(region).get(name);
        if (app == null) {
            throw applicationNotFound(name);
        }
        return app;
    }

    public synchronized void updateApplication(String region, String currentName, String newName) {
        requireApplicationName(currentName);
        if (newName != null) {
            requireApplicationName(newName);
        }
        Map<String, Application> store = applicationsFor(region);
        Application app = store.get(currentName);
        if (app == null) {
            throw applicationNotFound(currentName);
        }
        if (newName != null && !newName.equals(currentName)) {
            if (store.containsKey(newName)) {
                throw new AwsException("ApplicationAlreadyExistsException",
                        "The application name: " + newName + " you want to update to already exist", 400);
            }
            store.remove(currentName);
            app.setApplicationName(newName);
            store.put(newName, app);
            persistRegion(applications, region);
            moveApplicationResources(region, currentName, newName);
        }
    }

    /** What an application holds stays with it under its new name. */
    private void moveApplicationResources(String region, String currentName, String newName) {
        moveTags(applicationArn(region, currentName), applicationArn(region, newName));
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groups = appGroups.get(currentName);
        if (groups != null) {
            groups.forEach((name, group) -> {
                group.setApplicationName(newName);
                moveTags(deploymentGroupArn(region, currentName, name), deploymentGroupArn(region, newName, name));
            });
            // Under both names for a moment, so a deployment that ends meanwhile finds its group.
            appGroups.put(newName, groups);
            appGroups.remove(currentName);
            persistRegion(deploymentGroups, region);
        }
        Map<String, ApplicationRevision> registered = revisionsOf(region, currentName);
        if (!registered.isEmpty()) {
            putRevisions(region, currentName, Map.of());
            putRevisions(region, newName, registered);
        }
    }

    private void moveTags(String fromArn, String toArn) {
        Map<String, String> moved = tags.remove(fromArn);
        if (moved != null) {
            tags.put(toArn, moved);
        }
    }

    public synchronized void deleteApplication(String region, String name) {
        // An application renamed to "" while that was taken can still be deleted.
        if (name == null || !applicationsFor(region).containsKey(name)) {
            requireApplicationName(name);
        }
        // AWS: DeleteApplication on an unknown name succeeds (no not-found error in its model).
        applicationsFor(region).remove(name);
        persistRegion(applications, region);
        if (!revisionsOf(region, name).isEmpty()) {
            putRevisions(region, name, Map.of());
        }
        // As on AWS, the application's deployment groups go with it.
        Map<String, DeploymentGroup> removedGroups = deploymentGroupsFor(region).remove(name);
        if (removedGroups != null) {
            removedGroups.keySet().forEach(group -> tags.remove(deploymentGroupArn(region, name, group)));
            removedGroups.values().forEach(group -> forgetAgentHistory(region, group.getDeploymentGroupId()));
            if (launchHooks != null) {
                removedGroups.values().forEach(group -> launchHooks.delete(region, group));
            }
            persistRegion(deploymentGroups, region);
        }
        tags.remove(applicationArn(region, name));
    }

    public List<String> listApplications(String region) {
        return new ArrayList<>(applicationsFor(region).keySet());
    }

    public PaginatedResult<String> listApplications(String region, String nextToken) {
        return page("ListApplications", region, "", listApplications(region), nextToken);
    }

    /** {@code filter} names the request inputs that select the list, so a token is refused for another selection. */
    public PaginatedResult<String> page(String operation, String region, String filter, List<String> all,
                                        String nextToken) {
        return Pagination.paginate(all, name -> name, 100, nextToken,
                "codedeploy:" + operation + ":" + regionResolver.getAccountId() + ":" + region + ":" + filter,
                token -> new AwsException("InvalidNextTokenException", "Invalid nextToken.", 400));
    }

    public List<Application> batchGetApplications(String region, List<String> names) {
        Map<String, Application> store = applicationsFor(region);
        return names.stream()
                .map(n -> {
                    Application a = store.get(n);
                    if (a == null) {
                        throw applicationNotFound(n);
                    }
                    return a;
                })
                .collect(Collectors.toList());
    }

    // ---- Deployment Groups ----

    private static void requireDeploymentGroupName(String name) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("DeploymentGroupNameRequiredException", "Deployment Group name is missing", 400);
        }
    }

    public synchronized DeploymentGroup createDeploymentGroup(String region, String appName, String groupName,
                                                              String deploymentConfigName, String serviceRoleArn,
                                                              Map<String, Object> fields,
                                                              List<Map<String, String>> tags) {
        Application application = getApplication(region, appName);
        requireDeploymentGroupName(groupName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.computeIfAbsent(appName, a -> new ConcurrentHashMap<>());
        synchronized (groupStore) {
            if (groupStore.containsKey(groupName)) {
                throw deploymentGroupAlreadyExists(groupName);
            }
            requireAssumableRole(region, appName, groupName, serviceRoleArn);
            if (deploymentConfigName != null) {
                getDeploymentConfig(region, deploymentConfigName);
            }
            DeploymentGroup group = new DeploymentGroup();
            group.setApplicationName(appName);
            group.setDeploymentGroupId(UUID.randomUUID().toString());
            group.setDeploymentGroupName(groupName);
            group.setDeploymentConfigName(deploymentConfigName != null
                    ? deploymentConfigName : "CodeDeployDefault.OneAtATime");
            group.setServiceRoleArn(serviceRoleArn);
            group.setComputePlatform(application.getComputePlatform());
            applyGroupFields(group, fields);
            String groupArn = deploymentGroupArn(region, appName, groupName);
            Map<String, String> previousTags = copyGroupTags(groupArn);
            if (launchHooks != null) {
                launchHooks.configure(region, null, group);
            }
            groupStore.put(groupName, group);
            try {
                persistRegion(deploymentGroups, region);
                if (tags != null && !tags.isEmpty()) {
                    tagResource(groupArn, tags);
                }
            } catch (RuntimeException failure) {
                groupStore.remove(groupName, group);
                compensateGroupWrite(region, failure);
                compensateGroupChange(failure, () -> restoreEntry(this.tags, groupArn, previousTags));
                if (launchHooks != null) {
                    compensateGroupChange(failure, () -> {
                        List<Map<String, Object>> remaining = launchHooks.delete(region, group);
                        if (!remaining.isEmpty()) {
                            throw new IllegalStateException("Managed launch hooks could not be removed: " + remaining);
                        }
                    });
                }
                throw failure;
            }
            return group;
        }
    }

    public DeploymentGroup getDeploymentGroup(String region, String appName, String groupName) {
        getApplication(region, appName);
        requireDeploymentGroupName(groupName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.get(appName);
        DeploymentGroup group = groupStore != null ? groupStore.get(groupName) : null;
        if (group == null) {
            throw deploymentGroupNotFound(groupName);
        }
        return group;
    }

    public DeploymentGroup updateDeploymentGroup(String region, String appName,
                                                  String currentGroupName, String newGroupName,
                                                  String deploymentConfigName, String serviceRoleArn,
                                                  Map<String, Object> fields) {
        return updateDeploymentGroupWithHooks(region, appName, currentGroupName, newGroupName,
                deploymentConfigName, serviceRoleArn, fields).group();
    }

    record UpdatedDeploymentGroup(DeploymentGroup group, List<Map<String, Object>> hooksNotCleanedUp) {}

    UpdatedDeploymentGroup updateDeploymentGroupWithHooks(String region, String appName,
                                                           String currentGroupName, String newGroupName,
                                                           String deploymentConfigName, String serviceRoleArn,
                                                           Map<String, Object> fields) {
        return changeDeploymentGroupWithHooks(region, appName, currentGroupName, newGroupName,
                deploymentConfigName, serviceRoleArn, fields, false);
    }

    private synchronized UpdatedDeploymentGroup changeDeploymentGroupWithHooks(String region, String appName,
                                                                                String currentGroupName,
                                                                                String newGroupName,
                                                                                String deploymentConfigName,
                                                                                String serviceRoleArn,
                                                                                Map<String, Object> fields,
                                                                                boolean replaceSettings) {
        DeploymentGroup previous = getDeploymentGroup(region, appName, currentGroupName);
        if (newGroupName != null) {
            requireDeploymentGroupName(newGroupName);
        }
        if (!replaceSettings && deploymentConfigName != null) {
            getDeploymentConfig(region, deploymentConfigName);
        }
        Map<String, DeploymentGroup> groupStore = deploymentGroupsFor(region)
                .computeIfAbsent(appName, a -> new ConcurrentHashMap<>());
        AgentGroupScope scope = new AgentGroupScope(regionResolver.getAccountId(), region, previous.getDeploymentGroupId());
        synchronized (agentGroupLocks.lockFor(scope)) {
            synchronized (groupStore) {
                if (groupStore.get(currentGroupName) != previous) {
                    throw deploymentGroupNotFound(currentGroupName);
                }
                String name = newGroupName == null ? currentGroupName : newGroupName;
                if (!name.equals(currentGroupName) && groupStore.containsKey(name)) {
                    throw deploymentGroupAlreadyExists(name);
                }
                if (!replaceSettings) {
                    requireAssumableRole(region, appName, name, serviceRoleArn);
                }
                DeploymentGroup group = replaceSettings ? new DeploymentGroup()
                        : mapper.convertValue(previous, DeploymentGroup.class);
                group.setApplicationName(previous.getApplicationName());
                group.setDeploymentGroupId(previous.getDeploymentGroupId());
                group.setComputePlatform(previous.getComputePlatform());
                group.setTargetRevision(previous.getTargetRevision());
                group.setDeploymentGroupName(name);
                if (replaceSettings || deploymentConfigName != null) {
                    group.setDeploymentConfigName(deploymentConfigName != null
                            ? deploymentConfigName : "CodeDeployDefault.OneAtATime");
                }
                if (replaceSettings || serviceRoleArn != null) {
                    group.setServiceRoleArn(serviceRoleArn);
                }
                applyGroupFields(group, fields);
                String previousArn = deploymentGroupArn(region, appName, currentGroupName);
                String updatedArn = deploymentGroupArn(region, appName, name);
                Map<String, String> previousTags = copyGroupTags(previousArn);
                Map<String, String> updatedTags = copyGroupTags(updatedArn);
                List<Map<String, Object>> remaining = launchHooks == null
                        ? List.of() : launchHooks.configure(region, previous, group);
                if (!name.equals(currentGroupName)) {
                    groupStore.remove(currentGroupName);
                }
                groupStore.put(name, group);
                try {
                    persistRegion(deploymentGroups, region);
                    if (!name.equals(currentGroupName)) {
                        Map<String, String> groupTags = tags.remove(previousArn);
                        if (groupTags != null) {
                            tags.put(updatedArn, groupTags);
                        }
                    }
                } catch (RuntimeException failure) {
                    groupStore.remove(name, group);
                    groupStore.put(currentGroupName, previous);
                    compensateGroupWrite(region, failure);
                    if (!name.equals(currentGroupName)) {
                        compensateGroupChange(failure, () -> restoreEntry(tags, previousArn, previousTags));
                        compensateGroupChange(failure, () -> restoreEntry(tags, updatedArn, updatedTags));
                    }
                    if (launchHooks != null) {
                        compensateGroupChange(failure, () -> {
                            List<Map<String, Object>> unrecovered = launchHooks.configure(region, group,
                                    mapper.convertValue(previous, DeploymentGroup.class));
                            if (!unrecovered.isEmpty()) {
                                throw new IllegalStateException("Managed launch hooks could not be removed: " + unrecovered);
                            }
                        });
                    }
                    throw failure;
                }
                return new UpdatedDeploymentGroup(group, remaining);
            }
        }
    }

    public void deleteDeploymentGroup(String region, String appName, String groupName) {
        deleteDeploymentGroupWithHooks(region, appName, groupName);
    }

    private Map<String, String> copyGroupTags(String arn) {
        Map<String, String> value = tags.get(arn);
        return value == null ? null : new ConcurrentHashMap<>(value);
    }

    private <V> void restoreEntry(Map<String, V> store, String key, V previous) {
        if (previous == null) {
            store.remove(key);
        } else {
            store.put(key, previous);
        }
    }

    private void compensateGroupWrite(String region, RuntimeException failure) {
        compensateGroupChange(failure, () -> persistRegion(deploymentGroups, region));
    }

    private void compensateGroupChange(RuntimeException failure, Runnable compensation) {
        try {
            compensation.run();
        } catch (RuntimeException compensationFailure) {
            if (compensationFailure != failure) {
                failure.addSuppressed(compensationFailure);
            }
            LOG.errorv(compensationFailure, "Unable to compensate a refused deployment group change");
        }
    }

    /**
     * With IAM enforcement on, refuses a service role CodeDeploy cannot assume for the group. A request
     * that names no role is not checked.
     */
    public void requireAssumableRole(String region, String appName, String groupName, String serviceRoleArn) {
        if (serviceRoleArn != null && serviceRoles.refusal(serviceRoleArn, regionResolver.getAccountId(),
                ServicePrincipals.of("codedeploy"), deploymentGroupArn(region, appName, groupName),
                List.of()).isPresent()) {
            throw new AwsException("InvalidRoleException", AwsArnUtils.looksLikeArn(serviceRoleArn)
                    ? "AWS CodeDeploy does not have the permissions required to assume the role " + serviceRoleArn + "."
                    : "ARNs must start with 'arn:': " + serviceRoleArn, 400);
        }
    }

    /**
     * Replaces the whole configuration while preserving managed hooks and write compensation. The service
     * role is not checked here, because a rollback puts the previous one back through this method as well:
     * an update calls {@link #requireAssumableRole} first.
     */
    public DeploymentGroup replaceDeploymentGroupSettings(String region, String appName, String groupName,
                                                          String deploymentConfigName, String serviceRoleArn,
                                                          Map<String, Object> fields) {
        return changeDeploymentGroupWithHooks(region, appName, groupName, null, deploymentConfigName,
                serviceRoleArn, fields, true).group();
    }

    synchronized List<Map<String, Object>> deleteDeploymentGroupWithHooks(String region, String appName,
                                                                          String groupName) {
        // AWS: succeeds when the application is already gone too (delete is idempotent end to end).
        if (appName != null && !appName.isBlank() && !applicationsFor(region).containsKey(appName)) {
            return List.of();
        }
        getApplication(region, appName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.get(appName);
        DeploymentGroup group = groupStore == null || groupName == null ? null : groupStore.get(groupName);
        // AWS: DeleteDeploymentGroup on an unknown group succeeds (no not-found error in its model). A group renamed
        // to "" while that was taken can still be deleted.
        if (group == null) {
            requireDeploymentGroupName(groupName);
            return List.of();
        }
        AgentGroupScope scope = new AgentGroupScope(regionResolver.getAccountId(), region, group.getDeploymentGroupId());
        synchronized (agentGroupLocks.lockFor(scope)) {
            synchronized (groupStore) {
                String groupArn = deploymentGroupArn(region, appName, groupName);
                Map<String, String> previousTags = copyGroupTags(groupArn);
                SuccessfulAgentRevision previousRevision = successfulAgentRevisions.get(scope.historyKey());
                if (!groupStore.remove(groupName, group)) {
                    if (!groupStore.containsKey(groupName)) {
                        return List.of();
                    }
                    throw deploymentGroupNotFound(groupName);
                }
                try {
                    persistRegion(deploymentGroups, region);
                    successfulAgentRevisions.remove(scope.historyKey());
                    tags.remove(groupArn);
                } catch (RuntimeException failure) {
                    groupStore.put(groupName, group);
                    compensateGroupWrite(region, failure);
                    compensateGroupChange(failure,
                            () -> restoreEntry(successfulAgentRevisions, scope.historyKey(), previousRevision));
                    compensateGroupChange(failure, () -> restoreEntry(tags, groupArn, previousTags));
                    throw failure;
                }
                return launchHooks == null ? List.of() : launchHooks.delete(region, group);
            }
        }
    }

    private void forgetAgentHistory(String region, String groupId) {
        AgentGroupScope scope = new AgentGroupScope(regionResolver.getAccountId(), region, groupId);
        synchronized (agentGroupLocks.lockFor(scope)) {
            successfulAgentRevisions.remove(scope.historyKey());
        }
    }

    record AutoScalingGroupReference(String account, String region, String application, String groupId) {}
    record AutoScalingLaunchView(DeploymentGroup group, SuccessfulAgentRevision revision, String foregroundDeployment) {}
    record AutomaticDeployment(String deploymentId, String sourceDeploymentId) {}

    List<AutoScalingGroupReference> autoScalingDeploymentGroups() {
        if (deploymentGroupsStore == null) {
            return List.of();
        }
        List<AutoScalingGroupReference> references = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<Map<String, Map<String, DeploymentGroup>>> entry
                : deploymentGroupsStore.scanAllAccountEntries(region -> true)) {
            entry.value().forEach((application, groups) -> groups.values().stream()
                    .filter(group -> !CodeDeployLaunchHooks.groupNames(group).isEmpty())
                    .forEach(group -> references.add(new AutoScalingGroupReference(
                            entry.accountId(), entry.key(), application, group.getDeploymentGroupId()))));
        }
        return List.copyOf(references);
    }

    AutoScalingLaunchView autoScalingLaunchView(AutoScalingGroupReference reference) {
        AgentGroupScope scope = autoScalingScope(reference);
        synchronized (agentGroupLocks.lockFor(scope)) {
            DeploymentGroup group = findAgentGroup(scope);
            return group == null ? null : new AutoScalingLaunchView(
                    mapper.convertValue(group, DeploymentGroup.class),
                    successfulAgentRevisions.get(scope.historyKey()), activeAgentDeployments.get(scope));
        }
    }

    AutomaticDeployment startAutomaticDeployment(AutoScalingGroupReference reference, String scalingGroup,
                                                  String instanceId, boolean followup) {
        AgentGroupScope scope = autoScalingScope(reference);
        synchronized (agentGroupLocks.lockFor(scope)) {
            DeploymentGroup group = findAgentGroup(scope);
            if (group == null || !CodeDeployLaunchHooks.groupNames(group).contains(scalingGroup)) {
                return null;
            }
            SuccessfulAgentRevision revision = successfulAgentRevisions.get(scope.historyKey());
            if (revision == null || (followup && activeAgentDeployments.containsKey(scope))) {
                return null;
            }
            String id = createServerDeployment(reference.region(), group.getApplicationName(),
                    group.getDeploymentGroupName(), group, revision.configName(), revision.revision(),
                    (followup ? "Update outdated Auto Scaling instance " : "Auto Scaling launch of ") + instanceId,
                    revision.fileExistsBehavior(), Map.of("enabled", false, "events", List.of()), null,
                    new AutomaticTarget(instanceId, followup));
            return new AutomaticDeployment(id, revision.deploymentId());
        }
    }

    private AgentGroupScope autoScalingScope(AutoScalingGroupReference reference) {
        if (!reference.account().equals(regionResolver.getAccountId())) {
            throw new IllegalStateException("Auto Scaling deployment must run in its owning account");
        }
        return new AgentGroupScope(reference.account(), reference.region(), reference.groupId());
    }

    /** By its id alone: the application can have been renamed since the caller read its name. */
    private DeploymentGroup findAgentGroup(AgentGroupScope scope) {
        return deploymentGroupsFor(scope.region()).values().stream().flatMap(groups -> groups.values().stream())
                .filter(group -> scope.groupId().equals(group.getDeploymentGroupId())).findFirst().orElse(null);
    }

    public List<String> listDeploymentGroups(String region, String appName) {
        getApplication(region, appName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.get(appName);
        return groupStore != null ? new ArrayList<>(groupStore.keySet()) : List.of();
    }

    public List<DeploymentGroup> batchGetDeploymentGroups(String region, String appName, List<String> names) {
        getApplication(region, appName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.get(appName);
        if (groupStore == null) {
            return List.of();
        }
        return names.stream()
                .map(groupStore::get)
                .filter(g -> g != null)
                .collect(Collectors.toList());
    }

    // ---- Deployment Configs ----

    private static void requireDeploymentConfigName(String name) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("DeploymentConfigNameRequiredException", "Deployment Config name is missing", 400);
        }
    }

    public synchronized DeploymentConfig createDeploymentConfig(String region, String name,
                                                                Map<String, Object> minimumHealthyHosts,
                                                                String computePlatform,
                                                                Map<String, Object> trafficRoutingConfig,
                                                                Map<String, Object> zonalConfig) {
        requireDeploymentConfigName(name);
        Map<String, DeploymentConfig> store = deploymentConfigsFor(region);
        if (store.containsKey(name)) {
            throw new AwsException("DeploymentConfigAlreadyExistsException",
                    name + " already exists.", 400);
        }
        if (name.startsWith("CodeDeployDefault.")) {
            throw new AwsException("InvalidDeploymentConfigNameException",
                    "Cannot create a deployment configuration starting with 'CodeDeployDefault.'", 400);
        }
        if (trafficRoutingConfig != null) {
            validateTrafficStep(trafficRoutingConfig.get("timeBasedCanary"), "canaryPercentage", "canaryInterval");
            validateTrafficStep(trafficRoutingConfig.get("timeBasedLinear"), "linearPercentage", "linearInterval");
        }
        DeploymentConfig cfg = new DeploymentConfig();
        cfg.setDeploymentConfigId(UUID.randomUUID().toString());
        cfg.setDeploymentConfigName(name);
        cfg.setMinimumHealthyHosts(minimumHealthyHosts);
        cfg.setCreateTime(EpochSeconds.fromInstant(clock.instant()));
        cfg.setComputePlatform(computePlatform != null ? computePlatform : "Server");
        cfg.setTrafficRoutingConfig(trafficRoutingConfig);
        cfg.setZonalConfig(zonalConfig);
        store.put(name, cfg);
        persistRegion(deploymentConfigs, region);
        return cfg;
    }

    private static void validateTrafficStep(Object step, String percentageField, String intervalField) {
        if (step == null) {
            return;
        }
        if (!(step instanceof Map<?, ?> fields)) {
            throw invalidTrafficRouting("A traffic shift must be an object");
        }
        Object percentage = fields.get(percentageField);
        if (percentage != null && (!(percentage instanceof Integer value) || value < 1 || value > 99)) {
            throw invalidTrafficRouting(percentageField + " must be between 1 and 99");
        }
        Object interval = fields.get(intervalField);
        if (interval != null && (!(interval instanceof Integer value) || value < 0)) {
            throw invalidTrafficRouting(intervalField + " must be a nonnegative integer");
        }
    }

    private static AwsException applicationNotFound(String name) {
        return new AwsException("ApplicationDoesNotExistException",
                "No application found for name: " + name, 400);
    }

    private static AwsException deploymentGroupNotFound(String name) {
        return new AwsException("DeploymentGroupDoesNotExistException",
                "No Deployment Group found for name: " + name, 400);
    }

    private static AwsException deploymentGroupAlreadyExists(String name) {
        return new AwsException("DeploymentGroupAlreadyExistsException",
                "An Deployment Group with the name " + name + " already exists for this application.", 400);
    }

    private static AwsException deploymentNotFound(String id) {
        return new AwsException("DeploymentDoesNotExistException",
                "The deployment " + id + " could not be found", 400);
    }

    private static AwsException instanceNameMissing() {
        return new AwsException("InstanceNameRequiredException", "Instance name is missing", 400);
    }

    private static AwsException invalidTrafficRouting(String message) {
        return new AwsException("InvalidTrafficRoutingConfigurationException", message, 400);
    }

    public DeploymentConfig getDeploymentConfig(String region, String name) {
        requireDeploymentConfigName(name);
        DeploymentConfig cfg = deploymentConfigsFor(region).get(name);
        if (cfg == null) {
            throw new AwsException("DeploymentConfigDoesNotExistException",
                    "No deployment configuration found for name: " + name, 400);
        }
        return cfg;
    }

    public synchronized void deleteDeploymentConfig(String region, String name) {
        // A configuration created as "" while that was taken can still be deleted.
        if (name == null || !deploymentConfigsFor(region).containsKey(name)) {
            requireDeploymentConfigName(name);
        }
        if (name.startsWith("CodeDeployDefault.")) {
            throw new AwsException("InvalidOperationException",
                    "Can not delete a predefined deployment configuration", 400);
        }
        // AWS: DeleteDeploymentConfig on an unknown name succeeds (no not-found error in its model).
        if (deploymentConfigsFor(region).remove(name) != null) {
            persistRegion(deploymentConfigs, region);
        }
    }

    public List<String> listDeploymentConfigs(String region) {
        return new ArrayList<>(deploymentConfigsFor(region).keySet());
    }

    // ---- Application revisions ----

    private Map<String, ApplicationRevision> revisionsOf(String region, String appName) {
        return appName == null ? Map.of() : revisions.getOrDefault(region, Map.of()).getOrDefault(appName, Map.of());
    }

    private void putRevisions(String region, String appName, Map<String, ApplicationRevision> registered) {
        Map<String, Map<String, ApplicationRevision>> updated = new HashMap<>(revisions.getOrDefault(region, Map.of()));
        if (registered.isEmpty()) {
            updated.remove(appName);
        } else {
            updated.put(appName, registered);
        }
        revisions.put(region, updated);
    }

    private void putRevision(String region, String appName, String key, ApplicationRevision revision) {
        Map<String, ApplicationRevision> updated = new LinkedHashMap<>(revisionsOf(region, appName));
        updated.put(key, revision);
        putRevisions(region, appName, updated);
    }

    private static AwsException revisionRequired() {
        return new AwsException("RevisionRequiredException", "The revision ID was not specified.", 400);
    }

    private static String requireRevisionKey(Map<String, Object> location) {
        if (location == null) {
            throw revisionRequired();
        }
        return RevisionLocations.key(location).orElseThrow(() -> new AwsException("InvalidRevisionException",
                "The revision was specified in an invalid format.", 400));
    }

    /** Registering a revision again replaces its description and keeps the times it was registered and used at. */
    public synchronized void registerApplicationRevision(String region, String appName, String description,
                                                         Map<String, Object> location) {
        getApplication(region, appName);
        String key = requireRevisionKey(location);
        ApplicationRevision known = revisionsOf(region, appName).get(key);
        putRevision(region, appName, key, known == null
                ? new ApplicationRevision(RevisionLocations.withHash(location), description,
                        EpochSeconds.fromInstant(clock.instant()), null, null)
                : new ApplicationRevision(known.location(), description, known.registerTime(),
                        known.firstUsedTime(), known.lastUsedTime()));
    }

    /**
     * A deployment registers the revision it uses, and makes it the target revision of its deployment group. Both go
     * by the application and the group themselves, which can have been renamed or deleted since the deployment started.
     */
    private synchronized void recordDeployedRevision(String region, Application app, String groupId,
                                                     Map<String, Object> location, String deploymentId) {
        Optional<String> key = RevisionLocations.key(location);
        String appName = app.getApplicationName();
        if (key.isEmpty() || applicationsFor(region).get(appName) != app) {
            return;
        }
        double now = EpochSeconds.fromInstant(clock.instant());
        ApplicationRevision known = revisionsOf(region, appName).get(key.get());
        ApplicationRevision used = (known != null ? known : new ApplicationRevision(
                RevisionLocations.withHash(location),
                "Application revision registered by Deployment ID: " + deploymentId, now, null, null)).usedAt(now);
        putRevision(region, appName, key.get(), used);
        deploymentGroupsFor(region).getOrDefault(appName, Map.of()).values().stream()
                .filter(group -> groupId.equals(group.getDeploymentGroupId()))
                .findFirst()
                .ifPresent(group -> {
                    group.setTargetRevision(used.location());
                    persistRegion(deploymentGroups, region);
                });
    }

    public ApplicationRevision getApplicationRevision(String region, String appName, Map<String, Object> location) {
        getApplication(region, appName);
        ApplicationRevision revision = revisionsOf(region, appName).get(requireRevisionKey(location));
        if (revision == null) {
            throw new AwsException("RevisionDoesNotExistException",
                    "The named revision does not exist with the user or AWS account.", 400);
        }
        return revision;
    }

    /** The registered revisions among the locations; one that is not registered is left out. */
    public List<ApplicationRevision> batchGetApplicationRevisions(String region, String appName,
                                                                  List<Map<String, Object>> locations) {
        getApplication(region, appName);
        if (locations.isEmpty()) {
            throw revisionRequired();
        }
        if (locations.size() > MAX_BATCH_REVISIONS) {
            throw new AwsException("BatchLimitExceededException",
                    "The maximum number of revisions allowed for this request (" + MAX_BATCH_REVISIONS
                            + ") was exceeded.", 400);
        }
        Map<String, ApplicationRevision> registered = revisionsOf(region, appName);
        List<ApplicationRevision> found = new ArrayList<>();
        for (Map<String, Object> location : locations) {
            ApplicationRevision revision = registered.get(requireRevisionKey(location));
            if (revision != null) {
                found.add(revision);
            }
        }
        return found;
    }

    /** The deployment groups of the application whose target revision is the revision. */
    public List<String> groupsTargeting(String region, String appName, ApplicationRevision revision) {
        String key = RevisionLocations.key(revision.location()).orElseThrow();
        return deploymentGroupsFor(region).getOrDefault(appName, Map.of()).values().stream()
                .filter(group -> RevisionLocations.key(group.getTargetRevision()).filter(key::equals).isPresent())
                .map(DeploymentGroup::getDeploymentGroupName)
                .sorted()
                .toList();
    }

    /** Which revisions a listing returns, and in which order; a null member is one the request leaves out. */
    public record RevisionQuery(String sortBy, String sortOrder, String s3Bucket, String s3KeyPrefix,
                                String deployed) {
    }

    public PaginatedResult<ApplicationRevision> listApplicationRevisions(String region, String appName,
                                                                         RevisionQuery query, String nextToken) {
        getApplication(region, appName);
        requireOneOf(query.sortBy(), Set.of("registerTime", "firstUsedTime", "lastUsedTime"),
                "InvalidSortByException", "The column name to sort by is either not present or was specified in an "
                        + "invalid format.");
        requireOneOf(query.sortOrder(), Set.of("ascending", "descending"), "InvalidSortOrderException",
                "The sort order was specified in an invalid format.");
        requireOneOf(query.deployed(), Set.of("include", "exclude", "ignore"), "InvalidDeployedStateFilterException",
                "The deployed state filter was specified in an invalid format.");
        if (query.s3KeyPrefix() != null && query.s3Bucket() == null) {
            throw new AwsException("BucketNameFilterRequiredException",
                    "A bucket name is required, but was not provided.", 400);
        }
        List<ApplicationRevision> selected = revisionsOf(region, appName).values().stream()
                .filter(revision -> inBucket(revision, query))
                .filter(revision -> hasDeployedState(region, appName, revision, query.deployed()))
                .toList();
        Comparator<String> order = Comparator.naturalOrder();
        return Pagination.paginate(selected, revision -> sortKey(revision, query.sortBy()), 100, nextToken,
                "codedeploy:ListApplicationRevisions:" + regionResolver.getAccountId() + ":" + region + ":" + appName
                        + ":" + query,
                token -> new AwsException("InvalidNextTokenException", "Invalid nextToken.", 400),
                "descending".equals(query.sortOrder()) ? order.reversed() : order);
    }

    private static void requireOneOf(String value, Set<String> allowed, String errorCode, String message) {
        if (value != null && !allowed.contains(value)) {
            throw new AwsException(errorCode, message, 400);
        }
    }

    private static boolean inBucket(ApplicationRevision revision, RevisionQuery query) {
        if (query.s3Bucket() == null) {
            return true;
        }
        Map<String, Object> s3 = RevisionLocations.s3Location(revision.location());
        return query.s3Bucket().equals(s3.get("bucket"))
                && (query.s3KeyPrefix() == null || String.valueOf(s3.get("key")).startsWith(query.s3KeyPrefix()));
    }

    private boolean hasDeployedState(String region, String appName, ApplicationRevision revision, String deployed) {
        if (deployed == null || "ignore".equals(deployed)) {
            return true;
        }
        return "include".equals(deployed) != groupsTargeting(region, appName, revision).isEmpty();
    }

    /** A revision never used sorts before every used one. */
    private static String sortKey(ApplicationRevision revision, String sortBy) {
        Double time = switch (sortBy == null ? "registerTime" : sortBy) {
            case "firstUsedTime" -> revision.firstUsedTime();
            case "lastUsedTime" -> revision.lastUsedTime();
            default -> revision.registerTime();
        };
        return String.format(Locale.ROOT, "%017.3f:%s", time == null ? 0 : time,
                RevisionLocations.key(revision.location()).orElseThrow());
    }

    // ---- GitHub connections ----

    /** Connections to GitHub accounts are made in the CodeDeploy console only, so an account never holds one here. */
    public PaginatedResult<String> listGitHubAccountTokenNames(String region, String nextToken) {
        return page("ListGitHubAccountTokenNames", region, "", List.of(), nextToken);
    }

    public void deleteGitHubAccountToken(String tokenName) {
        if (tokenName == null || tokenName.isEmpty()) {
            throw new AwsException("GitHubAccountTokenNameRequiredException",
                    "The call is missing a required GitHub account connection name.", 400);
        }
        throw new AwsException("GitHubAccountTokenDoesNotExistException",
                "No GitHub account connection exists with the named specified in the call.", 400);
    }

    // ---- Deployments ----

    private Map<String, Deployment> deploymentsFor(String region) {
        return deployments.computeIfAbsent(new RuntimeScope(regionResolver.getAccountId(), region),
                ignored -> new ConcurrentHashMap<>());
    }

    private Map<String, ConcurrentHashMap<String, Map<String, Object>>> deploymentTargetsFor(String region) {
        return deploymentTargets.computeIfAbsent(new RuntimeScope(regionResolver.getAccountId(), region),
                ignored -> new ConcurrentHashMap<>());
    }

    /** Stores a new deployment and then answers for it, so a deployment that cannot be stored is not created. */
    private void admit(String region, Deployment deployment,
                       ConcurrentHashMap<String, Map<String, Object>> targets, String agentGroupId,
                       EcsTraffic ecsTraffic) {
        String deploymentId = deployment.getDeploymentId();
        deploymentStore.put(deploymentId, new StoredDeployment(region, deployment, targets, agentGroupId, ecsTraffic,
                null, null));
        deploymentTargetsFor(region).put(deploymentId, targets);
        deploymentsFor(region).put(deploymentId, deployment);
    }

    /**
     * Writes a deployment's present state back to its store, unless that no longer has it. A write that fails is
     * logged: it must not keep the deployment from going on or from ending.
     */
    private void store(String deploymentId, UnaryOperator<StoredDeployment> change) {
        try {
            deploymentStore.get(deploymentId)
                    .ifPresent(stored -> deploymentStore.put(deploymentId, change.apply(stored)));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not store the state of deployment {0}", deploymentId);
        }
    }

    /**
     * Runs a deployment's state machine on its own virtual thread as the account that created it,
     * in its region, so the Lambda, ECS, EC2 and SSM calls it makes act on that account's resources.
     */
    private void startDeploymentThread(String name, String region, Runnable stateMachine) {
        String accountId = regionResolver.getAccountId();
        Thread.ofVirtual().name(name).start(() -> RequestScopes.runAs(accountId, region, stateMachine));
    }

    private Map<String, OnPremisesInstance> onPremisesFor(String region) {
        return onPremisesInstances.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    public String createDeployment(String region, String appName, String groupName,
                                   String configName, Map<String, Object> revision, String description) {
        return createDeployment(region, appName, groupName, configName, revision, description, "DISALLOW");
    }

    public String createDeployment(String region, String appName, String groupName,
                                   String configName, Map<String, Object> revision, String description,
                                   String fileExistsBehavior) {
        return createDeployment(region, appName, groupName, configName, revision, description,
                fileExistsBehavior, null);
    }

    public String createDeployment(String region, String appName, String groupName,
                                    String configName, Map<String, Object> revision, String description,
                                    String fileExistsBehavior, Map<String, Object> autoRollbackConfiguration) {
        Application app = getApplication(region, appName);
        String groupId = getDeploymentGroup(region, appName, groupName).getDeploymentGroupId();
        String deploymentId = startDeployment(region, appName, groupName, configName, revision, description,
                fileExistsBehavior, autoRollbackConfiguration);
        recordDeployedRevision(region, app, groupId, revision, deploymentId);
        return deploymentId;
    }

    private String startDeployment(String region, String appName, String groupName,
                                   String configName, Map<String, Object> revision, String description,
                                   String fileExistsBehavior, Map<String, Object> autoRollbackConfiguration) {
        Application app = getApplication(region, appName);
        DeploymentGroup group = getDeploymentGroup(region, appName, groupName);
        // Compute platform is authoritative on the Application; the deployment group may also carry it
        String computePlatform = group.getComputePlatform();
        if (computePlatform == null) {
            computePlatform = app.getComputePlatform();
        }
        if (!"DISALLOW".equals(fileExistsBehavior)
                && (!"Server".equals(computePlatform) || revision == null
                    || !"S3".equals(revision.get("revisionType")))) {
            throw new AwsException("InvalidFileExistsBehaviorException",
                    "File behavior overrides require an S3 Server revision", 400);
        }
        if (autoRollbackConfiguration != null && (!"Server".equals(computePlatform) || revision == null
                || !"S3".equals(revision.get("revisionType")))) {
            throw new AwsException("UnsupportedOperationException",
                    "Rollback overrides currently require an S3 Server revision", 400);
        }

        if ("ECS".equals(computePlatform)) {
            return createEcsDeployment(region, appName, groupName, group, configName, revision, description);
        }

        if ("Server".equals(computePlatform)) {
            return createServerDeployment(region, appName, groupName, group, configName, revision, description,
                    fileExistsBehavior, autoRollbackConfiguration, null);
        }
        AppSpecInfo appSpec = parseAppSpec(revision);
        String effectiveConfig = configName != null ? configName : group.getDeploymentConfigName();

        String deploymentId = generateDeploymentId();
        double now = EpochSeconds.fromInstant(clock.instant());

        Deployment deployment = new Deployment();
        deployment.setDeploymentId(deploymentId);
        deployment.setApplicationName(appName);
        deployment.setDeploymentGroupName(groupName);
        deployment.setDeploymentConfigName(effectiveConfig);
        deployment.setStatus("Queued");
        deployment.setRevision(revision);
        deployment.setCreateTime(now);
        deployment.setDescription(description);
        deployment.setCreator("user");
        deployment.setComputePlatform("Lambda");

        // Build initial target map
        String targetId = appSpec.functionName + ":" + appSpec.aliasName;
        String targetArn = AwsArnUtils.Arn.of("lambda", region, regionResolver.getAccountId(), LambdaResourceType.FUNCTION.prefix() + appSpec.functionName + ":" + appSpec.aliasName).toString();
        Map<String, Object> lambdaTargetMap = new ConcurrentHashMap<>();
        lambdaTargetMap.put("deploymentId", deploymentId);
        lambdaTargetMap.put("targetId", targetId);
        lambdaTargetMap.put("targetArn", targetArn);
        lambdaTargetMap.put("status", "Pending");
        lambdaTargetMap.put("lastUpdatedAt", now);
        lambdaTargetMap.put("lifecycleEvents", new CopyOnWriteArrayList<>());

        Map<String, Object> targetMap = new ConcurrentHashMap<>();
        targetMap.put("deploymentTargetType", "LambdaTarget");
        targetMap.put("lambdaTarget", lambdaTargetMap);
        ConcurrentHashMap<String, Map<String, Object>> targets = new ConcurrentHashMap<>();
        targets.put(targetId, targetMap);
        admit(region, deployment, targets, null, null);

        AtomicBoolean stopFlag = new AtomicBoolean(false);
        stopFlags.put(deploymentId, stopFlag);

        GroupRole serviceRole = new GroupRole(group.getServiceRoleArn(),
                deploymentGroupArn(region, appName, groupName));
        startDeploymentThread("codedeploy-" + deploymentId, region,
                () -> runStateMachine(region, deployment, appSpec, lambdaTargetMap, stopFlag,
                        effectiveConfig, serviceRole));

        return deploymentId;
    }

    private static void requireDeploymentId(String deploymentId) {
        if (deploymentId == null || deploymentId.isEmpty()) {
            throw new AwsException("DeploymentIdRequiredException", "DeploymentId is required", 400);
        }
    }

    public Deployment getDeployment(String region, String deploymentId) {
        requireDeploymentId(deploymentId);
        Deployment d = deploymentsFor(region).get(deploymentId);
        if (d == null) {
            throw deploymentNotFound(deploymentId);
        }
        return d;
    }

    /** The ARN of the deployment group the caller's deployment of the id is in; empty for an id it has none of. */
    Optional<String> findDeploymentGroupArn(String region, String deploymentId) {
        return Optional.ofNullable(deploymentsFor(region).get(deploymentId))
                .filter(deployment -> deployment.getDeploymentGroupName() != null)
                .map(deployment -> deploymentGroupArn(region, deployment.getApplicationName(),
                        deployment.getDeploymentGroupName()));
    }

    public List<String> listDeployments(String region, String appName, String groupName, List<String> statuses) {
        return listDeployments(region, appName, groupName, statuses, null, null);
    }

    /** A null {@code createdFrom} or {@code createdTo} leaves that end of the creation time range open. */
    public List<String> listDeployments(String region, String appName, String groupName, List<String> statuses,
                                        Instant createdFrom, Instant createdTo) {
        return deploymentsFor(region).values().stream()
                .filter(d -> appName == null || appName.equals(d.getApplicationName()))
                .filter(d -> groupName == null || groupName.equals(d.getDeploymentGroupName()))
                .filter(d -> statuses == null || statuses.isEmpty() || statuses.contains(d.getStatus()))
                .filter(d -> createdWithin(d, createdFrom, createdTo))
                .map(Deployment::getDeploymentId)
                .collect(Collectors.toList());
    }

    private static boolean createdWithin(Deployment deployment, Instant from, Instant to) {
        if (from == null && to == null) {
            return true;
        }
        if (deployment.getCreateTime() == null) {
            return false;
        }
        double created = deployment.getCreateTime();
        return (from == null || created >= EpochSeconds.fromInstant(from))
                && (to == null || created <= EpochSeconds.fromInstant(to));
    }

    public Map<String, String> stopDeployment(String region, String deploymentId) {
        return stopDeployment(region, deploymentId, false);
    }

    public Map<String, String> stopDeployment(String region, String deploymentId, boolean autoRollbackEnabled) {
        Deployment d = getDeployment(region, deploymentId);
        AgentDeploymentContext agent = agentDeploymentContexts.get(deploymentId);
        if (agent != null) {
            synchronized (agentGroupLocks.lockFor(agent.scope())) {
                if (agentDeploymentContexts.get(deploymentId) == agent) {
                    agent.rollbackRequested().set(autoRollbackEnabled);
                    agent.stop().set(true);
                    return Map.of("status", "Pending", "statusMessage", "Stop request submitted.");
                }
            }
        }
        String status = d.getStatus();
        if ("Succeeded".equals(status) || "Failed".equals(status) || "Stopped".equals(status)) {
            return Map.of("status", "Succeeded", "statusMessage", "Deployment is already in a terminal state.");
        }
        if (autoRollbackEnabled) {
            throw new AwsException("UnsupportedActionForDeploymentTypeException",
                    "Explicit stop rollback currently requires an S3 Server deployment", 400);
        }
        AtomicBoolean flag = stopFlags.get(deploymentId);
        if (flag != null) {
            flag.set(true);
        }
        return Map.of("status", "Pending", "statusMessage", "Stop request submitted.");
    }

    public List<Deployment> batchGetDeployments(String region, List<String> ids) {
        Map<String, Deployment> store = deploymentsFor(region);
        return ids.stream()
                .map(id -> {
                    Deployment d = store.get(id);
                    if (d == null) {
                        throw deploymentNotFound(id);
                    }
                    return d;
                })
                .collect(Collectors.toList());
    }

    public List<String> listDeploymentTargets(String region, String deploymentId) {
        return listDeploymentTargets(region, requireTargetDeployment(region, deploymentId), Map.of());
    }

    Deployment requireTargetDeployment(String region, String deploymentId) {
        if (deploymentId == null || deploymentId.isEmpty()) {
            throw new AwsException("DeploymentIdRequiredException", "At least one deployment ID must be specified.", 400);
        }
        return getDeployment(region, deploymentId);
    }

    /** {@code filters} keeps the targets that match every key, a key matching any of its values. */
    List<String> listDeploymentTargets(String region, Deployment deployment, Map<String, Set<String>> filters) {
        Map<String, Map<String, Object>> targets = deploymentTargetsFor(region).get(deployment.getDeploymentId());
        if (targets == null) {
            targets = Map.of();
        }
        requireValidTargetFilters(deployment, targets.values(), filters);
        return targets.entrySet().stream()
                .filter(target -> matchesTargetFilters(target.getValue(), filters))
                .map(Map.Entry::getKey)
                .toList();
    }

    private static void requireValidTargetFilters(Deployment deployment, Collection<Map<String, Object>> targets,
                                                  Map<String, Set<String>> filters) {
        for (String name : filters.keySet()) {
            if (!TARGET_STATUS_FILTER.equals(name) && !SERVER_INSTANCE_LABEL_FILTER.equals(name)) {
                throw new AwsException("InvalidTargetFilterNameException",
                        name + " is not a valid target filter name.", 400);
            }
        }
        for (String status : filters.getOrDefault(TARGET_STATUS_FILTER, Set.of())) {
            if (!TARGET_STATUSES.contains(status)) {
                throw new AwsException("InvalidInstanceStatusException", "Invalid instance status: " + status, 400);
            }
        }
        Set<String> labels = filters.get(SERVER_INSTANCE_LABEL_FILTER);
        if (labels == null) {
            return;
        }
        if ("Lambda".equals(deployment.getComputePlatform())) {
            throw new AwsException("InvalidDeploymentInstanceTypeException",
                    "Instance type filter is not supported for LAMBDA deployment.", 400);
        }
        if (!Set.of("Blue", "Green").containsAll(labels)) {
            throw new AwsException("InvalidInstanceTypeException",
                    "An invalid instance type was specified for instances in a blue/green deployment. "
                            + "Valid values include \"Blue\" for an original environment and \"Green\" for a replacement "
                            + "environment.", 400);
        }
        if (!labels.isEmpty() && targets.stream().allMatch(target -> targetDetail(target, INSTANCE_LABEL) == null)) {
            throw new AwsException("InvalidDeploymentInstanceTypeException",
                    "An instance type was specified for an in-place deployment. "
                            + "Instance types are supported for blue/green deployments only.", 400);
        }
    }

    private static boolean matchesTargetFilters(Map<String, Object> target, Map<String, Set<String>> filters) {
        return filters.entrySet().stream().allMatch(filter -> {
            String detail = targetDetail(target, TARGET_STATUS_FILTER.equals(filter.getKey()) ? "status" : INSTANCE_LABEL);
            return filter.getValue().isEmpty() || detail != null && filter.getValue().contains(detail);
        });
    }

    /** A member of the target's Lambda, ECS or instance body, which the wrapper's type names. */
    private static String targetDetail(Map<String, Object> target, String member) {
        String body = switch (String.valueOf(target.get("deploymentTargetType"))) {
            case "LambdaTarget" -> "lambdaTarget";
            case "ECSTarget" -> "ecsTarget";
            default -> "instanceTarget";
        };
        return target.get(body) instanceof Map<?, ?> detail && detail.get(member) instanceof String value ? value : null;
    }

    public List<Map<String, Object>> batchGetDeploymentTargets(String region, String deploymentId, List<String> targetIds) {
        getDeployment(region, deploymentId);
        Map<String, Map<String, Object>> targets = deploymentTargetsFor(region).get(deploymentId);
        if (targets == null) {
            return List.of();
        }
        if (targetIds.isEmpty()) {
            return new ArrayList<>(targets.values());
        }
        return targetIds.stream()
                .map(targets::get)
                .filter(t -> t != null)
                .collect(Collectors.toList());
    }

    public Map<String, Object> getDeploymentTarget(String region, String deploymentId, String targetId) {
        requireTargetDeployment(region, deploymentId);
        if (targetId == null || targetId.isEmpty()) {
            throw new AwsException("DeploymentTargetIdRequiredException", "A deployment target ID was not provided.", 400);
        }
        Map<String, Map<String, Object>> targets = deploymentTargetsFor(region).get(deploymentId);
        Map<String, Object> target = targets == null ? null : targets.get(targetId);
        if (target == null) {
            throw new AwsException("DeploymentTargetDoesNotExistException",
                    "The provided target ID does not belong to the attempted deployment.", 400);
        }
        return target;
    }

    public String putLifecycleEventHookExecutionStatus(String deploymentId, String executionId, String status) {
        requireDeploymentId(deploymentId);
        if (executionId == null || executionId.isEmpty()) {
            throw new AwsException("InvalidLifecycleEventHookExecutionIdException",
                    "The lifecycleEventHookExecutionId is invalid", 400);
        }
        CompletableFuture<String> future = hookFutures.get(executionId);
        if (future != null && !future.isDone()) {
            future.complete(status);
        }
        return executionId;
    }

    // ---- Deployment state machine ----

    // ---- On-Premises Instances ----

    public OnPremisesInstance registerOnPremisesInstance(String region, String instanceName,
                                                          String iamSessionArn, String iamUserArn) {
        requireValidOnPremisesName(instanceName);
        Map<String, OnPremisesInstance> store = onPremisesFor(region);
        OnPremisesInstance inst = new OnPremisesInstance();
        inst.setInstanceName(instanceName);
        inst.setInstanceArn(AwsArnUtils.Arn.of("codedeploy", region, regionResolver.getAccountId(),
                CodeDeployResourceType.INSTANCE.resource(instanceName + "_" + UUID.randomUUID())).toString());
        inst.setIamSessionArn(iamSessionArn);
        inst.setIamUserArn(iamUserArn);
        inst.setRegisterTime(EpochSeconds.fromInstant(clock.instant()));
        inst.setRegistrationStatus("Registered");
        // AWS refuses a second registration of a live name, so the first record keeps its ARN and tags.
        if (store.putIfAbsent(instanceName, inst) != null) {
            throw new AwsException("InstanceNameAlreadyRegisteredException",
                    "The on-premises instance name is already registered: " + instanceName, 400);
        }
        persistRegion(onPremisesInstances, region);
        return inst;
    }

    private static void requireValidOnPremisesName(String instanceName) {
        if (instanceName == null || instanceName.isBlank()) {
            throw instanceNameMissing();
        }
        if (!APPLICATION_NAME.matcher(instanceName).matches()) {
            throw new AwsException("InvalidInstanceNameException", "Instance name contains invalid characters.", 400);
        }
        if (instanceName.regionMatches(true, 0, "i-", 0, 2)) {
            throw new AwsException("InvalidInstanceNameException", "Host name cannot start with \"i-\"", 400);
        }
    }

    public void deregisterOnPremisesInstance(String region, String instanceName) {
        requireValidOnPremisesName(instanceName);
        // AWS purges the record on deregister: Get raises InstanceNotRegisteredException, neither status
        // filter lists it, and re-registering mints a new instanceArn with no tags; repeating the call
        // on a gone instance succeeds. Evidence:
        // https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/codedeploy/check_on_premises_instance_deregister_reflects_in_status_filters.py and
        // https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/codedeploy/check_deregister_onprem_instance_missing_name_rejected.py.
        if (onPremisesFor(region).remove(instanceName) != null) {
            persistRegion(onPremisesInstances, region);
        }
    }

    public OnPremisesInstance getOnPremisesInstance(String region, String instanceName) {
        requireValidOnPremisesName(instanceName);
        return requireOnPremisesInstance(region, instanceName);
    }

    public List<OnPremisesInstance> batchGetOnPremisesInstances(String region, List<String> names) {
        // AWS omits unknown names: BatchGetOnPremisesInstances models no not-found error.
        if (names.isEmpty()) {
            throw instanceNameMissing();
        }
        if (names.size() > 100) {
            throw new AwsException("BatchLimitExceededException", "BatchGet size limit is 100", 400);
        }
        names.forEach(CodeDeployService::requireValidOnPremisesName);
        Map<String, OnPremisesInstance> store = onPremisesFor(region);
        return names.stream().map(store::get).filter(i -> i != null).collect(Collectors.toList());
    }

    public List<String> listOnPremisesInstances(String region, String registrationStatus,
                                                 List<Map<String, String>> tagFilters) {
        return onPremisesFor(region).values().stream()
                .filter(i -> registrationStatus == null || registrationStatus.equals(i.getRegistrationStatus()))
                .filter(i -> tagFilters == null || tagFilters.isEmpty()
                        || matchesTagFilters(i.getTags(), tagFilters, TagFilterMatchMode.ALL))
                .map(OnPremisesInstance::getInstanceName)
                .collect(Collectors.toList());
    }

    public void addTagsToOnPremisesInstances(String region, List<String> instanceNames, List<Map<String, String>> newTags) {
        for (OnPremisesInstance inst : requireRegistered(region, instanceNames)) {
            for (Map<String, String> t : newTags) {
                inst.getTags().removeIf(e -> e.get("Key").equals(t.get("Key")));
                inst.getTags().add(t);
            }
        }
        persistRegion(onPremisesInstances, region);
    }

    public void removeTagsFromOnPremisesInstances(String region, List<String> instanceNames, List<Map<String, String>> tagsToRemove) {
        for (OnPremisesInstance inst : requireRegistered(region, instanceNames)) {
            for (Map<String, String> t : tagsToRemove) {
                inst.getTags().removeIf(e -> e.get("Key").equals(t.get("Key")));
            }
        }
        persistRegion(onPremisesInstances, region);
    }

    /** AddTags/RemoveTags check every name before touching any, and word the refusal "Host X is not registered". */
    private List<OnPremisesInstance> requireRegistered(String region, List<String> instanceNames) {
        if (instanceNames.isEmpty()) {
            throw instanceNameMissing();
        }
        instanceNames.forEach(CodeDeployService::requireValidOnPremisesName);
        // One lookup per name, so a concurrent deregister cannot remove a record between check and use.
        List<OnPremisesInstance> found = new ArrayList<>();
        for (String name : instanceNames) {
            OnPremisesInstance inst = onPremisesFor(region).get(name);
            if (inst == null) {
                throw new AwsException("InstanceNotRegisteredException", "Host " + name + " is not registered", 400);
            }
            found.add(inst);
        }
        return found;
    }

    private OnPremisesInstance requireOnPremisesInstance(String region, String instanceName) {
        OnPremisesInstance inst = onPremisesFor(region).get(instanceName);
        if (inst == null) {
            throw new AwsException("InstanceNotRegisteredException",
                    "The requested host does not exist. Host: " + instanceName, 400);
        }
        return inst;
    }

    // ---- Server Platform Deployment ----

    private String createServerDeployment(String region, String appName, String groupName,
                                          DeploymentGroup group, String configName,
                                          Map<String, Object> revision, String description,
                                          String fileExistsBehavior, Map<String, Object> rollbackOverride,
                                          String rollbackTrigger) {
        return createServerDeployment(region, appName, groupName, group, configName, revision, description,
                fileExistsBehavior, rollbackOverride, rollbackTrigger, null);
    }

    private String createServerDeployment(String region, String appName, String groupName,
                                          DeploymentGroup group, String configName,
                                          Map<String, Object> revision, String description,
                                          String fileExistsBehavior, Map<String, Object> rollbackOverride,
                                          String rollbackTrigger, AutomaticTarget automatic) {
        String effectiveConfig = configName != null ? configName : group.getDeploymentConfigName();
        boolean s3Revision = revision != null && "S3".equals(revision.get("revisionType"));
        AgentRollbackPolicy policy = s3Revision ? AgentRollbackPolicy.from(rollbackOverride == null
                ? group.getAutoRollbackConfiguration() : rollbackOverride) : null;
        CodeDeployAgentDeployment.Prepared prepared = !s3Revision ? null : automatic == null
                ? agentDeployment.prepare(region, group, effectiveConfig, revision, fileExistsBehavior)
                : agentDeployment.prepareAutomatic(region, group, effectiveConfig, revision,
                        fileExistsBehavior, automatic.instanceId());
        ServerAppSpecInfo appSpec = s3Revision ? null : parseServerAppSpec(revision);

        String deploymentId = generateDeploymentId();
        double now = EpochSeconds.fromInstant(clock.instant());

        Deployment deployment = new Deployment();
        deployment.setDeploymentId(deploymentId);
        deployment.setApplicationName(appName);
        deployment.setDeploymentGroupName(groupName);
        deployment.setDeploymentConfigName(prepared == null ? effectiveConfig : prepared.config());
        deployment.setStatus("Queued");
        deployment.setRevision(s3Revision ? captureAgentRevision(revision) : revision);
        deployment.setCreateTime(now);
        deployment.setDescription(description);
        deployment.setCreator(automatic != null ? automatic.followup() ? LAUNCH_FOLLOWUP_CREATOR : LAUNCH_CREATOR
                : rollbackTrigger == null ? "user" : ROLLBACK_CREATOR);
        deployment.setComputePlatform("Server");
        if (s3Revision) {
            deployment.setFileExistsBehavior(fileExistsBehavior);
            deployment.setAutoRollbackConfiguration(policy.configuration());
            if (rollbackTrigger != null) {
                deployment.setRollbackInfo(Map.of("rollbackTriggeringDeploymentId", rollbackTrigger,
                        "rollbackDeploymentId", deploymentId,
                        "rollbackMessage", "Redeploying the last successful revision"));
            }
        }
        AtomicBoolean stopFlag = new AtomicBoolean(false);
        AgentDeploymentContext agent = prepared == null ? null : admitAgentDeployment(
                prepared, deployment, policy, rollbackTrigger != null, stopFlag,
                automatic != null, automatic == null || automatic.followup());
        try {
            // Resolve target instances
            List<String> instanceIds = prepared == null ? resolveServerTargets(region, group) : prepared.instanceIds();
            String agentGroupId = prepared == null ? null : prepared.groupId();
            if (instanceIds.isEmpty()) {
                admit(region, deployment, new ConcurrentHashMap<>(), agentGroupId, null);
                CodeDeployAgentDeployment.Outcome outcome = new CodeDeployAgentDeployment.Outcome(
                        "Failed", "NoInstancesReachable", "No instances found for deployment group");
                if (agent == null) {
                    end(deployment, outcome);
                } else {
                    completeAgentDeployment(deployment, agent, outcome);
                }
                return deploymentId;
            }

            ConcurrentHashMap<String, Map<String, Object>> allTargets = new ConcurrentHashMap<>();
            List<Map<String, Object>> instanceTargetMaps = new ArrayList<>();
            for (String instanceId : instanceIds) {
                Map<String, Object> instanceTargetMap = new ConcurrentHashMap<>();
                instanceTargetMap.put("deploymentId", deploymentId);
                instanceTargetMap.put("targetId", instanceId);
                instanceTargetMap.put("targetArn", prepared == null ? instanceId : prepared.hosts().get(instanceId));
                instanceTargetMap.put("status", "Pending");
                instanceTargetMap.put("lastUpdatedAt", now);
                instanceTargetMap.put("lifecycleEvents", new CopyOnWriteArrayList<>());

                Map<String, Object> targetWrapper = new ConcurrentHashMap<>();
                targetWrapper.put("deploymentTargetType", "InstanceTarget");
                targetWrapper.put("instanceTarget", instanceTargetMap);
                allTargets.put(instanceId, targetWrapper);
                instanceTargetMaps.add(instanceTargetMap);
            }
            CodeDeployAgentCommands.Session session = prepared == null ? null : agentDeployment.open(prepared, deployment);
            try {
                admit(region, deployment, allTargets, agentGroupId, null);
            } catch (RuntimeException failure) {
                if (session != null) {
                    agentDeployment.close(session);
                }
                throw failure;
            }

            stopFlags.put(deploymentId, stopFlag);

            startDeploymentThread("codedeploy-server-" + deploymentId, region,
                    () -> {
                        try {
                            if (prepared != null) {
                                // An instance that is just launching gets its revision without holding up its group.
                                Supplier<Runnable> suspension = automatic != null || launchHooks == null
                                        ? () -> () -> { } : () -> {
                                            store(deploymentId, UnaryOperator.identity());
                                            return launchHooks.suspendProcesses(region, group);
                                        };
                                agentDeployment.run(prepared, session, deployment, instanceTargetMaps, stopFlag, suspension,
                                        outcome -> RequestScopes.runAs(prepared.account(), prepared.region(),
                                                () -> completeAgentDeployment(deployment, agent, outcome)));
                            } else {
                                runServerStateMachine(region, deployment, appSpec, instanceIds, instanceTargetMaps, stopFlag);
                            }
                        } finally {
                            stopFlags.remove(deploymentId);
                        }
                    });
            return deploymentId;
        } catch (RuntimeException | Error failure) {
            if (agent != null) {
                synchronized (agentGroupLocks.lockFor(agent.scope())) {
                    agentDeploymentContexts.remove(deploymentId, agent);
                    activeAgentDeployments.remove(agent.scope(), deploymentId);
                }
            }
            throw failure;
        }
    }

    private Map<String, Object> captureAgentRevision(Map<String, Object> revision) {
        JsonNode source = mapper.valueToTree(revision).path("s3Location");
        Map<String, Object> location = new LinkedHashMap<>();
        for (String key : List.of("bucket", "key", "bundleType", "version", "eTag")) {
            if (source.hasNonNull(key)) {
                location.put(key, source.path(key).asText());
            }
        }
        return Map.of("revisionType", "S3", "s3Location", Map.copyOf(location));
    }

    private AgentDeploymentContext admitAgentDeployment(CodeDeployAgentDeployment.Prepared prepared,
                                                          Deployment deployment, AgentRollbackPolicy policy,
                                                          boolean rollback, AtomicBoolean stop,
                                                          boolean automatic, boolean reserveGroup) {
        AgentGroupScope scope = new AgentGroupScope(prepared.account(), prepared.region(), prepared.groupId());
        synchronized (agentGroupLocks.lockFor(scope)) {
            if (reserveGroup && activeAgentDeployments.containsKey(scope)) {
                throw new AwsException("DeploymentLimitExceededException",
                        "An S3 agent deployment is already running in this deployment group", 400);
            }
            SuccessfulAgentRevision revision = new SuccessfulAgentRevision(deployment.getDeploymentId(),
                    deployment.getRevision(), prepared.fileExistsBehavior(), prepared.config());
            AgentDeploymentContext context = new AgentDeploymentContext(scope, revision, policy, rollback, stop,
                    new AtomicBoolean(), automatic);
            if (reserveGroup) {
                activeAgentDeployments.put(scope, deployment.getDeploymentId());
            }
            agentDeploymentContexts.put(deployment.getDeploymentId(), context);
            return context;
        }
    }

    /** Called only after all old host and traffic workers have settled. */
    private void completeAgentDeployment(Deployment deployment, AgentDeploymentContext context,
                                          CodeDeployAgentDeployment.Outcome completed) {
        AgentGroupScope scope = context.scope();
        synchronized (agentGroupLocks.lockFor(scope)) {
            if (agentDeploymentContexts.get(deployment.getDeploymentId()) != context) {
                return;
            }
            CodeDeployAgentDeployment.Outcome outcome = context.stop().get()
                    ? new CodeDeployAgentDeployment.Outcome("Stopped", null, null) : completed;
            DeploymentGroup currentGroup = findAgentGroup(scope);
            boolean rollback = !context.automatic() && (("Stopped".equals(outcome.status()) && context.rollbackRequested().get())
                    || (!context.rollback() && "Failed".equals(outcome.status()) && context.policy().enabled()
                        && context.policy().events().contains("DEPLOYMENT_FAILURE")));
            try {
                if (!context.automatic() && "Succeeded".equals(outcome.status()) && currentGroup != null) {
                    successfulAgentRevisions.put(scope.historyKey(), context.revision());
                }
                // Keep the group monitor across the handoff; no user deployment can interleave.
                activeAgentDeployments.remove(scope, deployment.getDeploymentId());
                if (rollback) {
                    startAgentRollback(deployment, context, currentGroup);
                }
            } catch (RuntimeException failure) {
                LOG.warnv("Deployment {0} rollback bookkeeping failed: {1}",
                        deployment.getDeploymentId(), failure.getMessage());
                deployment.setRollbackInfo(Map.of("rollbackMessage", "Rollback could not be started: "
                        + failure.getMessage()));
            } finally {
                activeAgentDeployments.remove(scope, deployment.getDeploymentId());
                agentDeploymentContexts.remove(deployment.getDeploymentId(), context);
                end(deployment, outcome);
            }
        }
    }

    private void startAgentRollback(Deployment deployment, AgentDeploymentContext context, DeploymentGroup group) {
        SuccessfulAgentRevision previous = successfulAgentRevisions.get(context.scope().historyKey());
        if (group == null || previous == null) {
            deployment.setRollbackInfo(Map.of("rollbackMessage", group == null
                    ? "The original deployment group no longer exists"
                    : "No successful S3 agent deployment is available for rollback"));
            return;
        }
        String rollback = createServerDeployment(context.scope().region(), group.getApplicationName(),
                group.getDeploymentGroupName(), group, previous.configName(), previous.revision(),
                "Rollback of " + deployment.getDeploymentId(), previous.fileExistsBehavior(),
                Map.of("enabled", false, "events", List.of()), deployment.getDeploymentId());
        deployment.setRollbackInfo(Map.of("rollbackDeploymentId", rollback,
                "rollbackTriggeringDeploymentId", deployment.getDeploymentId(),
                "rollbackMessage", "Redeploying successful deployment " + previous.deploymentId()));
    }

    private void runServerStateMachine(String region, Deployment deployment,
                                       ServerAppSpecInfo appSpec, List<String> instanceIds,
                                       List<Map<String, Object>> instanceTargetMaps,
                                       AtomicBoolean stopFlag) {
        String deploymentId = deployment.getDeploymentId();
        try {
            deployment.setStatus("InProgress");
            deployment.setStartTime(EpochSeconds.fromInstant(clock.instant()));
            instanceTargetMaps.forEach(m -> updateTargetStatus(m, "InProgress"));

            boolean anyFailed = false;
            for (int i = 0; i < instanceIds.size(); i++) {
                if (stopFlag.get()) {
                    instanceTargetMaps.forEach(m -> updateTargetStatus(m, "Skipped"));
                    end(deployment, "Stopped", null, null);
                    return;
                }
                String instanceId = instanceIds.get(i);
                Map<String, Object> targetMap = instanceTargetMaps.get(i);
                boolean ok = runInstanceDeployment(region, deployment, appSpec, instanceId, targetMap, stopFlag);
                if (!ok) {
                    anyFailed = true;
                }
            }

            if (anyFailed) {
                end(deployment, "Failed", "HEALTH_CONSTRAINTS",
                        "The overall deployment failed because too many individual instances failed "
                                + "deployment, too few healthy instances are available for deployment, or some "
                                + "instances in your deployment group are experiencing problems.");
            } else {
                end(deployment, "Succeeded", null, null);
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            instanceTargetMaps.forEach(m -> updateTargetStatus(m, "Skipped"));
            end(deployment, "Stopped", null, null);
        } catch (Exception e) {
            LOG.warnv("Server deployment {0} failed: {1}", deploymentId, e.getMessage());
            instanceTargetMaps.forEach(m -> updateTargetStatus(m, "Failed"));
            end(deployment, "Failed", "DeploymentFailed", e.getMessage() != null ? e.getMessage() : "Unknown error");
        } finally {
            stopFlags.remove(deploymentId);
        }
    }

    private boolean runInstanceDeployment(String region, Deployment deployment,
                                           ServerAppSpecInfo appSpec, String instanceId,
                                           Map<String, Object> targetMap,
                                           AtomicBoolean stopFlag) throws InterruptedException {
        List<String> lifecycleOrder = List.of(
                "ApplicationStop", "DownloadBundle", "BeforeInstall",
                "Install", "AfterInstall", "ApplicationStart", "ValidateService");

        for (String eventName : lifecycleOrder) {
            if (stopFlag.get()) {
                updateTargetStatus(targetMap, "Skipped");
                return false;
            }

            List<Map<String, Object>> hookSteps = appSpec.hooks != null
                    ? appSpec.hooks.get(eventName) : null;

            Map<String, Object> event = addLifecycleEvent(targetMap, eventName);

            // DownloadBundle and Install are infrastructure steps — always succeed
            if ("DownloadBundle".equals(eventName) || "Install".equals(eventName)) {
                finishLifecycleEvent(event, "Succeeded");
                continue;
            }

            if (hookSteps == null || hookSteps.isEmpty()) {
                finishLifecycleEvent(event, "Skipped");
                continue;
            }

            boolean stepOk = executeHookStepsOnInstance(region, instanceId, hookSteps, event);
            if (!stepOk) {
                updateTargetStatus(targetMap, "Failed");
                return false;
            }
        }

        updateTargetStatus(targetMap, "Succeeded");
        return true;
    }

    private boolean executeHookStepsOnInstance(String region, String instanceId,
                                               List<Map<String, Object>> hookSteps,
                                               Map<String, Object> event) throws InterruptedException {
        for (Map<String, Object> step : hookSteps) {
            String location = (String) step.get("location");
            int timeout = toInt(step.get("timeout"), 3600);
            String runas = (String) step.getOrDefault("runas", "root");

            if (location == null) {
                continue;
            }

            // Check if instance is registered with SSM
            boolean hasSsm = ssmCommandService.isInstanceRegistered(instanceId, region);
            if (!hasSsm) {
                LOG.warnv("Instance {0} is not registered with SSM; cannot run hook script {1}",
                        instanceId, location);
                finishLifecycleEvent(event, "Failed", "UnknownError",
                        "CodeDeploy agent was not able to receive the lifecycle event. Check the CodeDeploy agent "
                                + "logs on your host and make sure the agent is running and can connect to the CodeDeploy server.");
                return false;
            }

            try {
                String script = "sh " + location;
                if (!"root".equals(runas)) {
                    script = "sudo -u " + runas + " sh " + location;
                }
                String commandId = ssmCommandService.sendCommandToInstance(
                        instanceId, "AWS-RunShellScript", Map.of("commands", List.of(script)),
                        timeout, region);

                long started = timer.nanoTime();
                long timeoutNanos = TimeUnit.SECONDS.toNanos(timeout);
                String invocationStatus = "InProgress";
                while (timer.nanoTime() - started < timeoutNanos && "InProgress".equals(invocationStatus)) {
                    timer.sleepNanos(SSM_POLL_INTERVAL.toNanos());
                    invocationStatus = ssmCommandService.getCommandInvocationStatus(commandId, instanceId, region);
                }

                if ("InProgress".equals(invocationStatus)) {
                    LOG.warnv("Hook script {0} on instance {1} did not finish within {2}s",
                            location, instanceId, timeout);
                    finishLifecycleEvent(event, "Failed", "ScriptTimedOut",
                            "Script at specified location: " + location + " failed to complete in " + timeout + " seconds");
                    return false;
                }
                if (!"Success".equals(invocationStatus)) {
                    finishLifecycleEvent(event, "Failed", "ScriptFailed",
                            "Script at specified location: " + location + " failed with SSM command status "
                                    + invocationStatus);
                    return false;
                }
            } catch (Exception e) {
                LOG.warnv(e, "SSM execution failed for {0} on {1}: {2}", location, instanceId, e.getMessage());
                finishLifecycleEvent(event, "Failed", "UnknownError",
                        "Failed to execute script " + location + ": " + e.getMessage());
                return false;
            }
        }
        finishLifecycleEvent(event, "Succeeded");
        return true;
    }

    @SuppressWarnings("unchecked")
    private ServerAppSpecInfo parseServerAppSpec(Map<String, Object> revision) {
        if (revision == null) {
            throw new AwsException("InvalidRevisionException", "Revision is required", 400);
        }

        String content = null;
        Object appSpecContent = revision.get("appSpecContent");
        if (appSpecContent instanceof Map<?, ?> asc) {
            content = (String) ((Map<String, Object>) asc).get("content");
        }

        ServerAppSpecInfo info = new ServerAppSpecInfo();
        info.os = "linux";
        info.hooks = new java.util.LinkedHashMap<>();

        if (content == null || content.isBlank()) {
            return info;
        }

        try {
            JsonNode root = yamlMapper.readTree(content);
            if (root.has("os")) {
                info.os = JsonNodes.asText(root.get("os"), "linux");
            }
            JsonNode hooksNode = root.get("hooks");
            if (hooksNode != null && hooksNode.isObject()) {
                hooksNode.properties().iterator().forEachRemaining(entry -> {
                    String hookName = entry.getKey();
                    JsonNode steps = entry.getValue();
                    List<Map<String, Object>> stepList = new ArrayList<>();
                    if (steps.isArray()) {
                        steps.forEach(s -> {
                            Map<String, Object> step = new java.util.LinkedHashMap<>();
                            if (s.has("location")) { step.put("location", JsonNodes.asText(s.get("location"))); }
                            if (s.hasNonNull("timeout")) {
                                JsonNode value = s.get("timeout");
                                int timeout = JsonNodes.asInt(value, 0);
                                if ((!value.isNumber() && !value.isString()) || timeout <= 0) {
                                    throw new IllegalArgumentException("Invalid script timeout");
                                }
                                step.put("timeout", timeout);
                            }
                            if (s.has("runas")) { step.put("runas", JsonNodes.asText(s.get("runas"), "root")); }
                            stepList.add(step);
                        });
                    }
                    info.hooks.put(hookName, stepList);
                });
            }
        } catch (Exception e) {
            throw new AwsException("InvalidRevisionException",
                    "Failed to parse Server AppSpec: " + e.getMessage(), 400);
        }
        return info;
    }

    private List<String> resolveServerTargets(String region, DeploymentGroup group) {
        List<String> instanceIds = new ArrayList<>();

        // EC2 instances by tag filters
        List<Map<String, String>> ec2TagFilters = group.getEc2TagFilters();
        if (ec2TagFilters != null && !ec2TagFilters.isEmpty()) {
            try {
                ec2Service.describeInstances(region, List.of(), Map.of()).stream()
                        .flatMap(r -> r.getInstances().stream())
                        .filter(inst -> matchesTagFilters(ec2TagMaps(inst.getTags()),
                                ec2TagFilters, TagFilterMatchMode.ANY))
                        .map(inst -> inst.getInstanceId())
                        .filter(id -> id != null)
                        .forEach(instanceIds::add);
            } catch (Exception e) {
                LOG.debugv("EC2 tag filter lookup failed: {0}", e.getMessage());
            }
        }

        // On-premises instances by tag filters
        List<Map<String, String>> onPremFilters = group.getOnPremisesInstanceTagFilters();
        if (onPremFilters != null && !onPremFilters.isEmpty()) {
            onPremisesFor(region).values().stream()
                    .filter(inst -> "Registered".equals(inst.getRegistrationStatus()))
                    .filter(inst -> matchesTagFilters(inst.getTags(), onPremFilters, TagFilterMatchMode.ANY))
                    .map(OnPremisesInstance::getInstanceName)
                    .forEach(instanceIds::add);
        }

        // If no filters specified, include all registered on-premises instances
        if ((ec2TagFilters == null || ec2TagFilters.isEmpty())
                && (onPremFilters == null || onPremFilters.isEmpty())) {
            onPremisesFor(region).values().stream()
                    .filter(inst -> "Registered".equals(inst.getRegistrationStatus()))
                    .map(OnPremisesInstance::getInstanceName)
                    .forEach(instanceIds::add);
        }

        return instanceIds;
    }

    private List<Map<String, String>> ec2TagMaps(List<Tag> tags) {
        if (tags == null) { return List.of(); }
        List<Map<String, String>> result = new ArrayList<>();
        for (Tag tag : tags) {
            Map<String, String> fields = new HashMap<>();
            fields.put("Key", tag.getKey());
            fields.put("Value", tag.getValue());
            result.add(fields);
        }
        return result;
    }

    private enum TagFilterMatchMode { ALL, ANY }

    private boolean matchesTagFilters(List<Map<String, String>> instanceTags,
                                       List<Map<String, String>> filters, TagFilterMatchMode mode) {
        boolean hasApplicableFilter = false;
        for (Map<String, String> filter : filters) {
            String key = filter.get("Key");
            String value = filter.get("Value");
            String type = filter.get("Type");
            if (key == null && type == null) { continue; }
            hasApplicableFilter = true;
            boolean found = instanceTags.stream().anyMatch(tag -> {
                if ("VALUE_ONLY".equals(type)) {
                    return value != null && value.equals(tag.get("Value"));
                }
                if ("KEY_ONLY".equals(type)) {
                    return key != null && key.equals(tag.get("Key"));
                }
                if ("KEY_AND_VALUE".equals(type) && value == null) {
                    return false;
                }
                return key != null && key.equals(tag.get("Key"))
                        && (value == null || value.equals(tag.get("Value")));
            });
            if (mode == TagFilterMatchMode.ANY && found) { return true; }
            if (mode == TagFilterMatchMode.ALL && !found) { return false; }
        }
        return mode == TagFilterMatchMode.ALL || !hasApplicableFilter;
    }

    private AppSpecInfo parseAppSpec(Map<String, Object> revision) {
        if (revision == null) {
            throw new AwsException("InvalidRevisionException", "Revision is required", 400);
        }
        Object appSpecContent = revision.get("appSpecContent");
        if (!(appSpecContent instanceof Map)) {
            throw new AwsException("InvalidRevisionException", "Missing appSpecContent in revision", 400);
        }
        String content = (String) ((Map<String, Object>) appSpecContent).get("content");
        if (content == null || content.isBlank()) {
            throw new AwsException("InvalidRevisionException", "Missing content in appSpecContent", 400);
        }

        AppSpecInfo info = new AppSpecInfo();
        try {
            JsonNode root = mapper.readTree(content);
            JsonNode resources = root.get("Resources");
            if (resources != null && resources.isArray() && !resources.isEmpty()) {
                JsonNode firstResource = resources.get(0);
                if (firstResource.isObject()) {
                    JsonNode resourceNode = firstResource.properties().iterator().next().getValue();
                    JsonNode props = resourceNode.path("Properties");
                    info.functionName = JsonNodes.asText(props.path("Name"), null);
                    info.aliasName = JsonNodes.asText(props.path("Alias"), null);
                    info.currentVersion = JsonNodes.asText(props.path("CurrentVersion"), null);
                    info.targetVersion = JsonNodes.asText(props.path("TargetVersion"), null);
                }
            }
            JsonNode hooks = root.get("Hooks");
            if (hooks != null && hooks.isArray()) {
                for (JsonNode hook : hooks) {
                    if (hook.has("BeforeAllowTraffic")) {
                        info.beforeAllowTraffic = JsonNodes.asText(hook.get("BeforeAllowTraffic"), null);
                    }
                    if (hook.has("AfterAllowTraffic")) {
                        info.afterAllowTraffic = JsonNodes.asText(hook.get("AfterAllowTraffic"), null);
                    }
                }
            }
        } catch (Exception e) {
            throw new AwsException("InvalidRevisionException", "Failed to parse AppSpec content: " + e.getMessage(), 400);
        }

        if (info.functionName == null || info.aliasName == null || info.targetVersion == null) {
            throw new AwsException("InvalidRevisionException",
                    "AppSpec must specify Name, Alias, and TargetVersion", 400);
        }
        return info;
    }

    @SuppressWarnings("unchecked")
    private EcsAppSpecInfo parseEcsAppSpec(Map<String, Object> revision) {
        if (revision == null) {
            throw new AwsException("InvalidRevisionException", "Revision is required", 400);
        }
        Object appSpecContent = revision.get("appSpecContent");
        if (!(appSpecContent instanceof Map)) {
            throw new AwsException("InvalidRevisionException", "Missing appSpecContent in revision", 400);
        }
        String content = (String) ((Map<String, Object>) appSpecContent).get("content");
        if (content == null || content.isBlank()) {
            throw new AwsException("InvalidRevisionException", "Missing content in appSpecContent", 400);
        }

        EcsAppSpecInfo info = new EcsAppSpecInfo();
        try {
            JsonNode root = mapper.readTree(content);
            JsonNode resources = root.get("Resources");
            if (resources != null && resources.isArray() && !resources.isEmpty()) {
                JsonNode firstResource = resources.get(0);
                if (firstResource.isObject()) {
                    JsonNode resourceNode = firstResource.properties().iterator().next().getValue();
                    JsonNode props = resourceNode.path("Properties");
                    info.taskDefinition = JsonNodes.asText(props.path("TaskDefinition"), null);
                    JsonNode lbInfo = props.path("LoadBalancerInfo");
                    if (!lbInfo.isMissingNode()) {
                        info.containerName = JsonNodes.asText(lbInfo.path("ContainerName"), null);
                        info.containerPort = JsonNodes.asInt(lbInfo.path("ContainerPort"), 80);
                    }
                }
            }
            JsonNode hooks = root.get("Hooks");
            if (hooks != null && hooks.isArray()) {
                for (JsonNode hook : hooks) {
                    if (hook.has("BeforeInstall")) {
                        info.beforeInstall = JsonNodes.asText(hook.get("BeforeInstall"), null);
                    }
                    if (hook.has("AfterInstall")) {
                        info.afterInstall = JsonNodes.asText(hook.get("AfterInstall"), null);
                    }
                    if (hook.has("AfterAllowTestTraffic")) {
                        info.afterAllowTestTraffic = hook.get("AfterAllowTestTraffic").asText(null);
                    }
                    if (hook.has("BeforeAllowTraffic")) {
                        info.beforeAllowTraffic = JsonNodes.asText(hook.get("BeforeAllowTraffic"), null);
                    }
                    if (hook.has("AfterAllowTraffic")) {
                        info.afterAllowTraffic = JsonNodes.asText(hook.get("AfterAllowTraffic"), null);
                    }
                }
            }
        } catch (Exception e) {
            throw new AwsException("InvalidRevisionException", "Failed to parse ECS AppSpec: " + e.getMessage(), 400);
        }

        if (info.taskDefinition == null) {
            throw new AwsException("InvalidRevisionException", "ECS AppSpec must specify TaskDefinition", 400);
        }
        return info;
    }

    @SuppressWarnings("unchecked")
    private String createEcsDeployment(String region, String appName, String groupName,
                                       DeploymentGroup group, String configName,
                                       Map<String, Object> revision, String description) {
        EcsAppSpecInfo appSpec = parseEcsAppSpec(revision);
        String effectiveConfig = configName != null ? configName : group.getDeploymentConfigName();

        String deploymentId = generateDeploymentId();
        double now = EpochSeconds.fromInstant(clock.instant());

        Deployment deployment = new Deployment();
        deployment.setDeploymentId(deploymentId);
        deployment.setApplicationName(appName);
        deployment.setDeploymentGroupName(groupName);
        deployment.setDeploymentConfigName(effectiveConfig);
        deployment.setStatus("Queued");
        deployment.setRevision(revision);
        deployment.setCreateTime(now);
        deployment.setDescription(description);
        deployment.setCreator("user");
        deployment.setComputePlatform("ECS");

        // Determine ECS cluster/service from deployment group
        String clusterReference = null;
        String serviceReference = null;
        List<Map<String, Object>> ecsSvcs = group.getEcsServices();
        if (ecsSvcs != null && !ecsSvcs.isEmpty()) {
            Map<String, Object> svc = ecsSvcs.get(0);
            clusterReference = (String) svc.get("clusterName");
            serviceReference = (String) svc.get("serviceName");
        }
        if (serviceReference == null) {
            throw new AwsException("InvalidDeploymentConfigException",
                    "ECS deployment group must specify ecsServices", 400);
        }
        // The group names its cluster and service as a name, an ARN or, for the cluster, nothing: every check and every
        // ECS call of the deployment acts on the service ECS finds for them, settled once here.
        EcsService.ServiceTarget found = ecsService.findServiceTarget(clusterReference, serviceReference, region)
                .orElse(null);
        String clusterName = found != null ? found.clusterName()
                : clusterReference == null || clusterReference.isBlank() ? "default" : clusterReference;
        EcsService.ServiceTarget target = found != null ? found
                : new EcsService.ServiceTarget(clusterName, ecsClusterArn(region, clusterName), serviceReference,
                        ecsServiceArn(region, clusterName, serviceReference));

        // Determine blue/green TG ARNs from loadBalancerInfo
        String blueTgArn = null;
        String greenTgArn = null;
        List<String> listenerArns = new ArrayList<>();
        List<String> testListenerArns = new ArrayList<>();
        Map<String, Object> lbInfo = group.getLoadBalancerInfo();
        if (lbInfo != null) {
            List<Map<String, Object>> pairList = (List<Map<String, Object>>) lbInfo.get("targetGroupPairInfoList");
            if (pairList != null && !pairList.isEmpty()) {
                Map<String, Object> pair = pairList.get(0);
                List<Map<String, Object>> tgList = (List<Map<String, Object>>) pair.get("targetGroups");
                if (tgList != null && tgList.size() >= 2) {
                    String blueName = (String) tgList.get(0).get("name");
                    String greenName = (String) tgList.get(1).get("name");
                    TargetGroup blueTg = elbV2Service.getTargetGroupByName(region, blueName);
                    TargetGroup greenTg = elbV2Service.getTargetGroupByName(region, greenName);
                    if (blueTg != null) { blueTgArn = blueTg.getTargetGroupArn(); }
                    if (greenTg != null) { greenTgArn = greenTg.getTargetGroupArn(); }
                }
                Map<String, Object> prodRoute = (Map<String, Object>) pair.get("prodTrafficRoute");
                if (prodRoute != null) {
                    List<String> arns = (List<String>) prodRoute.get("listenerArns");
                    if (arns != null) { listenerArns.addAll(arns); }
                }
                Map<String, Object> testRoute = (Map<String, Object>) pair.get("testTrafficRoute");
                if (testRoute != null) {
                    List<String> arns = (List<String>) testRoute.get("listenerArns");
                    if (arns != null) { testListenerArns.addAll(arns); }
                }
            }
        }

        String targetId = target.clusterName() + ":" + target.serviceName();
        String targetArn = target.serviceArn();

        Map<String, Object> ecsTargetMap = new ConcurrentHashMap<>();
        ecsTargetMap.put("deploymentId", deploymentId);
        ecsTargetMap.put("targetId", targetId);
        ecsTargetMap.put("targetArn", targetArn);
        ecsTargetMap.put("status", "Pending");
        ecsTargetMap.put("lastUpdatedAt", now);
        ecsTargetMap.put("lifecycleEvents", new CopyOnWriteArrayList<>());
        ecsTargetMap.put("taskSetsInfo", new CopyOnWriteArrayList<>());

        Map<String, Object> targetMap = new ConcurrentHashMap<>();
        targetMap.put("deploymentTargetType", "ECSTarget");
        targetMap.put("ecsTarget", ecsTargetMap);
        ConcurrentHashMap<String, Map<String, Object>> ecsTargets = new ConcurrentHashMap<>();
        ecsTargets.put(targetId, targetMap);
        GroupRole serviceRole = new GroupRole(group.getServiceRoleArn(),
                deploymentGroupArn(region, appName, groupName));
        admit(region, deployment, ecsTargets, null, new EcsTraffic(target.clusterName(), target.serviceName(),
                blueTgArn, greenTgArn, listenerArns, testListenerArns, serviceRole.roleArn(), serviceRole.groupArn()));

        AtomicBoolean stopFlag = new AtomicBoolean(false);
        stopFlags.put(deploymentId, stopFlag);

        final String finalBlueTgArn = blueTgArn;
        final String finalGreenTgArn = greenTgArn;
        final List<String> finalListenerArns = listenerArns;
        startDeploymentThread("codedeploy-ecs-" + deploymentId, region,
                () -> runEcsStateMachine(region, deployment, appSpec, ecsTargetMap, stopFlag,
                        effectiveConfig, serviceRole, target, found != null,
                        finalBlueTgArn, finalGreenTgArn, finalListenerArns, List.copyOf(testListenerArns)));

        return deploymentId;
    }

    private void runEcsStateMachine(String region, Deployment deployment, EcsAppSpecInfo appSpec,
                                    Map<String, Object> ecsTargetMap, AtomicBoolean stopFlag,
                                    String configName, GroupRole serviceRole, EcsService.ServiceTarget target,
                                    boolean serviceFound, String blueTgArn, String greenTgArn,
                                    List<String> listenerArns, List<String> testListenerArns) {
        String deploymentId = deployment.getDeploymentId();
        TaskSet greenTaskSet = null;
        TaskSet blueTaskSet = null;
        boolean promoted = false;
        Set<String> movedListeners = new LinkedHashSet<>();
        Set<String> movedTestListeners = new LinkedHashSet<>();
        String productionTgArn = blueTgArn;
        String replacementTgArn = greenTgArn;
        CodeDeployAgentDeployment.Outcome outcome = null;
        try {
            deployment.setStatus("InProgress");
            deployment.setStartTime(EpochSeconds.fromInstant(clock.instant()));
            updateEcsTargetStatus(ecsTargetMap, "InProgress");

            if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }

            if (!serviceFound && roleAuthorizer.enforcementEnabled()) {
                throw new AwsException("ServiceNotFoundException",
                        "The ECS service of the deployment group does not exist: " + target.serviceName(), 400);
            }
            requireRolePermission(serviceRole, "ecs:DescribeServices", target.serviceArn(), clusterKeys(target),
                    "AmazonECS");
            EcsLoadBalancer serving = servingLoadBalancer(target, blueTgArn, greenTgArn, region);
            if (serving != null && serving.getTargetGroupArn().equals(greenTgArn)) {
                productionTgArn = greenTgArn;
                replacementTgArn = blueTgArn;
            }

            // Find existing primary (blue) task set
            List<TaskSet> existing = ecsService.describeTaskSets(target.clusterName(), target.serviceName(), null,
                    region);
            blueTaskSet = existing.stream()
                    .filter(ts -> "PRIMARY".equals(ts.getStatus()))
                    .findFirst()
                    .orElse(existing.isEmpty() ? null : existing.get(0));

            if (appSpec.beforeInstall != null) {
                boolean ok = invokeEcsHook(region, serviceRole, deployment, appSpec.beforeInstall,
                        "BeforeInstall", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }
                if (!ok) {
                    outcome = ecsFailed(ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: BeforeInstall");
                    return;
                }
            }

            if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }

            // Install: create green task set
            Map<String, Object> installEvent = addLifecycleEvent(ecsTargetMap, "Install");
            try {
                String taskDefinition = requireTaskSetPermissions(region, serviceRole, target, appSpec.taskDefinition);
                CreateTaskSetRequest createTaskSet = new CreateTaskSetRequest();
                createTaskSet.setCluster(target.clusterName());
                createTaskSet.setService(target.serviceName());
                createTaskSet.setTaskDefinition(taskDefinition);
                createTaskSet.setScaleValue(100.0);
                // ECS reports the deployment id as the task set's externalId, and CODE_DEPLOY as
                // its startedBy, which is how a client tells a CodeDeploy set from an external one.
                createTaskSet.setExternalId(deploymentId);
                createTaskSet.setStartedBy("CODE_DEPLOY");
                String containerName = appSpec.containerName != null || serving == null
                        ? appSpec.containerName : serving.getContainerName();
                Integer containerPort = appSpec.containerName != null || serving == null
                        ? Integer.valueOf(appSpec.containerPort) : serving.getContainerPort();
                if (replacementTgArn != null && containerName != null) {
                    EcsLoadBalancer greenTarget = new EcsLoadBalancer();
                    greenTarget.setTargetGroupArn(replacementTgArn);
                    greenTarget.setContainerName(containerName);
                    greenTarget.setContainerPort(containerPort);
                    createTaskSet.setLoadBalancers(List.of(greenTarget));
                }
                greenTaskSet = ecsService.createTaskSet(createTaskSet, region);
                ecsService.startTaskSetTasks(target.clusterName(), target.serviceName(),
                        greenTaskSet.getTaskSetArn(), region);
                appendTaskSetInfo(ecsTargetMap, greenTaskSet, replacementTgArn, 0.0);
                finishLifecycleEvent(installEvent, "Succeeded");
            } catch (Exception e) {
                finishLifecycleEvent(installEvent, "Failed");
                outcome = ecsFailed(ecsTargetMap, CodeDeployRoleErrors.failureCode(e, "InstallFailed"),
                        e.getMessage());
                return;
            }

            if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }

            if (appSpec.afterInstall != null) {
                boolean ok = invokeEcsHook(region, serviceRole, deployment, appSpec.afterInstall,
                        "AfterInstall", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }
                if (!ok) {
                    outcome = ecsFailed(ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: AfterInstall");
                    return;
                }
            }

            if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }

            if (!testListenerArns.isEmpty()) {
                Map<String, Object> testEvent = addLifecycleEvent(ecsTargetMap, "TestTraffic");
                try {
                    if (productionTgArn == null || replacementTgArn == null) {
                        throw new AwsException("InvalidDeploymentConfigException",
                                "Test traffic requires both deployment target groups", 400);
                    }
                    for (String listenerArn : testListenerArns) {
                        moveEcsListener(region, serviceRole, listenerArn, productionTgArn, replacementTgArn, 100,
                                movedTestListeners);
                    }
                    finishLifecycleEvent(testEvent, "Succeeded");
                } catch (Exception e) {
                    finishLifecycleEvent(testEvent, "Failed");
                    throw e;
                }
            }

            if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }

            if (appSpec.afterAllowTestTraffic != null) {
                boolean ok = invokeEcsHook(region, serviceRole, deployment, appSpec.afterAllowTestTraffic,
                        "AfterAllowTestTraffic", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }
                if (!ok) {
                    outcome = ecsFailed(ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: AfterAllowTestTraffic");
                    return;
                }
            }

            if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }

            if (appSpec.beforeAllowTraffic != null) {
                boolean ok = invokeEcsHook(region, serviceRole, deployment, appSpec.beforeAllowTraffic,
                        "BeforeAllowTraffic", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }
                if (!ok) {
                    outcome = ecsFailed(ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: BeforeAllowTraffic");
                    return;
                }
            }

            if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }

            if (greenTaskSet != null && !ecsService.taskSetRunsItsTasks(target.clusterName(), target.serviceName(),
                    greenTaskSet.getTaskSetArn(), region)) {
                outcome = ecsFailed(ecsTargetMap, "DeploymentFailed",
                        "Replacement task set " + greenTaskSet.getId() + " no longer runs all of its tasks");
                return;
            }

            // AllowTraffic: shift ELB traffic blue → green
            if (!listenerArns.isEmpty() && productionTgArn != null && replacementTgArn != null) {
                executeEcsAllowTraffic(region, deployment, configName, serviceRole, ecsTargetMap,
                        listenerArns, productionTgArn, replacementTgArn, movedListeners, stopFlag);
            } else {
                Map<String, Object> allowEvent = addLifecycleEvent(ecsTargetMap, "AllowTraffic");
                finishLifecycleEvent(allowEvent, "Succeeded");
            }

            if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }

            if (appSpec.afterAllowTraffic != null) {
                boolean ok = invokeEcsHook(region, serviceRole, deployment, appSpec.afterAllowTraffic,
                        "AfterAllowTraffic", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { outcome = ecsStopped(ecsTargetMap); return; }
                if (!ok) {
                    outcome = ecsFailed(ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: AfterAllowTraffic");
                    return;
                }
            }

            // Promote green as primary
            if (greenTaskSet != null) {
                requireRolePermission(serviceRole, "ecs:UpdateServicePrimaryTaskSet", target.serviceArn(),
                        clusterKeys(target), "AmazonECS");
                ecsService.updateServicePrimaryTaskSet(target.clusterName(), target.serviceName(),
                        greenTaskSet.getTaskSetArn(), region);
                promoted = true;
            }

            // Terminate blue task set
            if (blueTaskSet != null) {
                Map<String, Object> terminateEvent = addLifecycleEvent(ecsTargetMap, "TerminateBlueInstances");
                try {
                    requireTaskSetDeletePermission(serviceRole, target, blueTaskSet);
                } catch (AwsException e) {
                    finishLifecycleEvent(terminateEvent, "Failed");
                    throw e;
                }
                try {
                    ecsService.deleteTaskSet(target.clusterName(), target.serviceName(),
                            blueTaskSet.getTaskSetArn(), true, region);
                    finishLifecycleEvent(terminateEvent, "Succeeded");
                } catch (Exception e) {
                    LOG.debugv("Could not delete blue task set: {0}", e.getMessage());
                    finishLifecycleEvent(terminateEvent, "Succeeded");
                }
            }

            updateEcsTargetStatus(ecsTargetMap, "Succeeded");
            outcome = new CodeDeployAgentDeployment.Outcome("Succeeded", null, null);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            outcome = ecsStopped(ecsTargetMap);
        } catch (Exception e) {
            LOG.warnv("ECS deployment {0} failed: {1}", deploymentId, e.getMessage());
            outcome = ecsFailed(ecsTargetMap, CodeDeployRoleErrors.failureCode(e, "DeploymentFailed"),
                    e.getMessage());
        } finally {
            if (!promoted) {
                boolean restored = restoreTraffic(region, serviceRole, movedListeners, replacementTgArn,
                        productionTgArn);
                restored &= restoreTraffic(region, serviceRole, movedTestListeners, replacementTgArn, productionTgArn);
                if (greenTaskSet != null && restored) {
                    discardTaskSet(region, serviceRole, target, greenTaskSet);
                }
            }
            // Last: a deployment that has ended is not taken up after a restart, so nothing may be left to put back.
            if (outcome != null) {
                end(deployment, outcome);
            }
            stopFlags.remove(deploymentId);
        }
    }

    private void discardTaskSet(String region, GroupRole serviceRole, EcsService.ServiceTarget target,
                                TaskSet taskSet) {
        try {
            requireTaskSetDeletePermission(serviceRole, target, taskSet);
            ecsService.deleteTaskSet(target.clusterName(), target.serviceName(), taskSet.getTaskSetArn(), true,
                    region);
        } catch (Exception e) {
            LOG.warnv(e, "Could not delete the replacement task set {0}, its tasks keep running", taskSet.getId());
        }
    }

    /**
     * Moves each listener back to the production target group, before the replacement tasks are stopped.
     *
     * @return whether all of them are back
     */
    private boolean restoreTraffic(String region, GroupRole serviceRole, Collection<String> listenerArns,
                                   String replacementTgArn, String productionTgArn) {
        boolean restored = true;
        for (String listenerArn : listenerArns) {
            try {
                requireListenerPermission(serviceRole, listenerArn);
                elbV2Service.shiftListenerForward(region, listenerArn, replacementTgArn, productionTgArn, 100);
            } catch (Exception e) {
                LOG.warnv(e, "Could not move listener {0} back to target group {1}", listenerArn, productionTgArn);
                restored = false;
            }
        }
        return restored;
    }

    /**
     * The service's load balancer entry for one of the deployment group's target group pair, which names the
     * group in production: the two swap roles with every deployment, so the pair's order says only which one
     * served before the first.
     */
    private EcsLoadBalancer servingLoadBalancer(EcsService.ServiceTarget target, String firstTgArn,
                                                String secondTgArn, String region) {
        return ecsService.describeServices(target.clusterName(), List.of(target.serviceName()), region).stream()
                .filter(service -> service.getLoadBalancers() != null)
                .flatMap(service -> service.getLoadBalancers().stream())
                .filter(loadBalancer -> loadBalancer.getTargetGroupArn() != null
                        && (loadBalancer.getTargetGroupArn().equals(firstTgArn)
                        || loadBalancer.getTargetGroupArn().equals(secondTgArn)))
                .findFirst()
                .orElse(null);
    }

    private void executeEcsAllowTraffic(String region, Deployment deployment, String configName,
                                        GroupRole serviceRole, Map<String, Object> ecsTargetMap,
                                        List<String> listenerArns, String blueTgArn, String greenTgArn,
                                        Set<String> movedListeners, AtomicBoolean stopFlag)
            throws InterruptedException {
        TrafficRoutingInfo trc = getTrafficRoutingInfo(region, configName);
        Map<String, Object> event = addLifecycleEvent(ecsTargetMap, "AllowTraffic");
        try {
            switch (trc.type) {
                case "TimeBasedCanary" -> {
                    for (String listenerArn : listenerArns) {
                        moveEcsListener(region, serviceRole, listenerArn,
                                blueTgArn, greenTgArn, trc.percentage, movedListeners);
                    }
                    long waitMs = Math.min(trc.intervalSeconds * 1000L, 5000L);
                    if (waitMs > 0 && !stopFlag.get()) {
                        waitUnlessStopped(TimeUnit.MILLISECONDS.toNanos(waitMs), stopFlag);
                    }
                    if (!stopFlag.get()) {
                        for (String listenerArn : listenerArns) {
                            moveEcsListener(region, serviceRole, listenerArn,
                                    blueTgArn, greenTgArn, 100, movedListeners);
                        }
                    }
                }
                case "TimeBasedLinear" -> {
                    int steps = (int) Math.ceil(100.0 / trc.percentage);
                    for (int step = 1; step <= steps && !stopFlag.get(); step++) {
                        int pct = Math.min(step * trc.percentage, 100);
                        for (String listenerArn : listenerArns) {
                            moveEcsListener(region, serviceRole, listenerArn,
                                    blueTgArn, greenTgArn, pct, movedListeners);
                        }
                        if (pct < 100) {
                            long waitMs = Math.min(trc.intervalSeconds * 1000L, 2000L);
                            if (waitMs > 0) {
                                waitUnlessStopped(TimeUnit.MILLISECONDS.toNanos(waitMs), stopFlag);
                            }
                        }
                    }
                }
                default -> {
                    for (String listenerArn : listenerArns) {
                        moveEcsListener(region, serviceRole, listenerArn,
                                blueTgArn, greenTgArn, 100, movedListeners);
                    }
                }
            }
            finishLifecycleEvent(event, "Succeeded");
        } catch (InterruptedException e) {
            finishLifecycleEvent(event, "Failed");
            throw e;
        } catch (Exception e) {
            finishLifecycleEvent(event, "Failed");
            throw e;
        }
    }

    @SuppressWarnings("unchecked")
    private void appendTaskSetInfo(Map<String, Object> ecsTargetMap, TaskSet ts,
                                   String tgArn, double trafficWeight) {
        Map<String, Object> tsInfo = new ConcurrentHashMap<>();
        tsInfo.put("identifer", ts.getId());
        tsInfo.put("desiredCount", ts.getComputedDesiredCount());
        tsInfo.put("pendingCount", ts.getPendingCount());
        tsInfo.put("runningCount", ts.getRunningCount());
        tsInfo.put("status", ts.getStatus());
        tsInfo.put("trafficWeight", trafficWeight);
        if (tgArn != null) {
            tsInfo.put("targetGroup", Map.of("arn", tgArn));
        }
        List<Map<String, Object>> taskSetsInfo = (List<Map<String, Object>>) ecsTargetMap.get("taskSetsInfo");
        if (taskSetsInfo != null) {
            taskSetsInfo.add(tsInfo);
        }
    }

    private void updateEcsTargetStatus(Map<String, Object> ecsTargetMap, String status) {
        ecsTargetMap.put("status", status);
        ecsTargetMap.put("lastUpdatedAt", EpochSeconds.fromInstant(clock.instant()));
    }

    private CodeDeployAgentDeployment.Outcome ecsStopped(Map<String, Object> ecsTargetMap) {
        updateEcsTargetStatus(ecsTargetMap, "Skipped");
        return new CodeDeployAgentDeployment.Outcome("Stopped", null, null);
    }

    private CodeDeployAgentDeployment.Outcome ecsFailed(Map<String, Object> ecsTargetMap, String errorCode,
                                                        String message) {
        updateEcsTargetStatus(ecsTargetMap, "Failed");
        return new CodeDeployAgentDeployment.Outcome("Failed", errorCode, message != null ? message : "");
    }

    @SuppressWarnings("unchecked")
    private TrafficRoutingInfo getTrafficRoutingInfo(String region, String configName) {
        if (configName == null) {
            return new TrafficRoutingInfo("AllAtOnce", 100, 0);
        }
        DeploymentConfig cfg = deploymentConfigsFor(region).get(configName);
        if (cfg == null || cfg.getTrafficRoutingConfig() == null) {
            return new TrafficRoutingInfo("AllAtOnce", 100, 0);
        }
        Map<String, Object> trc = (Map<String, Object>) cfg.getTrafficRoutingConfig();
        String type = (String) trc.getOrDefault("type", "AllAtOnce");

        if ("TimeBasedCanary".equals(type)) {
            Map<String, Object> canary = (Map<String, Object>) trc.get("timeBasedCanary");
            if (canary != null) {
                int pct = toInt(canary.get("canaryPercentage"), 10);
                int minutes = toInt(canary.get("canaryInterval"), 5);
                return new TrafficRoutingInfo(type, pct, minutes * 60);
            }
        } else if ("TimeBasedLinear".equals(type)) {
            Map<String, Object> linear = (Map<String, Object>) trc.get("timeBasedLinear");
            if (linear != null) {
                int pct = toInt(linear.get("linearPercentage"), 10);
                int minutes = toInt(linear.get("linearInterval"), 1);
                return new TrafficRoutingInfo(type, pct, minutes * 60);
            }
        }
        return new TrafficRoutingInfo("AllAtOnce", 100, 0);
    }

    private void runStateMachine(String region, Deployment deployment, AppSpecInfo appSpec,
                                  Map<String, Object> lambdaTargetMap, AtomicBoolean stopFlag, String configName,
                                  GroupRole serviceRole) {
        String deploymentId = deployment.getDeploymentId();
        try {
            deployment.setStatus("InProgress");
            deployment.setStartTime(EpochSeconds.fromInstant(clock.instant()));
            updateTargetStatus(lambdaTargetMap, "InProgress");

            if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }

            requireLambdaPermission(region, serviceRole, appSpec.functionName, appSpec.aliasName, "GetAlias");
            lambdaService.getAlias(region, appSpec.functionName, appSpec.aliasName);

            if (appSpec.beforeAllowTraffic != null) {
                requireLambdaPermission(region, serviceRole, appSpec.beforeAllowTraffic, null, "InvokeFunction");
                boolean ok = invokeHook(region, deployment, appSpec.beforeAllowTraffic,
                        "BeforeAllowTraffic", lambdaTargetMap, stopFlag);
                if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }
                if (!ok) { finishFailed(deployment, lambdaTargetMap, "HOOK_EXECUTION_FAILURE",
                        "Hook function reported failure: BeforeAllowTraffic"); return; }
            }

            if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }

            executeAllowTraffic(region, deployment, appSpec, configName, lambdaTargetMap, stopFlag, serviceRole);

            if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }

            if (appSpec.afterAllowTraffic != null) {
                requireLambdaPermission(region, serviceRole, appSpec.afterAllowTraffic, null, "InvokeFunction");
                boolean ok = invokeHook(region, deployment, appSpec.afterAllowTraffic,
                        "AfterAllowTraffic", lambdaTargetMap, stopFlag);
                if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }
                if (!ok) { finishFailed(deployment, lambdaTargetMap, "HOOK_EXECUTION_FAILURE",
                        "Hook function reported failure: AfterAllowTraffic"); return; }
            }

            updateTargetStatus(lambdaTargetMap, "Succeeded");
            end(deployment, "Succeeded", null, null);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finishStopped(deployment, lambdaTargetMap);
        } catch (Exception e) {
            LOG.warnv("Deployment {0} failed: {1}", deploymentId, e.getMessage());
            finishFailed(deployment, lambdaTargetMap, CodeDeployRoleErrors.failureCode(e, "DeploymentFailed"),
                    e.getMessage());
        } finally {
            stopFlags.remove(deploymentId);
        }
    }

    private void executeAllowTraffic(String region, Deployment deployment, AppSpecInfo appSpec,
                                      String configName, Map<String, Object> lambdaTargetMap,
                                      AtomicBoolean stopFlag, GroupRole serviceRole) throws InterruptedException {
        TrafficRoutingInfo trc = getTrafficRoutingInfo(region, configName);
        Map<String, Object> event = addLifecycleEvent(lambdaTargetMap, "AllowTraffic");

        try {
            switch (trc.type) {
                case "TimeBasedCanary" -> {
                    // Step 1: shift canaryPercentage to targetVersion
                    double canaryWeight = trc.percentage / 100.0;
                    Map<String, Double> routing = Map.of(appSpec.targetVersion, canaryWeight);
                    updateLambdaAlias(region, serviceRole, appSpec, appSpec.currentVersion, routing);

                    if (!waitForTrafficInterval(trc.intervalSeconds, stopFlag)) {
                        finishLifecycleEvent(event, "Skipped");
                        return;
                    }

                    // Step 2: flip 100% to targetVersion
                    updateLambdaAlias(region, serviceRole, appSpec, appSpec.targetVersion, Map.of());
                }
                case "TimeBasedLinear" -> {
                    int steps = (int) Math.ceil(100.0 / trc.percentage);
                    for (int step = 1; step <= steps; step++) {
                        if (stopFlag.get()) {
                            finishLifecycleEvent(event, "Skipped");
                            return;
                        }
                        int pct = Math.min(step * trc.percentage, 100);
                        if (pct >= 100) {
                            updateLambdaAlias(region, serviceRole, appSpec, appSpec.targetVersion, Map.of());
                        } else {
                            double weight = pct / 100.0;
                            updateLambdaAlias(region, serviceRole, appSpec, appSpec.currentVersion,
                                    Map.of(appSpec.targetVersion, weight));
                            if (!waitForTrafficInterval(trc.intervalSeconds, stopFlag)) {
                                finishLifecycleEvent(event, "Skipped");
                                return;
                            }
                        }
                    }
                }
                default -> {
                    // AllAtOnce: flip immediately
                    updateLambdaAlias(region, serviceRole, appSpec, appSpec.targetVersion, Map.of());
                }
            }
            finishLifecycleEvent(event, "Succeeded");
        } catch (Exception e) {
            finishLifecycleEvent(event, "Failed");
            throw e;
        }
    }

    private void updateLambdaAlias(String region, GroupRole serviceRole, AppSpecInfo appSpec, String version,
                                    Map<String, Double> routing) {
        requireLambdaPermission(region, serviceRole, appSpec.functionName, appSpec.aliasName, "UpdateAlias");
        lambdaService.updateAlias(region, appSpec.functionName, appSpec.aliasName, version, null, routing);
    }

    private String lambdaFunctionArn(String region, String function, String qualifier) {
        LambdaArnUtils.resolveWithRegion(region, function, qualifier);
        String account = regionResolver.getAccountId();
        String arn = LambdaArnUtils.functionArn(function, AwsRegions.partitionFor(region), region, account);
        if (qualifier != null && LambdaArnUtils.resolve(function).qualifier() == null) {
            arn += ":" + qualifier;
        }
        return arn;
    }

    private void requireLambdaPermission(String region, GroupRole serviceRole, String function, String qualifier,
                                         String operation) {
        requireRolePermission(serviceRole, "lambda:" + operation, lambdaFunctionArn(region, function, qualifier),
                Map.of(), "AWSLambda");
    }

    /** The error for a service role that does not exist or that refused a call, which AWS reports apart. */
    private AwsException rolePermissionRefused(String roleArn, String account, String action, String resourceArn,
                                               String awsService) {
        if (roleAuthorizer.roleMissing(roleArn, account)) {
            LOG.warnv("The CodeDeploy service role {0} does not exist, so it may not perform {1} on {2}", roleArn,
                    action, resourceArn);
            return CodeDeployRoleErrors.missing(roleArn);
        }
        LOG.warnv("The CodeDeploy service role {0} may not perform {1} on {2}", roleArn, action, resourceArn);
        return new AwsException(CodeDeployRoleErrors.PERMISSIONS, "The IAM role " + roleArn
                + " does not give you permission to perform operations in the following AWS service: "
                + awsService + ". Contact your AWS administrator if you need help. If you are an AWS administrator, you "
                + "can grant permissions to your users or groups by creating IAM policies.", 403);
    }

    /**
     * Evaluates {@code action} on {@code resourceArn} for the deployment group's service role, with the trust source
     * AWS gives CodeDeploy's assume request (the deployment group's ARN and its account), the keys of the request in
     * {@code requestKeys} and the tags of the resource.
     */
    private void requireRolePermission(GroupRole serviceRole, String action, String resourceArn,
                                       Map<String, List<String>> requestKeys, String awsService) {
        if (roleAuthorizer.authorizeWithResourceContext("codedeploy", serviceRole.roleArn(), action, resourceArn,
                serviceRole.groupArn(), serviceRole.account(), requestKeys) != Decision.ALLOW) {
            throw rolePermissionRefused(serviceRole.roleArn(), serviceRole.account(), action, resourceArn,
                    awsService);
        }
    }

    /**
     * What AWS needs of the service role before the replacement task set is created: {@code ecs:CreateTaskSet}, and
     * {@code iam:PassRole} of each role the task definition gives its tasks, to {@code ecs-tasks.amazonaws.com}
     * ("Amazon ECS CodeDeploy IAM role", Amazon ECS developer guide). Returns the task definition resolved to its
     * revision's ARN, so the task set runs the roles that were checked even if a newer revision is registered.
     */
    private String requireTaskSetPermissions(String region, GroupRole serviceRole, EcsService.ServiceTarget target,
                                             String reference) {
        Optional<String> resolved = ecsService.taskDefinitionArn(reference, region);
        if (resolved.isEmpty() && roleAuthorizer.enforcementEnabled()) {
            LOG.warnv("The task definition {0} cannot be resolved, so the roles it passes cannot be checked",
                    reference);
            throw rolePermissionRefused(serviceRole.roleArn(), serviceRole.account(), "iam:PassRole", reference,
                    "AmazonECS");
        }
        Map<String, List<String>> requestKeys = serviceKeys(target);
        resolved.ifPresent(arn -> requestKeys.put("ecs:task-definition", List.of(arn)));
        requireRolePermission(serviceRole, "ecs:CreateTaskSet", taskSetsArn(region, target), requestKeys,
                "AmazonECS");
        String taskDefinition = resolved.orElse(reference);
        for (String role : ecsService.taskDefinitionRoles(taskDefinition, region)) {
            if (role != null && !role.isBlank()) {
                requirePassRole(region, serviceRole, role);
            }
        }
        return taskDefinition;
    }

    /**
     * {@code iam:PassRole} of a task role or execution role, which a task definition may name by its short name: the
     * role IAM holds under it, whatever its path, or else the one the name gives.
     */
    private void requirePassRole(String region, GroupRole serviceRole, String passedRole) {
        String passedRoleArn = AwsArnUtils.looksLikeArn(passedRole) ? passedRole
                : roleAuthorizer.heldRoleArn(regionResolver.getAccountId(), passedRole).orElseGet(() ->
                        AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), "iam", regionResolver.getAccountId(),
                                IamResourceType.ROLE.prefix() + (passedRole.startsWith("/")
                                        ? passedRole.substring(1) : passedRole)).toString());
        if (roleAuthorizer.authorizePassRole("codedeploy", serviceRole.roleArn(), passedRoleArn,
                ServicePrincipals.of("ecs-tasks"), serviceRole.groupArn(), serviceRole.account()) != Decision.ALLOW) {
            throw rolePermissionRefused(serviceRole.roleArn(), serviceRole.account(), "iam:PassRole", passedRoleArn,
                    "AmazonECS");
        }
    }

    private void requireTaskSetDeletePermission(GroupRole serviceRole, EcsService.ServiceTarget target,
                                                TaskSet taskSet) {
        requireRolePermission(serviceRole, "ecs:DeleteTaskSet", taskSet.getTaskSetArn(), serviceKeys(target),
                "AmazonECS");
    }

    /**
     * Moves a share of a listener's traffic to the replacement target group. {@code moved} takes the listener before it
     * changes, but not when the role may not change it, for the deployment to know which to move back if it fails.
     */
    private void moveEcsListener(String region, GroupRole serviceRole, String listenerArn, String productionTgArn,
                                 String replacementTgArn, int percentage, Set<String> moved) {
        requireListenerPermission(serviceRole, listenerArn);
        moved.add(listenerArn);
        elbV2Service.shiftListenerForward(region, listenerArn, productionTgArn, replacementTgArn, percentage);
    }

    /** {@code elasticloadbalancing:ModifyListener} on a listener, which the service role needs to move its traffic. */
    private void requireListenerPermission(GroupRole serviceRole, String listenerArn) {
        requireRolePermission(serviceRole, "elasticloadbalancing:ModifyListener", listenerArn, Map.of(),
                "AmazonElasticLoadBalancing");
    }

    private boolean invokeEcsHook(String region, GroupRole serviceRole, Deployment deployment,
                                  String hookFunctionName, String lifecycleEventName,
                                  Map<String, Object> ecsTargetMap, AtomicBoolean stopFlag)
            throws InterruptedException {
        return invokeHook(region, deployment, hookFunctionName, lifecycleEventName, ecsTargetMap, stopFlag,
                () -> requireHookPermission(region, serviceRole, hookFunctionName));
    }

    /** {@code lambda:InvokeFunction} of a hook function, which the service role needs for an ECS deployment's hooks. */
    private void requireHookPermission(String region, GroupRole serviceRole, String hookFunctionName) {
        if (!roleAuthorizer.enforcementEnabled()) {
            return;
        }
        requireRolePermission(serviceRole, "lambda:InvokeFunction", lambdaFunctionArn(region, hookFunctionName, null),
                Map.of(), "AWSLambda");
    }

    private String ecsServiceArn(String region, String clusterName, String serviceName) {
        return AwsArnUtils.Arn.of("ecs", region, regionResolver.getAccountId(),
                EcsResourceType.SERVICE.prefix() + clusterName + "/" + serviceName).toString();
    }

    private String ecsClusterArn(String region, String clusterName) {
        return AwsArnUtils.Arn.of("ecs", region, regionResolver.getAccountId(),
                EcsResourceType.CLUSTER.prefix() + clusterName).toString();
    }

    /** Every task set of a service: the resource of {@code ecs:CreateTaskSet}, which names no task set yet. */
    private String taskSetsArn(String region, EcsService.ServiceTarget target) {
        return AwsArnUtils.Arn.of("ecs", region, regionResolver.getAccountId(),
                EcsResourceType.TASK_SET.prefix() + target.clusterName() + "/" + target.serviceName() + "/*")
                .toString();
    }

    /** The {@code ecs:cluster} key of a call on a service, as the ARN of the cluster ECS found. */
    private static Map<String, List<String>> clusterKeys(EcsService.ServiceTarget target) {
        Map<String, List<String>> keys = new HashMap<>();
        keys.put("ecs:cluster", List.of(target.clusterArn()));
        return keys;
    }

    /** The {@code ecs:cluster} and {@code ecs:service} keys of a call on a service's task sets. */
    private static Map<String, List<String>> serviceKeys(EcsService.ServiceTarget target) {
        Map<String, List<String>> keys = clusterKeys(target);
        keys.put("ecs:service", List.of(target.serviceArn()));
        return keys;
    }

    private boolean waitForTrafficInterval(int intervalSeconds, AtomicBoolean stopFlag)
            throws InterruptedException {
        return waitUnlessStopped(TimeUnit.SECONDS.toNanos(intervalSeconds), stopFlag);
    }

    /** Waits {@code duration} nanoseconds, looking at the stop flag every stop poll; false once it is set. */
    private boolean waitUnlessStopped(long duration, AtomicBoolean stopFlag) throws InterruptedException {
        long started = timer.nanoTime();
        while (!stopFlag.get()) {
            long remaining = duration - (timer.nanoTime() - started);
            if (remaining <= 0) {
                return true;
            }
            timer.sleepNanos(Math.min(remaining, STOP_POLL_INTERVAL.toNanos()));
        }
        return false;
    }

    private boolean invokeHook(String region, Deployment deployment, String hookFunctionName,
                                String lifecycleEventName, Map<String, Object> lambdaTargetMap,
                                AtomicBoolean stopFlag) throws InterruptedException {
        return invokeHook(region, deployment, hookFunctionName, lifecycleEventName, lambdaTargetMap, stopFlag,
                () -> { });
    }

    /** As above, once {@code permission} has allowed the invocation; a refusal fails the lifecycle event with its code. */
    private boolean invokeHook(String region, Deployment deployment, String hookFunctionName,
                                String lifecycleEventName, Map<String, Object> lambdaTargetMap,
                                AtomicBoolean stopFlag, Runnable permission) throws InterruptedException {
        String executionId = UUID.randomUUID().toString();
        CompletableFuture<String> future = new CompletableFuture<>();
        hookFutures.put(executionId, future);

        Map<String, Object> event = addLifecycleEvent(lambdaTargetMap, lifecycleEventName);

        try {
            try {
                permission.run();
            } catch (AwsException refused) {
                finishLifecycleEvent(event, "Failed", refused.getErrorCode(), refused.getMessage());
                throw refused;
            }
            String payload = "{\"DeploymentId\":\"" + deployment.getDeploymentId()
                    + "\",\"LifecycleEventHookExecutionId\":\"" + executionId + "\"}";

            String failureMessage = null;
            try {
                InvokeResult result = lambdaService.invoke(region, hookFunctionName,
                        payload.getBytes(), InvocationType.RequestResponse);
                if (result.getFunctionError() != null && !future.isDone()) {
                    failureMessage = "Lambda function " + hookFunctionName
                            + " returned a function error: " + result.getFunctionError();
                    future.complete("Failed");
                }
            } catch (Exception e) {
                LOG.warnv(e, "Hook Lambda {0} for lifecycle event {1} could not be invoked: {2}",
                        hookFunctionName, lifecycleEventName, e.getMessage());
                failureMessage = "Lambda function " + hookFunctionName + " could not be invoked: " + e.getMessage();
                if (!future.isDone()) {
                    future.complete("Failed");
                }
            }

            String status = null;
            long deadlineNanos = timer.nanoTime() + hookCallbackTimeout.toNanos();
            while (status == null) {
                if (stopFlag.get()) {
                    finishLifecycleEvent(event, "Skipped");
                    return false;
                }
                long remainingNanos = deadlineNanos - timer.nanoTime();
                if (remainingNanos <= 0) {
                    LOG.warnv("Hook {0} for lifecycle event {1} did not call PutLifecycleEventHookExecutionStatus within {2}",
                            hookFunctionName, lifecycleEventName, hookCallbackTimeout);
                    status = "Failed";
                    failureMessage = "Lambda function " + hookFunctionName
                            + " did not call PutLifecycleEventHookExecutionStatus within "
                            + hookCallbackTimeout.toSeconds() + " seconds";
                    break;
                }
                long sliceNanos = Math.min(remainingNanos, STOP_POLL_INTERVAL.toNanos());
                if (!timer.awaitDone(future, sliceNanos)) {
                    continue;
                }
                try {
                    status = future.get();
                } catch (ExecutionException e) {
                    throw new IllegalStateException(e);
                }
            }

            if ("Failed".equals(status)) {
                finishLifecycleEvent(event, "Failed", "UnknownError",
                        failureMessage != null ? failureMessage
                                : "Lambda function " + hookFunctionName + " reported that lifecycle event "
                                        + lifecycleEventName + " failed");
            } else {
                finishLifecycleEvent(event, status);
            }
            return "Succeeded".equals(status);
        } finally {
            hookFutures.remove(executionId);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> addLifecycleEvent(Map<String, Object> lambdaTargetMap, String name) {
        Map<String, Object> event = new ConcurrentHashMap<>();
        event.put("lifecycleEventName", name);
        event.put("startTime", EpochSeconds.fromInstant(clock.instant()));
        event.put("status", "InProgress");
        List<Map<String, Object>> events = (List<Map<String, Object>>) lambdaTargetMap.get("lifecycleEvents");
        if (events != null) {
            events.add(event);
        }
        lambdaTargetMap.put("lastUpdatedAt", EpochSeconds.fromInstant(clock.instant()));
        store((String) lambdaTargetMap.get("deploymentId"), UnaryOperator.identity());
        return event;
    }

    private void finishLifecycleEvent(Map<String, Object> event, String status) {
        event.put("endTime", EpochSeconds.fromInstant(clock.instant()));
        event.put("status", status);
    }

    private void finishLifecycleEvent(Map<String, Object> event, String status,
                                       String diagnosticsErrorCode, String diagnosticsMessage) {
        finishLifecycleEvent(event, status);
        event.put("diagnostics", Map.of("errorCode", diagnosticsErrorCode, "message", diagnosticsMessage));
    }

    private void updateTargetStatus(Map<String, Object> lambdaTargetMap, String status) {
        lambdaTargetMap.put("status", status);
        lambdaTargetMap.put("lastUpdatedAt", EpochSeconds.fromInstant(clock.instant()));
    }

    private void finishStopped(Deployment deployment, Map<String, Object> lambdaTargetMap) {
        updateTargetStatus(lambdaTargetMap, "Skipped");
        end(deployment, "Stopped", null, null);
    }

    private void finishFailed(Deployment deployment, Map<String, Object> lambdaTargetMap,
                               String errorCode, String message) {
        updateTargetStatus(lambdaTargetMap, "Failed");
        end(deployment, "Failed", errorCode, message != null ? message : "");
    }

    private void end(Deployment deployment, String status, String errorCode, String message) {
        end(deployment, new CodeDeployAgentDeployment.Outcome(status, errorCode, message));
    }

    /**
     * A caller that sees the deployment's last status finds its error and its end time, too. The outcome is stored
     * first: a restart does not fail a deployment that a caller has seen succeed.
     */
    private void end(Deployment deployment, CodeDeployAgentDeployment.Outcome outcome) {
        double at = EpochSeconds.fromInstant(clock.instant());
        store(deployment.getDeploymentId(), stored -> stored.ended(outcome, at));
        outcome.publish(deployment, at);
    }

    private String generateDeploymentId() {
        String hex = UUID.randomUUID().toString().replace("-", "").substring(0, 9).toUpperCase();
        return "d-" + hex;
    }

    private int toInt(Object val, int def) {
        if (val instanceof Number n) { return n.intValue(); }
        if (val instanceof String s) { try { return Integer.parseInt(s); } catch (NumberFormatException ignored) {} }
        return def;
    }

    // ---- Tags ----

    /** The resource of an ARN a tag call names, which has to be of the caller's account and the Region. */
    AwsArnUtils.Arn requireOwnArn(String region, String arn) {
        if (arn == null || arn.isBlank()) {
            throw new AwsException("ResourceArnRequiredException", "The ARN of a resource is required, but was not found.",
                    400);
        }
        AwsArnUtils.parseOrThrow(arn, () -> new AwsException("InvalidArnException",
                "The specified ARN is not in a valid format.", 400));
        return AwsArnUtils.parseIfArnIn(arn, "codedeploy", region)
                .filter(own -> own.accountId().equals(regionResolver.getAccountId()))
                .orElseThrow(CodeDeployService::arnNotSupported);
    }

    /** Refuses a tag change on anything but an application or a deployment group the caller has in the Region. */
    void requireTaggable(String region, String arn) {
        String resource = requireOwnArn(region, arn).resource();
        if (resource.startsWith(CodeDeployResourceType.APPLICATION.prefix())) {
            getApplication(region, resource.substring(CodeDeployResourceType.APPLICATION.prefix().length()));
            return;
        }
        String[] group = resource.startsWith(CodeDeployResourceType.DEPLOYMENT_GROUP.prefix())
                ? resource.substring(CodeDeployResourceType.DEPLOYMENT_GROUP.prefix().length()).split("/", 2)
                : new String[0];
        if (group.length != 2) {
            throw arnNotSupported();
        }
        getDeploymentGroup(region, group[0], group[1]);
    }

    private static AwsException arnNotSupported() {
        return new AwsException("ArnNotSupportedException", "The specified ARN is not supported.", 400);
    }

    public void tagResource(String arn, List<Map<String, String>> tagList) {
        Map<String, String> tagMap = tags.computeIfAbsent(arn, k -> new ConcurrentHashMap<>());
        for (Map<String, String> t : tagList) {
            tagMap.put(t.get("Key"), t.get("Value"));
        }
        tags.put(arn, tagMap); // write back the in-place inner-map mutation
    }

    public void untagResource(String arn, List<String> tagKeys) {
        Map<String, String> tagMap = tags.get(arn);
        if (tagMap != null) {
            tagKeys.forEach(tagMap::remove);
            tags.put(arn, tagMap); // write back the in-place inner-map mutation
        }
    }

    public List<Map<String, String>> listTagsForResource(String arn) {
        Map<String, String> tagMap = tags.getOrDefault(arn, Map.of());
        return tagMap.entrySet().stream()
                .map(e -> Map.of("Key", e.getKey(), "Value", e.getValue()))
                .collect(Collectors.toList());
    }

    /** The tags of an application or deployment group, which {@code aws:ResourceTag/<key>} takes as its values. */
    Map<String, String> storedTags(String arn) {
        return Map.copyOf(tags.getOrDefault(arn, Map.of()));
    }

    /**
     * The deployment configurations of the caller's deployment groups whose ARN is {@code arn}: of one, or of each,
     * where names holding a slash give two of them the same ARN.
     */
    List<String> deploymentConfigsOf(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "codedeploy")) {
            return List.of();
        }
        String region = AwsArnUtils.parse(arn).region();
        Map<String, Map<String, DeploymentGroup>> held = deploymentGroups.get(region);
        return held == null ? List.of() : held.entrySet().stream()
                .flatMap(application -> application.getValue().entrySet().stream()
                        .filter(group -> arn.equals(deploymentGroupArn(region, application.getKey(), group.getKey())))
                        .map(group -> group.getValue().getDeploymentConfigName()))
                .filter(Objects::nonNull).distinct().toList();
    }

    public String applicationArn(String region, String name) {
        return AwsArnUtils.Arn.of("codedeploy", region, regionResolver.getAccountId(), CodeDeployResourceType.APPLICATION.resource(name)).toString();
    }

    public String deploymentGroupArn(String region, String appName, String groupName) {
        return deploymentGroupArn(region, regionResolver.getAccountId(), appName, groupName);
    }

    static String deploymentGroupArn(String region, String account, String appName, String groupName) {
        return AwsArnUtils.Arn.of("codedeploy", region, account, CodeDeployResourceType.DEPLOYMENT_GROUP.resource(appName + "/" + groupName)).toString();
    }

    @SuppressWarnings("unchecked")
    private void applyGroupFields(DeploymentGroup group, Map<String, Object> fields) {
        if (fields == null) { return; }
        Object ec2TagFilters = fields.get("ec2TagFilters");
        if (ec2TagFilters instanceof List<?> list) {
            group.setEc2TagFilters((List<Map<String, String>>) list);
        } else if (fields.containsKey("ec2TagFilters") && ec2TagFilters == null) {
            group.setEc2TagFilters(null);
        }
        Object onPremTagFilters = fields.get("onPremisesInstanceTagFilters");
        if (onPremTagFilters instanceof List<?> list) {
            group.setOnPremisesInstanceTagFilters((List<Map<String, String>>) list);
        } else if (fields.containsKey("onPremisesInstanceTagFilters") && onPremTagFilters == null) {
            group.setOnPremisesInstanceTagFilters(null);
        }
        Object asg = fields.get("autoScalingGroups");
        if (asg instanceof List<?> list) {
            // A request names the groups; a read answers each as an AutoScalingGroup object.
            group.setAutoScalingGroups(list.stream()
                    .map(entry -> entry instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.<String, Object>of("name", String.valueOf(entry)))
                    .toList());
        } else if (fields.containsKey("autoScalingGroups") && asg == null) {
            group.setAutoScalingGroups(null);
        }
        setMapField(group, fields, "deploymentStyle", DeploymentGroup::setDeploymentStyle);
        setMapField(group, fields, "blueGreenDeploymentConfiguration", DeploymentGroup::setBlueGreenDeploymentConfiguration);
        setMapField(group, fields, "loadBalancerInfo", DeploymentGroup::setLoadBalancerInfo);
        setMapField(group, fields, "ec2TagSet", DeploymentGroup::setEc2TagSet);
        setMapField(group, fields, "onPremisesTagSet", DeploymentGroup::setOnPremisesTagSet);
        setMapField(group, fields, "alarmConfiguration", DeploymentGroup::setAlarmConfiguration);
        setMapField(group, fields, "autoRollbackConfiguration", DeploymentGroup::setAutoRollbackConfiguration);
        Object triggerConfigs = fields.get("triggerConfigurations");
        if (triggerConfigs instanceof List<?> list) {
            group.setTriggerConfigurations((List<Map<String, Object>>) list);
        } else if (fields.containsKey("triggerConfigurations") && triggerConfigs == null) {
            group.setTriggerConfigurations(null);
        }
        Object ecsServices = fields.get("ecsServices");
        if (ecsServices instanceof List<?> list) {
            group.setEcsServices((List<Map<String, Object>>) list);
        } else if (fields.containsKey("ecsServices") && ecsServices == null) {
            group.setEcsServices(null);
        }
        if (fields.containsKey("computePlatform")) {
            group.setComputePlatform((String) fields.get("computePlatform"));
        }
        if (fields.containsKey("outdatedInstancesStrategy")) {
            group.setOutdatedInstancesStrategy((String) fields.get("outdatedInstancesStrategy"));
        }
        if (fields.containsKey("terminationHookEnabled")) {
            group.setTerminationHookEnabled((Boolean) fields.get("terminationHookEnabled"));
        }
        if (fields.get("deploymentQueue") instanceof Map<?, ?> queue) {
            Object status = queue.get("status");
            if (!"ENABLED".equals(status) && !"DISABLED".equals(status)) {
                throw new AwsException("InvalidInputException",
                        "deploymentQueue.status must be ENABLED or DISABLED", 400);
            }
        }
        setMapField(group, fields, "deploymentQueue", DeploymentGroup::setDeploymentQueue);
        setMapField(group, fields, "ec2DeploymentOptions", DeploymentGroup::setEc2DeploymentOptions);
        CodeDeployLaunchHooks.requireSuspendable(group);
    }

    @SuppressWarnings("unchecked")
    private void setMapField(DeploymentGroup group, Map<String, Object> fields, String key,
                             BiConsumer<DeploymentGroup, Map<String, Object>> setter) {
        Object val = fields.get(key);
        if (val instanceof Map<?, ?> m) {
            setter.accept(group, (Map<String, Object>) m);
        } else if (fields.containsKey(key) && val == null) {
            setter.accept(group, null);
        }
    }

public DeploymentGroup createDeploymentGroup(String region, String appName, String groupName,
                                                  String deploymentConfigName, String serviceRoleArn,
                                                  Map<String, Object> fields) {
        return createDeploymentGroup(region, appName, groupName,
                deploymentConfigName, serviceRoleArn, fields, List.of());
    }
}
