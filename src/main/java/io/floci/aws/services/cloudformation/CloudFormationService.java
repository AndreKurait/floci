package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine.AttributeValueResolver;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.DeploymentConfig;
import io.floci.aws.services.cloudformation.model.OperationEvent;
import io.floci.aws.services.cloudformation.model.ResourceToImport;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackDescriptions;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackOperation;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSettings;
import io.floci.aws.services.cloudformation.model.StackUpdateSnapshot;
import io.floci.aws.services.cloudformation.model.TemplateSummary;
import io.floci.aws.services.cloudformation.model.ValidationFinding;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnExceptions;
import io.floci.aws.services.cloudformation.provisioners.CfnReplacement;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.ReplacementCleanup;
import io.floci.aws.services.cloudformation.provisioners.UndeletedReplacement;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionCfnProvisioner;
import io.floci.aws.services.lambda.LambdaResourceType;
import io.floci.aws.services.s3.S3HttpUrl;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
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
import tools.jackson.databind.node.StringNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation stack lifecycle management — Create, Update, Delete stacks via ChangeSets.
 */
@ApplicationScoped
public class CloudFormationService implements ResourceProvider {

    private static final Logger LOG = Logger.getLogger(CloudFormationService.class);

    /**
     * The reason CloudFormation gives a change set that submits what the stack already has, and
     * the condition under which UpdateStack answers "No updates are to be performed."
     */
    static final String NO_CHANGES_REASON =
            "The submitted information didn't contain changes. Submit different information to create a change set.";

    private static final int MAX_OPERATION_THREADS = 16;
    private static final int MAX_QUEUED_OPERATIONS = 128;
    private static final int MAX_CHANGE_SET_CREATION_ATTEMPTS = 3;
    private static final String STACK_TYPE = "AWS::CloudFormation::Stack";
    private static final String LAMBDA_RESOURCE_POLICY_TYPE = "AWS::Lambda::ResourcePolicy";
    private static final String ROUTE_TABLE_ASSOCIATION_TYPE = "AWS::EC2::SubnetRouteTableAssociation";
    /** The policies of which a stack can have several for one target: the properties that name it, and its type. */
    private static final Map<String, Map<String, String>> POLICY_TARGETS = Map.of(
            "AWS::S3::BucketPolicy", Map.of("Bucket", "AWS::S3::Bucket"),
            "AWS::SQS::QueuePolicy", Map.of("Queues", "AWS::SQS::Queue"),
            "AWS::SNS::TopicPolicy", Map.of("Topics", "AWS::SNS::Topic"),
            "AWS::IAM::Policy", Map.of("Roles", "AWS::IAM::Role", "Users", "AWS::IAM::User",
                    "Groups", "AWS::IAM::Group"));
    private static final String CONFIGURATION_RECORDER_TYPE = "AWS::Config::ConfigurationRecorder";
    private static final String DELIVERY_CHANNEL_TYPE = "AWS::Config::DeliveryChannel";
    /** The reason of a resource that was still being created when another failed, or its stack was deleted. */
    private static final String CREATION_CANCELLED = "Resource creation cancelled";

    // Texts a client may match on, kept here so each has one place to change. All but
    // SKIP_NESTED_STACK_KEPT are the texts real CloudFormation emits, measured against a real
    // account; that one is Floci's own, for a skip the API reference only describes.
    private static final String USER_INITIATED = "User Initiated";
    private static final String UPDATE_REFUSED = "Stack:%s is in %s state and can not be updated.";
    private static final String PAUSED_UPDATE_NEEDS_DISABLE_ROLLBACK = "This stack is currently in a non-terminal"
            + " [%s] state. To update the stack from this state, please use the disable-rollback parameter"
            + " with update-stack API. To rollback to the last known good state, use the rollback-stack API";
    private static final String ROLLBACK_REFUSED = "Stack:%s is in %s state and can not be rolled back.";
    private static final String CONTINUE_ROLLBACK_REFUSED =
            "RollbackUpdatedStack cannot be called from current stack status";
    private static final String SKIP_NOT_UPDATE_FAILED =
            "Only the resources in UPDATE_FAILED state are allowed to be skipped";
    private static final String SKIP_NOT_IN_STACK = "Resources with logicalIds [%s] do not belong to stack %s";
    private static final String SKIP_NESTED_STACK_MISSING = "Stack [%s] does not exist";
    private static final String SKIP_NESTED_STACK_KEPT = "Resource %s can only be skipped when its nested stack is in"
            + " DELETE_IN_PROGRESS, DELETE_COMPLETE or DELETE_FAILED state";
    private static final String SKIPPED_RESOURCE_REASON = "Resource skipped during UpdateRollback";
    private static final String FORCED_ROLLBACK_COMPLETE_REASON =
            "One or more resources were skipped during UpdateRollback. These resources were not rolled"
                    + " back and may have drifted from the template. Run drift detection (DetectStackDrift)"
                    + " to review their current state before your next update.";
    private static final String FORCE_WITH_SKIPS = "ForceRollback and ResourcesToSkip are mutually exclusive";
    private static final String CONTINUE_STACK_MISSING = "Stack: %s does not exist";
    private static final String RESOURCES_STACK_MISSING = "Stack with id %s does not exist";
    private static final String RESOURCE_STACK_MISSING = "Stack '%s' does not exist";
    private static final String RETAIN_NOT_UNIQUE = "The logical IDs specified for the resources to retain are not"
            + " all unique. Specify unique logical IDs for all of the resources that you want to retain.";
    private static final String RETAIN_STACK_NOT_DELETE_FAILED = "Invalid operation on stack [%s]. When you delete"
            + " a stack, specify which resources to retain only when the stack is in the DELETE_FAILED state.";
    private static final String RETAIN_INVALID_STATE = "The specified resources to retain must be in a valid state."
            + " Do not specify resources that are in the DELETE_COMPLETE state.";
    private static final String RETAIN_DIFFERS_FROM_DELETE = "A delete stack operation is already in progress for"
            + " stack [%s]. Do not submit another delete stack request specifying different resources to retain"
            + " or resources to retain in a different order.";
    // What an export another stack imports answers to a change of its value, to its removal and to the delete of
    // its stack, as recorded against a real account: an update ends UPDATE_ROLLBACK_COMPLETE with the first or the
    // second as the reason, and a delete leaves the stack in the status it had, with the second as its reason.
    private static final String EXPORT_UPDATE_IN_USE = "Update canceled. Cannot update export %s as it is in use by %s.";
    private static final String EXPORT_DELETE_IN_USE = "Delete canceled. Cannot delete export %s as it is in use by %s.";
    /** The StackName pattern ContinueUpdateRollback and DescribeStacks validate a name against. */
    private static final Pattern STACK_NAME =
            Pattern.compile("[a-zA-Z][-a-zA-Z0-9]*|arn:[-a-zA-Z0-9:/._+]*"); // partition-literal[arn-regex]: accepts any partition id
    private static final Pattern RESOURCE_TO_SKIP =
            Pattern.compile("[a-zA-Z0-9]+|[a-zA-Z][-a-zA-Z0-9]*\\.[a-zA-Z0-9]+");

    private final ConcurrentHashMap<String, Stack> stacks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DeletedStackEntry> deletedStacks = new ConcurrentHashMap<>();
    // Account-scoped exports registry: account:region:exportName -> exportValue
    private final ConcurrentHashMap<String, String> exports = new ConcurrentHashMap<>();
    // The execution running on a stack, by stack id, completed once it and any delete it deferred end.
    private final ConcurrentHashMap<String, CompletableFuture<Void>> runningExecutions = new ConcurrentHashMap<>();
    /** The updates of nested stacks that wait for the update of their root to end, by stack ID. */
    private final ConcurrentHashMap<String, NestedUpdate> nestedUpdates = new ConcurrentHashMap<>();
    // A delete requested while its stack's execution runs, by stack id, with the resources it retains.
    private final ConcurrentHashMap<String, DeferredDelete> deferredDeletes = new ConcurrentHashMap<>();
    private final OperationExecutor executor = newOperationExecutor();
    private final CfnResourceSignals resourceSignals = new CfnResourceSignals();
    private final Object importOwnershipLock = new Object();
    private final WaitConditionSignals waitConditionSignals;

    static OperationExecutor newOperationExecutor() {
        return new OperationExecutor();
    }

    /**
     * The pool stack operations run on. A wait condition holds its operation's thread for as long as it waits, up to
     * 12 hours, so a thread that waits is not counted against the pool: the pool grows by a thread for each wait and
     * shrinks again once the wait ends, and the other operations go on starting meanwhile.
     */
    static final class OperationExecutor extends ThreadPoolExecutor implements WaitConditionSignals.WaitListener {

        OperationExecutor() {
            super(MAX_OPERATION_THREADS, MAX_OPERATION_THREADS, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(MAX_QUEUED_OPERATIONS),
                    new ThreadPoolExecutor.AbortPolicy());
        }

        // The maximum grows before the core and shrinks after it, so the core never exceeds it. A larger core starts
        // a thread for a queued operation at once.
        @Override
        public void waitStarted() {
            synchronized (this) {
                setMaximumPoolSize(getMaximumPoolSize() + 1);
                setCorePoolSize(getCorePoolSize() + 1);
            }
            ResourceCreation.waitStarted();
        }

        @Override
        public void waitEnded() {
            ResourceCreation.waitEnded();
            synchronized (this) {
                setCorePoolSize(getCorePoolSize() - 1);
                setMaximumPoolSize(getMaximumPoolSize() - 1);
            }
        }
    }

    private final CfnResourceDispatcher dispatcher;
    private final CfnS3Documents documents;
    private final CfnReadAccess reads;
    private final GetStackOutputRoleAuthorizer stackOutputRoles;
    private final CfnDynamicReferences dynamicReferences;
    private final ObjectMapper objectMapper;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final SamTransformProcessor samTransformProcessor;
    private final AwsIncludeProcessor awsIncludeProcessor;
    private final Clock clock;
    // Null on a service built by hand, as a unit test builds one, which then sends no events.
    private final CloudFormationEventPublisher eventPublisher;
    private final StackNotifications notifications;

    // Persisted state so stacks survive a restart (criteria #10, #11). The in-memory maps above are
    // the live working copy; these backends are write-through + loaded on startup. Legacy records
    // without an account owner are attributed to the configured default account by the storage layer.
    private final AccountAwareStorageBackend<Stack> stackBackend;
    private final AccountAwareStorageBackend<String> exportBackend;


    public CloudFormationService(CfnResourceDispatcher dispatcher, CfnS3Documents documents,
                                 CfnReadAccess reads, GetStackOutputRoleAuthorizer stackOutputRoles,
                                 CfnDynamicReferences dynamicReferences,
                                 ObjectMapper objectMapper, EmulatorConfig config,
                                 RegionResolver regionResolver, Clock clock,
                                 StorageFactory storageFactory) {
        this(dispatcher, documents, reads, stackOutputRoles, dynamicReferences, objectMapper, config,
                regionResolver, clock, storageFactory, null, new WaitConditionSignals(), null);
    }

    public CloudFormationService(CfnResourceDispatcher dispatcher, CfnS3Documents documents,
                                 CfnReadAccess reads, GetStackOutputRoleAuthorizer stackOutputRoles,
                                 CfnDynamicReferences dynamicReferences,
                                 ObjectMapper objectMapper, EmulatorConfig config,
                                 RegionResolver regionResolver, Clock clock,
                                 StorageFactory storageFactory,
                                 CloudFormationEventPublisher eventPublisher) {
        this(dispatcher, documents, reads, stackOutputRoles, dynamicReferences, objectMapper, config,
                regionResolver, clock, storageFactory, eventPublisher, new WaitConditionSignals(), null);
    }

    @Inject
    public CloudFormationService(CfnResourceDispatcher dispatcher, CfnS3Documents documents,
                                 CfnReadAccess reads, GetStackOutputRoleAuthorizer stackOutputRoles,
                                 CfnDynamicReferences dynamicReferences,
                                 ObjectMapper objectMapper, EmulatorConfig config,
                                 RegionResolver regionResolver, Clock clock,
                                 StorageFactory storageFactory,
                                 CloudFormationEventPublisher eventPublisher,
                                 WaitConditionSignals waitConditionSignals,
                                 StackNotifications notifications) {
        this.dispatcher = dispatcher;
        this.waitConditionSignals = waitConditionSignals;
        waitConditionSignals.setWaitListener(executor);
        this.documents = documents;
        this.reads = reads;
        this.stackOutputRoles = stackOutputRoles;
        this.dynamicReferences = dynamicReferences;
        this.objectMapper = objectMapper;
        this.config = config;
        this.regionResolver = regionResolver;
        this.samTransformProcessor = new SamTransformProcessor(objectMapper);
        this.awsIncludeProcessor = new AwsIncludeProcessor(objectMapper, documents);
        this.clock = clock;
        this.eventPublisher = eventPublisher;
        this.notifications = notifications;
        // A stack is written before and after each of its resources, so a write must not cost every stored stack.
        this.stackBackend = storageFactory.create("cloudformation", "cloudformation-stacks.json",
                new TypeReference<Map<String, Stack>>() {}, WriteProfile.APPEND_HEAVY);
        this.exportBackend = storageFactory.create(
                "cloudformation", "cloudformation-exports.json", new TypeReference<Map<String, String>>() {});
    }

    @PostConstruct
    void loadPersistedState() {
        for (AccountEntry<String> entry : exportBackend.scanAllAccountEntries(k -> true)) {
            exports.put(accountExportKey(entry.accountId(), entry.key()), entry.value());
        }
        for (AccountEntry<Stack> entry : stackBackend.scanAllAccountEntries(k -> true)) {
            Stack stack = entry.value();
            if (stack.getAccountId() == null) {
                stack.setAccountId(entry.accountId());
            }
            stacks.put(stackKey(stack.getAccountId(), stack.getStackName(), stack.getRegion()), stack);
            if ("UPDATE_ROLLBACK_FAILED".equals(stack.getStatus())
                    || "UPDATE_ROLLBACK_IN_PROGRESS".equals(stack.getStatus())) {
                // A failed export write can leave the index behind the stack that ListExports serves.
                // Imports must read the same values until ContinueUpdateRollback repairs the index.
                stack.exportsSnapshot().forEach((name, value) ->
                        exports.put(accountExportKey(stack.getAccountId(), exportKey(stack.getRegion(), name)), value));
            }
        }
        if (!stacks.isEmpty() || !exports.isEmpty()) {
            LOG.infov("Loaded {0} CloudFormation stack(s) and {1} export(s) from storage",
                    stacks.size(), exports.size());
        }
        settleInterruptedOperations();
    }

    /**
     * Has the container create this service, which loads the stacks and takes up what a stopped process left
     * unfinished, instead of the first CloudFormation request.
     */
    void start() {
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    private void persistStack(Stack stack) {
        String accountId = ownerAccount(stack);
        stack.setAccountId(accountId);
        stackBackend.putForAccount(accountId, stackStorageKey(stack.getStackName(), stack.getRegion()), stack);
    }

    /**
     * Stores how far the running operation is, so that a Floci that is killed finds what the operation had made once it
     * starts again. A failure to store it does not fail the resource: the operation's next write stores it too.
     */
    private void persistProgress(Stack stack) {
        try {
            persistStack(stack);
        } catch (RuntimeException e) {
            LOG.warnv("Could not store the progress of stack {0}: {1}", stack.getStackName(), e.getMessage());
        }
    }

    private void unpersistStack(String accountId, String stackName, String region) {
        stackBackend.deleteForAccount(accountId, stackStorageKey(stackName, region));
    }

    private String ownerAccount(Stack stack) {
        // Persisted stacks are assigned their storage partition's account during startup. The
        // default is only a compatibility attribution for transient ownerless fixtures created
        // directly by callers of the service.
        return stack.getAccountId() != null ? stack.getAccountId() : config.defaultAccountId();
    }

    private String currentAccount() {
        return regionResolver.getAccountId();
    }

    /**
     * Sets a stack's termination protection (CloudFormation {@code UpdateTerminationProtection}).
     * Returns the stack so the caller can echo its {@code StackId}.
     */
    public Stack updateTerminationProtection(String stackName, boolean enabled, String region) {
        Stack stack = getStackOrThrow(stackName, region);
        stacks.compute(stackKey(ownerAccount(stack), stack.getStackName(), region), (key, existing) -> {
            stack.setEnableTerminationProtection(enabled);
            return existing;
        });
        persistStack(stack);
        return stack;
    }

    public void clearProtectionAfterRejectedCreate(String stackName, ChangeSet initial, String region) {
        String accountId = currentAccount();
        stacks.computeIfPresent(stackKey(accountId, stackName, region), (key, stack) -> {
            ChangeSet current = stack.getChangeSets().get(initial.getChangeSetName());
            if (stack.getStackId().equals(initial.getStackId())
                    && "REVIEW_IN_PROGRESS".equals(stack.getStatus())
                    && (current == null && stack.getChangeSets().isEmpty()
                            || current != null && current.getChangeSetId().equals(initial.getChangeSetId())
                            && ("AVAILABLE".equals(current.getExecutionStatus())
                                    || "UNAVAILABLE".equals(current.getExecutionStatus())))
                    && !runningExecutions.containsKey(stack.getStackId())) {
                stack.setEnableTerminationProtection(false);
                // Keep this rare rejection cleanup ordered before a concurrent delete unpersists it.
                persistStack(stack);
            }
            return stack;
        });
    }

    // ── Stack policy ──────────────────────────────────────────────────────────

    /**
     * Stores a stack's policy (CloudFormation {@code SetStackPolicy}). The checks run in AWS's order:
     * the stack's name, the policy source, the stack, the stack's state, then the policy itself.
     */
    public void setStackPolicy(String stackName, String body, String url, String region) {
        validateStackName(stackName);
        if (isNullOrEmpty(body) && isNullOrEmpty(url)) {
            // AWS's own spelling.
            throw new AwsException("ValidationError", "Ether StackPolicyURL or StackPolicyBody must be specified.", 400);
        }
        rejectBothPolicySources(body, url);
        Stack stack = stackForPolicy(stackName, region);
        refuseStackPolicyIn(stack);
        String policy = resolveStackPolicy(body, url, "", region);
        // Reading a StackPolicyURL takes time, so the state is checked again under the lock an
        // update or delete claims.
        stacks.compute(stackKey(ownerAccount(stack), stack.getStackName(), stack.getRegion()), (key, live) -> {
            refuseStackPolicyIn(stack);
            if (live != stack) {
                throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(stackName), 400);
            }
            stack.setStackPolicyBody(policy);
            // Persisted under the lock, so a delete that completes next cannot be undone by this write.
            persistStack(stack);
            return live;
        });
    }

    private void refuseStackPolicyIn(Stack stack) {
        String status = reportedStackStatus(stack);
        if (refusesUpdate(status) || "DELETE_COMPLETE".equals(status)) {
            throw new AwsException("ValidationError",
                    "SetStackPolicy cannot be called when stack is in the " + status + " state", 400);
        }
    }

    /** The stack's policy as it was submitted, or null when it has none. A deleted stack keeps it. */
    public String getStackPolicy(String stackName, String region) {
        validateStackName(stackName);
        return stackForPolicy(stackName, region).getStackPolicyBody();
    }

    /**
     * The policy a request supplies as {@code StackPolicyBody} or, read from S3, as
     * {@code StackPolicyURL}, or null when it supplies neither. {@code appliedWhen} completes AWS's
     * message for a policy that is not one. The check is structural: Floci stores a policy but does
     * not enforce it.
     */
    public String resolveStackPolicy(String body, String url, String appliedWhen, String region) {
        rejectBothPolicySources(body, url);
        if (isNullOrEmpty(body) && isNullOrEmpty(url)) {
            return null;
        }
        String policy = isNullOrEmpty(url) ? body : fetchTemplateFromS3(url, region);
        if (!isStackPolicy(policy)) {
            throw new AwsException("ValidationError",
                    "Error validating stack policy" + appliedWhen + ": Invalid stack policy", 400);
        }
        return policy;
    }

    private static void rejectBothPolicySources(String body, String url) {
        if (!isNullOrEmpty(body) && !isNullOrEmpty(url)) {
            throw new AwsException("ValidationError", "You cannot specify both StackPolicyURL and StackPolicyBody", 400);
        }
    }

    private Stack stackForPolicy(String stackName, String region) {
        Stack stack = resolveStackForDescribe(stackName, region);
        if (stack == null) {
            throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(stackName), 400);
        }
        return stack;
    }

    /**
     * A JSON object that is empty or has a {@code Statement}: one statement object or a non-empty
     * array of them, each with an Allow or Deny {@code Effect} and not both {@code Action} and
     * {@code NotAction}. These are the shapes AWS refuses as "Invalid stack policy".
     */
    private boolean isStackPolicy(String policy) {
        JsonNode root;
        try {
            root = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(policy);
        } catch (JacksonException e) {
            return false;
        }
        if (root == null || !root.isObject()) {
            return false;
        }
        if (root.isEmpty()) {
            return true;
        }
        JsonNode statements = root.path("Statement");
        if (statements.isObject()) {
            return isPolicyStatement(statements);
        }
        if (!statements.isArray() || statements.isEmpty()) {
            return false;
        }
        for (JsonNode statement : statements) {
            if (!isPolicyStatement(statement)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isPolicyStatement(JsonNode statement) {
        String effect = JsonNodes.asText(statement.path("Effect"));
        return ("Allow".equalsIgnoreCase(effect) || "Deny".equalsIgnoreCase(effect))
                && !(statement.has("Action") && statement.has("NotAction"));
    }

    private static boolean isNullOrEmpty(String value) {
        return value == null || value.isEmpty();
    }

    // ── DescribeStacks ────────────────────────────────────────────────────────

    /** A delete accepted during execution is visible while resource cleanup waits for the execution to finish. */
    String reportedStackStatus(Stack stack) {
        return deferredDeletes.containsKey(stack.getStackId()) ? "DELETE_IN_PROGRESS" : stack.getStatus();
    }

    public List<Stack> describeStacks(String stackName, String region) {
        return describeStacks(stackName, region, currentAccount());
    }

    public List<Stack> describeStacks(String stackName, String region, String accountId) {
        if (stackName != null && !stackName.isBlank()) {
            Stack stack = resolveStackForDescribe(stackName, region, accountId);
            if (stack == null) {
                throw new AwsException("ValidationError",
                        "Stack with id " + stackName + " does not exist", 400);
            }
            return List.of(stack);
        }
        return stacks.values().stream()
                .filter(s -> accountId.equals(ownerAccount(s)) && region.equals(s.getRegion()))
                .sorted(Comparator.comparing(Stack::getCreationTime))
                .toList();
    }

    /**
     * The id of the caller's stack, deleted ones included, that ran the operation or has the change set whose creation
     * it was; empty when there is none. Reads only.
     */
    public Optional<String> operationStackArn(String operationId, String region) {
        return Optional.ofNullable(findStackForOperation(operationId, region, currentAccount())).map(Stack::getStackId);
    }

    private Stack findStackForOperation(String operationId, String region, String accountId) {
        Instant current = now();
        return Stream.concat(stacks.values().stream(), deletedStacks.values().stream()
                        .filter(deleted -> !deleted.isExpired(current)).map(DeletedStackEntry::stack))
                .filter(stack -> accountId.equals(ownerAccount(stack)) && region.equals(stack.getRegion()))
                .filter(stack -> StackOperations.find(stack, operationId) != null)
                .findFirst().orElse(null);
    }

    /** The caller's stack holding this exact change-set ARN, or empty for any other selector. Reads only. */
    public Optional<String> changeSetStackArn(String changeSetArn, String region) {
        if (!AwsArnUtils.looksLikeArn(changeSetArn)) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(findStackForChangeSetArn(changeSetArn, region, currentAccount()))
                    .map(Stack::getStackId);
        } catch (AwsException invalidSelector) {
            return Optional.empty();
        }
    }

    /**
     * The id of the live stack a name or a stack id names in the caller's account and the Region, its ARN with the id
     * CloudFormation minted, which IAM checks a request naming the stack on; empty when there is none. Reads only.
     */
    public Optional<String> stackArn(String stackNameOrArn, String region) {
        return Optional.ofNullable(resolveStack(stackNameOrArn, region, currentAccount())).map(Stack::getStackId);
    }

    /**
     * The tags of the live stack, or of the change set, stored under {@code arn} in the account and Region the ARN
     * names, by key, which IAM gives a resource-tag condition; empty when there is none. Reads only, matching the
     * stack's id or the change set's on the whole ARN.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cloudformation")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        if (resource.startsWith(CloudFormationResourceType.STACK.prefix())) {
            Stack stack = resolveStack(arn, parsed.region(), parsed.accountId());
            return stack != null && arn.equals(stack.getStackId()) ? stack.tagsSnapshot() : Map.of();
        }
        if (!resource.startsWith(CloudFormationResourceType.CHANGE_SET.prefix())) {
            return Map.of();
        }
        try {
            Stack stack = findStackForChangeSetArn(arn, parsed.region(), parsed.accountId());
            ChangeSet changeSet = stack == null ? null
                    : stack.getChangeSets().get(resolveChangeSetName(arn, parsed.region(), parsed.accountId()));
            return changeSet == null || changeSet.getTags() == null ? Map.of() : Map.copyOf(changeSet.getTags());
        } catch (AwsException expected) {
            return Map.of();
        }
    }

    /**
     * The stack's current parameter values, or an empty map if it does not exist (yet). Used to
     * resolve {@code UsePreviousValue} on an update before the stack lookup that
     * {@code createChangeSet}/{@code executeChangeSet} would otherwise perform.
     */
    public Map<String, String> currentParameters(String stackName, String region) {
        Stack stack = resolveStack(stackName, region);
        return stack != null ? stack.parametersSnapshot() : Map.of();
    }

    /**
     * The status of a stack, or {@code null} when no stack of that name exists in the region.
     * Unlike {@link #describeStacks}, asking about a stack that is not there is not an error:
     * StackSet deployment uses this to decide what to do with an instance before it acts on it.
     */
    String stackStatus(String stackName, String region) {
        return stackStatus(stackName, region, currentAccount());
    }

    String stackStatus(String stackName, String region, String accountId) {
        Stack stack = resolveStack(stackName, region, accountId);
        return stack != null ? reportedStackStatus(stack) : null;
    }

    private static boolean isBeingDeleted(String status) {
        return "DELETE_IN_PROGRESS".equals(status) || "DELETE_COMPLETE".equals(status);
    }

    private static boolean deletionPreventsUpdate(String status) {
        return isBeingDeleted(status) || "DELETE_FAILED".equals(status);
    }

    /**
     * Whether the stack status prevents starting an update.
     *
     * <p>A status ending in {@code _IN_PROGRESS} says an operation owns the stack: a create, an
     * update, a rollback or the cleanup phase of a committed update. AWS refuses to start a second
     * one over it. A phase whose process is gone is settled as the stacks are loaded
     * ({@link #settleInterruptedOperations}); one that failed to end leaves only DeleteStack. Refusing
     * keeps every abandoned phase out of the next update's transaction.
     *
     * <p>{@code ROLLBACK_COMPLETE} is terminal for a different reason: a create that failed rolled
     * its resources back, so the stack holds the name and nothing else, and only DeleteStack frees
     * it. The CDK CLI keys on this state and tells the user to delete the stack; a client that is
     * accepted here instead proceeds against a stack AWS would have rejected. It is matched exactly
     * rather than by suffix, because {@code UPDATE_ROLLBACK_COMPLETE} ends the same way and is a
     * perfectly updatable stack: it is where an update that failed and rolled back settles, and
     * retrying the update is how it is repaired.
     *
     * <p>{@code UPDATE_ROLLBACK_FAILED} is refused because the rollback of the last update left
     * resources in an unknown state, and an update would build on them. ContinueUpdateRollback
     * finishes that rollback, and DeleteStack removes the stack; both stay allowed.
     * A stack in {@code DELETE_FAILED} can retry deletion, including with retained resources.
     */
    static boolean refusesUpdate(String status) {
        return status != null
                && (status.endsWith("_IN_PROGRESS") || "ROLLBACK_COMPLETE".equals(status)
                        || "UPDATE_ROLLBACK_FAILED".equals(status) || "IMPORT_ROLLBACK_FAILED".equals(status)
                        || "DELETE_FAILED".equals(status));
    }

    /**
     * Validates the template source of an {@code UpdateStack} or {@code CreateChangeSet} request:
     * {@code UsePreviousTemplate} excludes {@code TemplateBody} and {@code TemplateURL}, and
     * without it one of the two is required.
     */
    public void validateTemplateSource(String templateBody, String templateUrl, boolean usePreviousTemplate) {
        boolean hasTemplate = (templateBody != null && !templateBody.isBlank())
                || (templateUrl != null && !templateUrl.isBlank());
        if (usePreviousTemplate && hasTemplate) {
            throw new AwsException("ValidationError",
                    "UsePreviousTemplate cannot be specified together with TemplateBody or TemplateURL", 400);
        }
        if (!usePreviousTemplate && !hasTemplate) {
            throw new AwsException("ValidationError",
                    "Either Template URL or Template Body must be specified.", 400);
        }
    }

    private static String previousTemplateOf(Stack stack) {
        return stack.getOriginalTemplateBody() != null
                ? stack.getOriginalTemplateBody()
                : stack.getTemplateBody();
    }

    // ── CreateChangeSet ───────────────────────────────────────────────────────

    public ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                     String templateBody, String templateUrl,
                                     Map<String, String> parameters, List<String> capabilities,
                                     Map<String, String> tags, String region) {
        return createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl,
                parameters, capabilities, tags, region, regionResolver.getAccountId(), false, false, null);
    }

    public ChangeSet createChangeSetForCreateStack(String stackName, String changeSetName,
                                                   String templateBody, String templateUrl,
                                                   Map<String, String> parameters, List<String> capabilities,
                                                   Map<String, String> tags, String region, String roleArn,
                                                   boolean enableTerminationProtection, String stackPolicy) {
        return createChangeSet(stackName, changeSetName, "CREATE", templateBody, templateUrl,
                parameters, capabilities, tags, region, currentAccount(), false, false,
                roleArn, List.of(), enableTerminationProtection, stackPolicy);
    }

    /**
     * Creates a StackSet instance's change set in {@code accountId}, as the instance. A condition using
     * {@code AWS::AccountId} is preflighted against the same target account the execution will use;
     * otherwise a resource that is active in the target account is wrongly seen as excluded and its
     * dependents fail with a spurious "Unresolved resource dependencies" error. The SSM parameters it
     * reads are those of {@code accountId}, read as its execution role ({@link #asStackSetInstance}).
     */
    public ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                     String templateBody, String templateUrl,
                                     Map<String, String> parameters, List<String> capabilities,
                                     Map<String, String> tags, String region, String accountId) {
        return createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl, parameters,
                capabilities, tags, region, accountId, StackSetRoles.DEFAULTS);
    }

    /** As above, for an instance of a StackSet that deploys as {@code roles}. */
    public ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                     String templateBody, String templateUrl,
                                     Map<String, String> parameters, List<String> capabilities,
                                     Map<String, String> tags, String region, String accountId,
                                     StackSetRoles roles) {
        return asStackSetInstance(accountId, region, roles, () -> createChangeSet(stackName, changeSetName,
                changeSetType, templateBody, templateUrl, parameters, capabilities, List.of(), tags, region, accountId,
                false, false, null, List.of(), false, false, null, ChangeSetOptions.OF_STACK_SET));
    }

    /**
     * Runs a StackSet instance's work as the instance, not as the administrator who asked for it: in the target account,
     * which holds the SSM parameters and secrets the instance reads, and as the target account's execution role
     * ({@link GetStackOutputRoleAuthorizer#stackSetInstanceIdentity}), which decides those reads and what the instance
     * may make there. The change set the instance executes captures that identity, so its dynamic references are read
     * as the role too.
     */
    private <T> T asStackSetInstance(String accountId, String region, StackSetRoles roles, Supplier<T> work) {
        ExecutionIdentity instance = stackOutputRoles.stackSetInstanceIdentity(accountId,
                AwsRegions.partitionFor(region), region, operationCaller(currentAccount(), region), roles);
        return RequestScopes.callAs(accountId, region, () -> CloudFormationExecutionScope.call(instance, work));
    }

    /**
     * Why CloudFormation cannot act as the roles of a StackSet for its instance in {@code accountId}, if so
     * ({@link GetStackOutputRoleAuthorizer#stackSetRoleRefusal}).
     */
    Optional<String> stackSetRoleRefusal(String accountId, String region, StackSetRoles roles) {
        return stackOutputRoles.stackSetRoleRefusal(accountId, AwsRegions.partitionFor(region), region,
                operationCaller(currentAccount(), region), roles);
    }

    /**
     * Serves {@code request}, which a service makes as {@code roleArn} and not with a signed request of its own
     * ({@link GetStackOutputRoleAuthorizer#serviceCaller}), as a request of that role: a stack operation it starts
     * that has no service role runs with the role's permissions.
     */
    <T> T servedAsRole(String roleArn, String region, Supplier<T> request) {
        return CloudFormationExecutionScope.call(
                stackOutputRoles.serviceCaller(roleArn, AwsRegions.partitionFor(region)), request);
    }

    /** Who an operation on a stack is made for: the identity it runs as when it runs as one, else its request's caller. */
    private ExecutionIdentity operationCaller(String accountId, String region) {
        String partition = AwsRegions.partitionFor(region);
        return CloudFormationExecutionScope.checked()
                .orElseGet(() -> stackOutputRoles.captureCaller(accountId, partition));
    }

    /**
     * The permissions boundary the delegation of whoever an operation is made for puts on the roles it makes or
     * changes, the partner guide limiting roles "created or managed through temporary access"; null for any other
     * caller.
     */
    String delegatedRoleBoundary(String region) {
        return roleBoundary(operationCaller(currentAccount(), region));
    }

    private static String roleBoundary(ExecutionIdentity caller) {
        return caller == null ? null : caller.roleBoundaryArn();
    }

    /**
     * Has {@code stack} carry {@code boundaryArn}, for the operation just claimed and those after it, or what it
     * carries already where that is null, and returns {@code identity} with it. Provisioning runs after the request, so
     * a role has the boundary from the stack, and one of a stack set the operation makes from the identity.
     */
    private static ExecutionIdentity capRoles(Stack stack, String boundaryArn, ExecutionIdentity identity) {
        if (boundaryArn != null) {
            stack.setDelegatedRoleBoundaryArn(boundaryArn);
        }
        return identity == null ? null : identity.withRoleBoundary(stack.getDelegatedRoleBoundaryArn());
    }

    private ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                      String templateBody, String templateUrl,
                                      Map<String, String> parameters, List<String> capabilities,
                                      Map<String, String> tags, String region, String accountId,
                                      boolean attachToReviewInProgressStack, boolean fromPreviousTemplate,
                                      String roleArn) {
        return createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl,
                parameters, capabilities, tags, region, accountId, attachToReviewInProgressStack,
                fromPreviousTemplate, roleArn, List.of());
    }

    public ChangeSet createChangeSetForCreateStack(String stackName, String changeSetName,
                                                  String templateBody, String templateUrl,
                                                  Map<String, String> parameters, List<String> capabilities,
                                                  Map<String, String> tags, String region,
                                                  boolean enableTerminationProtection) {
        return createChangeSetForCreateStack(stackName, changeSetName, templateBody, templateUrl,
                parameters, capabilities, tags, region, null, enableTerminationProtection);
    }

    public ChangeSet createChangeSetForCreateStack(String stackName, String changeSetName,
                                                  String templateBody, String templateUrl,
                                                  Map<String, String> parameters, List<String> capabilities,
                                                  Map<String, String> tags, String region, String roleArn,
                                                  boolean enableTerminationProtection) {
        return createChangeSet(stackName, changeSetName, "CREATE", templateBody, templateUrl,
                parameters, capabilities, tags, region, currentAccount(), false, false,
                roleArn, List.of(), enableTerminationProtection);
    }

    private ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                      String templateBody, String templateUrl,
                                      Map<String, String> parameters, List<String> capabilities,
                                      Map<String, String> tags, String region, String accountId,
                                      boolean attachToReviewInProgressStack, boolean fromPreviousTemplate,
                                      String roleArn, List<ResourceToImport> resourcesToImport) {
        return createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl,
                parameters, capabilities, tags, region, accountId, attachToReviewInProgressStack,
                fromPreviousTemplate, roleArn, resourcesToImport, false);
    }

    private ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                      String templateBody, String templateUrl,
                                      Map<String, String> parameters, List<String> capabilities,
                                      Map<String, String> tags, String region, String accountId,
                                      boolean attachToReviewInProgressStack, boolean fromPreviousTemplate,
                                      String roleArn, List<ResourceToImport> resourcesToImport,
                                      boolean enableTerminationProtection) {
        return createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl,
                parameters, capabilities, tags, region, accountId, attachToReviewInProgressStack,
                fromPreviousTemplate, roleArn, resourcesToImport, enableTerminationProtection, null);
    }

    public ChangeSet createChangeSetFromPreviousTemplate(
            String stackName,
            String changeSetName,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            String stackPolicy) {
        return createChangeSetFromPreviousTemplate(
                        stackName, changeSetName, parameters,
                        capabilities, resourceTypes, tags,
                        region, null, stackPolicy, ChangeSetOptions.NONE);
    }

    public ChangeSet createChangeSetFromPreviousTemplate(
            String stackName,
            String changeSetName,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            String roleArn,
            String stackPolicy,
            ChangeSetOptions options) {
        return createChangeSetFromPreviousTemplate(
                        stackName, changeSetName, parameters,
                        capabilities, resourceTypes, tags,
                        region, roleArn, "UPDATE",
                        List.of(), false, false, stackPolicy, options);
    }

     ChangeSet createChangeSetForRequestUsingPreviousTemplate(
            String stackName,
            String changeSetName,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region) {
        return createChangeSetForRequestUsingPreviousTemplate(
                        stackName, changeSetName, parameters,
                        capabilities, resourceTypes, tags,
                        region, null, "UPDATE",
                        List.of(), false, ChangeSetOptions.NONE);
    }

     ChangeSet createChangeSetForRequestUsingPreviousTemplate(
            String stackName,
            String changeSetName,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            String roleArn,
            String changeSetType,
            List<ResourceToImport> resourcesToImport,
            boolean disableValidation,
            ChangeSetOptions options) {
        return createChangeSetFromPreviousTemplate(
                        stackName, changeSetName, parameters,
                        capabilities, resourceTypes, tags,
                        region, roleArn, changeSetType,
                        resourcesToImport, true, disableValidation, null, options);
    }

    /**
     * Creates a change set from the template the stack currently holds, as submitted
     * rather than SAM- or Include-expanded, so executing it keeps {@code GetTemplate}'s Original
     * stage intact. The template is read outside the stack's lock, so the change set is only
     * recorded if no other update replaced it in the meantime; otherwise it is read again.
     */
    private ChangeSet createChangeSetFromPreviousTemplate(
            String stackName,
            String changeSetName,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            String roleArn,
            String changeSetType,
            List<ResourceToImport> resourcesToImport,
            boolean explicitChangeSet,
            boolean disableValidation,
            String stackPolicy,
            ChangeSetOptions options) {
        String accountId = currentAccount();
        return createChangeSetAgainstCurrentStack(stackName, () -> {
            String previousTemplate = previousTemplateOf(getStackOrThrow(stackName, region, accountId));
            return createChangeSet(stackName, changeSetName, changeSetType, previousTemplate, null,
                    parameters, capabilities, resourceTypes, tags, region, accountId, explicitChangeSet, true,
                    roleArn, resourcesToImport, false, disableValidation, stackPolicy, options);
        });
    }

    public ChangeSet createChangeSetForCreateStack(
            String stackName,
            String changeSetName,
            String templateBody,
            String templateUrl,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            boolean enableTerminationProtection,
            String stackPolicy) {
        return createChangeSetForCreateStack(
                        stackName, changeSetName, templateBody,
                        templateUrl, parameters, capabilities,
                        resourceTypes, tags, region,
                        null, enableTerminationProtection, stackPolicy, ChangeSetOptions.NONE);
    }

    public ChangeSet createChangeSetForCreateStack(
            String stackName,
            String changeSetName,
            String templateBody,
            String templateUrl,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            String roleArn,
            boolean enableTerminationProtection,
            String stackPolicy,
            ChangeSetOptions options) {
        return createChangeSet(
                        stackName, changeSetName, "CREATE",
                        templateBody, templateUrl, parameters,
                        capabilities, resourceTypes, tags,
                        region, currentAccount(), false,
                        false, roleArn, List.of(),
                        enableTerminationProtection, false, stackPolicy, options);
    }

    public ChangeSet createChangeSetForUpdateStack(
            String stackName,
            String changeSetName,
            String templateBody,
            String templateUrl,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            String stackPolicy) {
        return createChangeSetForUpdateStack(
                        stackName, changeSetName, templateBody,
                        templateUrl, parameters, capabilities,
                        resourceTypes, tags, region,
                        null, stackPolicy, ChangeSetOptions.NONE);
    }

    public ChangeSet createChangeSetForUpdateStack(
            String stackName,
            String changeSetName,
            String templateBody,
            String templateUrl,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            String roleArn,
            String stackPolicy,
            ChangeSetOptions options) {
        return createChangeSet(
                        stackName, changeSetName, "UPDATE",
                        templateBody, templateUrl, parameters,
                        capabilities, resourceTypes, tags,
                        region, currentAccount(), false,
                        false, roleArn, List.of(),
                        false, false, stackPolicy, options);
    }

    /**
     * Entry point for the {@code CreateChangeSet} operation itself, as opposed to the change sets
     * {@code CreateStack}/{@code UpdateStack}/StackSet deployment create internally and execute
     * immediately.
     *
     * <p>The difference matters for exactly one case: a CREATE change set is allowed to attach to a
     * stack already sitting in {@code REVIEW_IN_PROGRESS}, because that status means "a CREATE
     * change set was created here and nobody has executed it yet" - the stack is a placeholder, not
     * a deployment. {@code aws cloudformation deploy} and SAM rely on this: {@code has_stack} in the
     * AWS CLI's deployer treats a {@code REVIEW_IN_PROGRESS} stack as nonexistent and sends a second
     * CREATE change set against it, which real CloudFormation accepts. Routing that exemption
     * through a separate entry point rather than the shared one keeps it off the implicit callers,
     * where a stack is only ever momentarily {@code REVIEW_IN_PROGRESS} - between {@link #newStack}
     * and the execute that immediately follows - and treating that window as reusable would let two
     * racing {@code CreateStack} requests both provision the same template.
     */
    public ChangeSet createChangeSetForRequest(
            String stackName,
            String changeSetName,
            String changeSetType,
            String templateBody,
            String templateUrl,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region) {
        return createChangeSetForRequest(
                        stackName, changeSetName, changeSetType,
                        templateBody, templateUrl, parameters,
                        capabilities, resourceTypes, tags,
                        region, null, List.of(), false, ChangeSetOptions.NONE);
    }

    public ChangeSet createChangeSetForRequest(
            String stackName,
            String changeSetName,
            String changeSetType,
            String templateBody,
            String templateUrl,
            Map<String, String> parameters,
            List<String> capabilities,
            List<String> resourceTypes,
            Map<String, String> tags,
            String region,
            String roleArn,
            List<ResourceToImport> resourcesToImport,
            boolean disableValidation,
            ChangeSetOptions options) {
        String accountId = currentAccount();
        return createChangeSetAgainstCurrentStack(stackName, () -> createChangeSet(stackName, changeSetName,
                changeSetType, templateBody, templateUrl, parameters, capabilities, resourceTypes, tags, region,
                accountId, true, false, roleArn, resourcesToImport, false, disableValidation, null, options));
    }

    private static boolean isExecuted(ChangeSet changeSet) {
        return changeSet.getExecutionStatus() != null && changeSet.getExecutionStatus().startsWith("EXECUTE_");
    }

    /**
     * Whether a CreateChangeSet is the one that made {@code former} again. One that brings another template, other
     * parameters or another token under its name is refused, as the {@code aws-emulator-evaluation-suite} records it.
     * Without a token an equal one makes the change set anew.
     */
    private static boolean isRepeated(ChangeSet former, String clientToken, String template,
                                      Map<String, String> parameters) {
        String mismatch = !Objects.equals(former.getClientToken(), clientToken) ? "ClientToken"
                : !Objects.equals(former.getTemplateBody(), template) ? "Template"
                : !Objects.equals(Objects.requireNonNullElse(former.getParameters(), Map.of()),
                        Objects.requireNonNullElse(parameters, Map.of())) ? "Parameters" : null;
        if (mismatch != null) {
            throw new AwsException("AlreadyExistsException", "ChangeSet " + former.getChangeSetName()
                    + " cannot be created due to a mismatch with existing attribute " + mismatch, 400);
        }
        return clientToken != null;
    }

    static ChangeSet createChangeSetAgainstCurrentStack(String stackName, Supplier<ChangeSet> attempt) {
        for (int i = 0; i < MAX_CHANGE_SET_CREATION_ATTEMPTS; i++) {
            ChangeSet created = attempt.get();
            if (created != null) {
                return created;
            }
        }
        throw new AwsException("ServiceUnavailable",
                "Stack " + stackName + " changed while creating the change set. Retry the request.", 503);
    }

    private ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                      String templateBody, String templateUrl,
                                      Map<String, String> parameters, List<String> capabilities,
                                      Map<String, String> tags, String region, String accountId,
                                      boolean attachToReviewInProgressStack, boolean fromPreviousTemplate,
                                      String roleArn, List<ResourceToImport> resourcesToImport,
                                      boolean enableTerminationProtection, String stackPolicy) {
        return createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl,
                parameters, capabilities, List.of(), tags, region, accountId, attachToReviewInProgressStack,
                fromPreviousTemplate, roleArn, resourcesToImport, enableTerminationProtection, false, stackPolicy,
                ChangeSetOptions.NONE);
    }

    private ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                      String templateBody, String templateUrl,
                                      Map<String, String> parameters, List<String> capabilities, List<String> resourceTypes,
                                      Map<String, String> tags, String region, String accountId,
                                      boolean explicitChangeSet, boolean fromPreviousTemplate,
                                      String roleArn, List<ResourceToImport> resourcesToImport,
                                      boolean enableTerminationProtection, boolean disableValidation,
                                      String stackPolicy, ChangeSetOptions options) {
        String resolvedTemplate = resolveTemplate(templateBody, templateUrl, region);
        JsonNode submitted = readTemplateWithoutNulls(resolvedTemplate);
        boolean isCreateType = "CREATE".equalsIgnoreCase(changeSetType);
        boolean isImportType = "IMPORT".equalsIgnoreCase(changeSetType);
        // The change sets of CreateStack and UpdateStack are validated as they run.
        boolean validates = explicitChangeSet && !isImportType && !disableValidation;
        if (isImportType && resourcesToImport.isEmpty()) {
            throw importValidation("ResourcesToImport is required for an IMPORT change set");
        }
        if (!isImportType && !resourcesToImport.isEmpty()) {
            throw importValidation("ResourcesToImport is valid only for an IMPORT change set");
        }
        // An update names its stack by name or stack ID; the map is keyed by name. One that names no
        // live stack is keyed as given, so it lands in the missing-stack branch below.
        Stack live = isCreateType ? null : resolveStack(stackName, region, accountId);
        boolean needsPlaceholder = isCreateType || isImportType && live == null;

        // Ahead of the transform and the preflight below, which both read the parameter values. A
        // request the claim below refuses for its stack alone (an update of a stack that is missing
        // or cannot be updated, a create over a name in use) gets that refusal instead: there is no
        // deployed value for its UsePreviousValue to keep.
        Stack named = isCreateType ? stacks.get(stackKey(accountId, stackName, region)) : live;
        // The template of a stack set was checked with the set. One that the stack has already is not refused again.
        boolean isTemplateKept = fromPreviousTemplate || options.isOfStackSet()
                || live != null && resolvedTemplate.equals(previousTemplateOf(live));
        if (!isTemplateKept) {
            CloudFormationTemplateRules.require(submitted);
        }
        String namedStatus = named == null ? null : reportedStackStatus(named);
        boolean refusedForItsStack = isCreateType
                ? named != null && !(explicitChangeSet && "REVIEW_IN_PROGRESS".equals(namedStatus))
                : named == null ? !isImportType
                : "DELETE_COMPLETE".equals(namedStatus)
                        || refusesUpdate(namedStatus)
                        && !(isImportType && "REVIEW_IN_PROGRESS".equals(namedStatus));
        Optional<AwsException> refusedForItsParameters = options.isOfStackSet()
                ? missingParameters(declaredParameters(submitted), resolveDefaultParameters(submitted, parameters))
                : parameterRefusal(submitted, parameters, isCreateType ? null : named, false);
        if (!refusedForItsStack && refusedForItsParameters.isPresent()) {
            throw refusedForItsParameters.get();
        }

        // The preflight evaluates AWS::StackName and AWS::StackId as the execution will: an update
        // or a create attaching to a placeholder against that stack, any other create against the
        // id it is given below, allocated now. A create over a name in use is checked as that new
        // stack, never as the stack holding the name; an update of a missing stack, refused below,
        // with the name it gave and an empty id.
        boolean attaches = (isCreateType || isImportType) && named != null && !refusedForItsStack;
        String createdStackId = needsPlaceholder && !attaches ? newStackId(stackName, region, accountId) : null;
        Stack identity = isCreateType ? (attaches ? named : null) : live;
        String preflightStackName = identity != null ? identity.getStackName() : stackName;
        String preflightStackId = identity != null ? identity.getStackId()
                : createdStackId != null ? createdStackId : "";
        stackOutputRoles.validateExecutionRole(roleArn, accountId, preflightStackId,
                AwsRegions.partitionFor(region));
        // Kept with the change set, which another caller may execute.
        String roleBoundaryArn = roleBoundary(operationCaller(accountId, region));

        // Read here with the parameters given, for the change set of a create or an update too: what is prepared below
        // and deployed later is the snippet that the request names.
        ChangeSetIncludes includes = captureChangeSetIncludes(submitted, parameters, region, accountId,
                preflightStackName, preflightStackId);
        String previewBody = includes.body() != null ? includes.body() : resolvedTemplate;
        PreparedChangeSetTemplate processedTemplate = includes.failureReason() != null
                ? new PreparedChangeSetTemplate(null, includes.failureReason())
                : prepareChangeSetTemplate(stackName, previewBody, parameters, region, live);

        if (includes.failureReason() == null) {
            validateGetStackOutputPlacement(previewBody, parameters, preflightStackName, preflightStackId,
                    region, accountId);
        }
        if (!isTemplateKept) {
            CloudFormationTemplateRules.requireDeployable(submitted);
        }
        validateResourceDependencies(resolvedTemplate, parameters, preflightStackName, preflightStackId,
                region, accountId);
        Optional<String> changedTypes = live == null || isImportType || refusedForItsStack
                || processedTemplate.failureReason() != null ? Optional.empty()
                : changedTypes(live, processedTemplate.body(), parameters, region, accountId);
        // The call answers it, unless a transform made the template: then it is the change set that fails. For a stack
        // set it always is, so that one instance fails and not the call.
        if (changedTypes.isPresent() && !options.isOfStackSet()
                && (!explicitChangeSet || processedTemplate.body().equals(resolvedTemplate))) {
            throw new AwsException("ValidationError", changedTypes.get(), 400);
        }
        PreparedChangeSetTemplate preparedTemplate = changedTypes
                .map(reason -> new PreparedChangeSetTemplate(null, reason)).orElse(processedTemplate);

        // A CREATE change set against a name that already has a stack of any status - including
        // ROLLBACK_COMPLETE - is a real conflict: AWS requires an explicit DeleteStack before a
        // name can be reused, even when the existing stack already failed to create (see #2207).
        //
        // The one exception is a stack in REVIEW_IN_PROGRESS, and only for the CreateChangeSet
        // operation itself (see createChangeSetForRequest): that status means a CREATE change set
        // exists but has never been executed, so the stack is a placeholder the next CREATE change
        // set attaches to rather than a deployment to conflict with. The AWS CLI's `deploy` and SAM
        // both depend on it - their has_stack treats REVIEW_IN_PROGRESS as nonexistent and sends a
        // second CREATE change set, which real CloudFormation accepts.
        //
        // The existence check and the insert must be one atomic operation: compute() holds the
        // map's per-key lock for the whole call, so two CreateStack requests racing for the same
        // unused name can no longer both see "absent" and then share whichever Stack
        // computeIfAbsent settled on - the second one now finds the first's stack already there
        // and throws, instead of both executing the template concurrently. That race is also why
        // the exemption above is scoped to the explicit operation: on the CreateStack path every
        // brand-new stack is REVIEW_IN_PROGRESS for the moment between newStack() and the execute
        // that follows it, so exempting the status outright would hand the racing request the same
        // stack and reopen exactly this hole.
        //
        // Recording the change set happens inside the same remapping function, for the same reason.
        // Stack#changeSets is a plain LinkedHashMap, so two requests that legitimately share one
        // stack - two UPDATE change sets on a live stack, or two CREATE change sets attaching to the
        // same REVIEW_IN_PROGRESS placeholder - would otherwise both write it after the per-key lock
        // was already released, losing an accepted change set or corrupting the map's links. Only
        // persistStack() stays outside: it is storage I/O, and compute()'s contract is that the
        // remapping function does short, non-blocking work.
        String canonicalStackName = live == null ? stackName : live.getStackName();
        // Whether the update has nothing to change is decided here, outside compute(): it reads
        // the captured transform result and resolves SSM parameters. Inside,
        // the verdict stands only if the stack still holds what it was reached against.
        DeployedState checked = isCreateType || live == null ? null : DeployedState.of(live);
        boolean unchangedWhenChecked = !isImportType && checked != null
                && preparedTemplate.failureReason() == null
                && (roleArn == null || roleArn.equals(live.getRoleArn()))
                && submitsWhatTheStackHas(live, preparedTemplate.body(), parameters, tags,
                        options.settings() == null ? live.getSettings() : options.settings().over(live.getSettings()),
                        region);
        ChangeSet[] created = new ChangeSet[1];
        StackEvent[] review = new StackEvent[1];
        boolean[] repeated = new boolean[1];
        boolean[] unchanged = new boolean[1];
        Stack stack = stacks.compute(stackKey(accountId, canonicalStackName, region), (k, existing) -> {
            if (explicitChangeSet && existing != named && !includes.equals(ChangeSetIncludes.NONE)) {
                // The stack changed while reading S3. Resolve any AWS::StackId in the location again.
                return existing;
            }
            Stack target;
            if (existing == null) {
                if (!isCreateType && !isImportType) {
                    throw noStackToUpdate(stackName, region, accountId);
                }
                // The id the preflight saw; a placeholder that left the map since then has none.
                target = newStack(stackName,
                        createdStackId != null ? createdStackId : newStackId(stackName, region, accountId),
                        region, accountId);
                target.setEnableTerminationProtection(enableTerminationProtection);
                if (tags != null) target.getTags().putAll(tags);
            } else {
                String status = reportedStackStatus(existing);
                boolean reusableReviewPlaceholder =
                        explicitChangeSet && "REVIEW_IN_PROGRESS".equals(status);
                if (isCreateType && !reusableReviewPlaceholder) {
                    throw new AwsException("AlreadyExistsException",
                            "Stack [" + stackName + "] already exists", 400);
                }
                // A name whose stack has finished deleting names no live stack, even before it leaves the
                // map, and neither does a stack ID that is not the live stack's.
                if (!isCreateType && !stackName.equals(existing.getStackId())
                        && ("DELETE_COMPLETE".equals(status) || AwsArnUtils.isArn(stackName))) {
                    throw noStackToUpdate(stackName, region, accountId);
                }
                // The message is the one real CloudFormation emits, down to its own "can not"
                // spelling and the stack id carried as "Stack:<arn>" with no space: clients match
                // on this string.
                if (!isCreateType && !(isImportType && reusableReviewPlaceholder)
                        && (refusesUpdate(status) || "DELETE_COMPLETE".equals(status))) {
                    throw cannotBeUpdated(existing.getStackId(), status);
                }
                if (fromPreviousTemplate && !Objects.equals(templateBody, previousTemplateOf(existing))) {
                    return existing;
                }
                target = existing;
                unchanged[0] = unchangedWhenChecked && existing == live
                        && checked.equals(DeployedState.of(existing));
            }

            // A stack can finish creating while preflight reads the template.
            if (refusedForItsParameters.isPresent()) {
                throw refusedForItsParameters.get();
            }
            if (explicitChangeSet) {
                ChangeSet former = target.getChangeSets().get(changeSetName);
                if (former != null && !isExecuted(former)
                        && isRepeated(former, options.clientToken(), resolvedTemplate, parameters)) {
                    created[0] = former;
                    repeated[0] = true;
                    return target;
                }
            }
            ChangeSet cs = new ChangeSet();
            if (existing == null && explicitChangeSet) {
                // SAM reads the placeholder event as soon as CreateChangeSet returns.
                review[0] = recordEvent(target, target.getStackName(), target.getStackId(),
                        STACK_TYPE, "REVIEW_IN_PROGRESS", USER_INITIATED);
                publish(target, review[0]);
            }

            cs.setCreationTime(now());
            cs.setChangeSetId(AwsArnUtils.Arn.of("cloudformation", region, accountId, CloudFormationResourceType.CHANGE_SET.prefix() + changeSetName + "/" + UUID.randomUUID()).toString());
            cs.setChangeSetName(changeSetName);
            cs.setStackName(canonicalStackName);
            cs.setStackId(target.getStackId());
            cs.setChangeSetType(changeSetType != null ? changeSetType : "UPDATE");
            if (explicitChangeSet) {
                cs.setCreation(StackOperation.begin(StackOperations.CREATE_CHANGESET, cs.getCreationTime()));
            }
            cs.setResourcesToImport(resourcesToImport);
            cs.setTemplateBody(resolvedTemplate);
            cs.setProcessedTemplateBody(preparedTemplate.body());
            cs.setRoleArn(roleArn);
            cs.setDelegatedRoleBoundaryArn(roleBoundaryArn);
            cs.setIncludedTemplateBody(includes.body());
            cs.setParameters(parameters);
            cs.setCapabilities(capabilities);
            cs.setResourceTypes(resourceTypes);
            cs.setTags(tags);
            cs.setSettings(options.settings());
            cs.setDeploymentConfig(options.deployment());
            cs.setDescription(options.description());
            cs.setOnStackFailure(options.onStackFailure());
            cs.setIncludeNestedStacks(options.includeNestedStacks());
            cs.setClientToken(options.clientToken());
            cs.setStackPolicyBody(stackPolicy);
            // A new stack policy alone is still an update.
            boolean newPolicy = stackPolicy != null && !stackPolicy.equals(target.getStackPolicyBody());
            if (preparedTemplate.failureReason() != null) {
                cs.setStatus("FAILED");
                cs.setExecutionStatus("UNAVAILABLE");
                cs.setStatusReason(preparedTemplate.failureReason());
            } else if (unchanged[0] && !newPolicy) {
                cs.setStatus("FAILED");
                cs.setExecutionStatus("UNAVAILABLE");
                cs.setStatusReason(NO_CHANGES_REASON);
            } else if (isImportType || validates) {
                cs.setStatus("CREATE_IN_PROGRESS");
                cs.setExecutionStatus("UNAVAILABLE");
            } else {
                cs.setStatus("CREATE_COMPLETE");
                cs.setExecutionStatus("AVAILABLE");
            }
            // No operation runs on a stack that takes a change set, and what this one records carries
            // no token: CreateChangeSet's ClientToken is not a ClientRequestToken.
            target.setClientRequestToken(null);
            target.getChangeSets().put(changeSetName, cs);
            created[0] = cs;
            return target;
        });

        if (created[0] != null && !repeated[0]) {
            if (review[0] != null && options.settings() != null && options.settings().notificationArns() != null) {
                // The stack itself has the topics once the change set runs.
                notifyTopics(stack, review[0], options.settings().notificationArns(),
                        changeSetIdentity(stack, created[0], region, accountId));
            }
            if (isImportType && !"FAILED".equals(created[0].getStatus())) {
                try {
                    PreparedImport prepared = prepareImport(stack, created[0], region, accountId,
                            changeSetIdentity(stack, created[0], region, accountId));
                    created[0].setImportPhysicalIds(prepared.physicalIds());
                    created[0].setStatus("CREATE_COMPLETE");
                    created[0].setExecutionStatus("AVAILABLE");
                } catch (AwsException failure) {
                    created[0].setStatus("FAILED");
                    created[0].setExecutionStatus("UNAVAILABLE");
                    created[0].setStatusReason(failure.getMessage());
                }
            } else if (validates && !"FAILED".equals(created[0].getStatus())) {
                validateChangeSet(stack, created[0], region, accountId);
            }
            if (explicitChangeSet) {
                created[0].getCreation().end(!"FAILED".equals(created[0].getStatus()), now());
            }
            persistStack(stack);
        }
        return created[0];
    }

    /** Settles a change set of the operation itself, whose execution does not validate again. */
    private void validateChangeSet(Stack stack, ChangeSet cs, String region, String accountId) {
        List<ValidationFinding> findings = List.of();
        try {
            Map<String, String> given = cs.getParameters() == null ? Map.of() : cs.getParameters();
            JsonNode template = mergeAwsIncludes(readTemplate(changeSetExecutionTemplate(cs)), given, region,
                    accountId, stack.getStackName(), stack.getStackId());
            if (samTransformProcessor.hasSamTransform(template)) {
                template = samTransformProcessor.expandSamTemplate(template,
                        samTransformParameters(template, given, region), aliasIds(stack),
                        regionResolver.partitionForRegion(region));
            }
            Map<String, String> parameters = withTopics(resolveSsmParameters(template,
                    resolveDefaultParameters(template, given), region), settingsWith(stack, cs));
            findings = earlyFindings(stack, template, parameters,
                    resolveConditions(template, parameters, stack, region, accountId),
                    cs.getTags() == null ? stack.tagsSnapshot().keySet() : cs.getTags().keySet(), region, accountId,
                    changeSetIdentity(stack, cs, region, accountId));
        } catch (AwsException unreadable) {
            // What keeps the template from being read fails its execution, as with the validation off.
            LOG.debugv("Change set {0} is not validated: {1}", cs.getChangeSetId(), unreadable.getMessage());
        }
        if (findings.isEmpty()) {
            cs.setStatus("CREATE_COMPLETE");
            cs.setExecutionStatus("AVAILABLE");
            return;
        }
        LOG.infov("Change set {0} failed validation: {1}", cs.getChangeSetId(), findings);
        cs.getCreation().setFindings(findings);
        cs.setStatusReason(CfnEarlyValidation.changeSetReason(findings));
        cs.setStatus("FAILED");
    }

    /** What the validation before an operation finds wrong with the resources of {@code template}. */
    private List<ValidationFinding> earlyFindings(Stack stack, JsonNode template, Map<String, String> parameters,
                                                  Map<String, Boolean> conditions, Set<String> tagKeys, String region,
                                                  String accountId, ExecutionIdentity identity) {
        JsonNode resources = template.path("Resources");
        Map<String, StackResource> held = stack.resourcesSnapshot();
        Map<String, String> physicalIds = new LinkedHashMap<>();
        Map<String, Map<String, String>> attributes = new LinkedHashMap<>();
        collectResourceReferences(held, physicalIds, attributes);
        CloudFormationTemplateEngine engine = deploymentEngine(stack, region, accountId, parameters, physicalIds,
                attributes, conditions, templateMappings(template), parameterTypes(template), resources, identity,
                false).withStackTagKeys(tagKeys);
        UnaryOperator<JsonNode> known = value -> isKnownBeforeProvisioning(value, resources, conditions, parameters)
                ? engine.resolveNode(value) : null;
        CfnEarlyValidation.TakenNames taken = (logicalId, resourceType, definition) -> {
            JsonNode properties = engine.omitNoValue(definition.path("Properties"));
            if (held.containsKey(logicalId) || !properties.isObject()) {
                return Optional.empty();
            }
            return dispatcher.existing(resourceType, new CfnKnownProperties(resourceType, properties, known),
                    properties, engine, region);
        };
        return CloudFormationExecutionScope.call(identity, () ->
                CfnEarlyValidation.findings(resources, conditions, parameters, taken, this::now));
    }

    /** The functions whose value neither the template nor its parameters say. */
    private static final Set<String> VALUES_FROM_OUTSIDE =
            Set.of("Fn::ImportValue", "Fn::GetStackOutput", "Fn::Transform");

    /**
     * Whether {@code value} is a literal, or put together from parameters and mappings only: not from a resource, an
     * export, another stack's output or a dynamic reference.
     */
    private boolean isKnownBeforeProvisioning(JsonNode value, JsonNode resources, Map<String, Boolean> conditions,
                                              Map<String, String> parameters) {
        if (readsFromOutside(value)) {
            return false;
        }
        boolean[] known = {true};
        visitResourceReads(value, conditions, false, (name, getAtt, subAttribute) -> {
            if (resources.has(name) || parameters.getOrDefault(name, "").contains("{{resolve:")) {
                known[0] = false;
            }
        });
        return known[0];
    }

    private static boolean readsFromOutside(JsonNode value) {
        if (value.isString()) {
            return JsonNodes.asText(value).contains("{{resolve:");
        }
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            if (VALUES_FROM_OUTSIDE.contains(member.getKey()) || readsFromOutside(member.getValue())) {
                return true;
            }
        }
        return value.isArray() && value.valueStream().anyMatch(CloudFormationService::readsFromOutside);
    }

    /** What {@link #submitsWhatTheStackHas} compares an update against. */
    private record DeployedState(String template, Map<String, String> parameters,
                                 Map<String, String> resolvedParameters, Map<String, String> tags, String roleArn) {
        static DeployedState of(Stack stack) {
            return new DeployedState(stack.getTemplateBody(), stack.parametersSnapshot(),
                    stack.resolvedParametersSnapshot(), stack.tagsSnapshot(), stack.getRoleArn());
        }
    }

    private static AwsException cannotBeUpdated(String stackId, String status) {
        return new AwsException("ValidationError", UPDATE_REFUSED.formatted(stackId, status), 400);
    }

    // AWS refuses a deleted stack's ID by its state, while a name, or an ID it never issued,
    // does not exist.
    private AwsException noStackToUpdate(String stackName, String region, String accountId) {
        Stack deleted = resolveDeletedStack(stackName, region, accountId);
        if (deleted != null) {
            return cannotBeUpdated(deleted.getStackId(), deleted.getStatus());
        }
        return new AwsException("ValidationError", "Stack with id " + stackName + " does not exist", 400);
    }

    /**
     * Whether an UPDATE has nothing to change: the template it submits comes to the same
     * {@link ComparedTemplate} as the stack's, with the values each is given, the stack's own tags
     * or none are sent, and the stack has no nested stack. CloudFormation then answers "No updates
     * are to be performed." A new Description, Metadata, Rules or an unused parameter, mapping or
     * condition is therefore not an update, while a change to an active output is, as on AWS. Neither is
     * unchanged a stack whose create or last update failed, or one still missing a resource, which an update creates.
     */
    private boolean submitsWhatTheStackHas(Stack stack, String templateBody, Map<String, String> parameters,
                                           Map<String, String> tags, StackSettings settings, String region) {
        if (stack.getTemplateBody() == null || templateBody == null || isLeftFailed(stack)) {
            return false;
        }
        Map<String, String> given = parameters == null ? Map.of() : parameters;
        JsonNode template = expandedUpdateTemplate(stack, templateBody, given, region);
        if (template == null) {
            return false;
        }
        requireDefinedDependencies(template.path("Resources"));

        // An update that omits tags keeps the deployed tags. An empty set removes them.
        if (tags != null && !tags.equals(stack.tagsSnapshot())) {
            return false;
        }
        JsonNode deployedTemplate = parsedOrNull(stack.getTemplateBody());
        if (deployedTemplate == null) {
            return false;
        }
        try {
            // A nested stack is always updated, whether or not its template changed: AWS reads the
            // child template again and reports the nested stack as a change on every update.
            for (JsonNode resource : template.path("Resources")) {
                if (STACK_TYPE.equals(JsonNodes.asText(resource.path("Type")))) {
                    return false;
                }
            }
            Map<String, String> submitted = withTopics(resolveSsmParameters(template,
                    resolveDefaultParameters(template, given), region), settings);
            ObjectNode deployed = comparedDeployedTemplate(stack, deployedTemplate, region);
            Set<String> activeIds = new HashSet<>(deployed.path("Resources").propertyNames());
            return deployedResourceIds(stack).containsAll(activeIds)
                    && deployed.equals(comparedTemplate(template, submitted, stack, region,
                            currentDynamicReferences(stack, region)));
        } catch (AwsException e) {
            // Execution reports an SSM parameter or dynamic reference it cannot resolve.
            LOG.debugv("Treating an update as a change; its template did not process: {0}", e.getMessage());
            return false;
        }
    }

    /**
     * Whether the stack's last operation failed and was not undone, so the next one has something to do though it
     * brings the same template: "Resources that failed to create or update will be retried"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html).
     */
    private static boolean isLeftFailed(Stack stack) {
        return stack.getDeployedTemplateBody() != null || "CREATE_FAILED".equals(stack.getStatus());
    }

    /** The resources the stack has, without the ones an update creates because their create failed. */
    private static Set<String> deployedResourceIds(Stack stack) {
        Map<String, StackResource> resources = stack.resourcesSnapshot();
        resources.values().removeIf(CloudFormationService::isUndoneCreate);
        return resources.keySet();
    }

    /** The template the stack's resources are deployed from: {@code committed}, unless an update was left failed. */
    private static String deployedTemplateBody(Stack stack, String committed) {
        return stack.getDeployedTemplateBody() != null ? stack.getDeployedTemplateBody() : committed;
    }

    private JsonNode expandedUpdateTemplate(Stack stack, String templateBody, Map<String, String> parameters,
                                            String region) {
        JsonNode submitted = parsedOrNull(templateBody);
        if (submitted == null) {
            return null;
        }
        try {
            JsonNode template = mergeAwsIncludes(submitted, parameters, region, ownerAccount(stack),
                    stack.getStackName(), stack.getStackId());
            if (samTransformProcessor.hasSamTransform(template)) {
                return samTransformProcessor.expandSamTemplate(template,
                        samTransformParameters(template, parameters, region), aliasIds(stack),
                        regionResolver.partitionForRegion(region));
            }
            return template;
        } catch (AwsException e) {
            // Execution owns transform failures and records them on the stack.
            LOG.debugv("Could not expand the template for update comparison: {0}", e.getMessage());
            return null;
        }
    }

    /**
     * {@code templateBody} parsed, or {@code null} when it does not parse: as for
     * validateResourceDependencies, the operation that processes it reports the parser's error.
     */
    private JsonNode parsedOrNull(String templateBody) {
        try {
            return parseTemplate(templateBody);
        } catch (Exception e) {
            LOG.debugv("Not comparing a template that did not parse: {0}", e.getMessage());
            return null;
        }
    }

    /**
     * The stack's deployed template as {@link ComparedTemplate} compares it, with the parameter
     * values and the dynamic reference values it was deployed with. A stack persisted before
     * resolved parameter values or dynamic reference digests were kept compares as different from
     * any update, which converges it and records them for the next time.
     */
    private ObjectNode comparedDeployedTemplate(Stack stack, JsonNode deployedTemplate, String region) {
        return comparedDeployedTemplate(stack, deployedTemplate, region, new HashSet<>());
    }

    /**
     * As above, collecting into {@code noEvidenceForms} every form made up for a reference the stack
     * holds no digest for. They are told apart by identity, never by their text, which a value could
     * share.
     */
    private ObjectNode comparedDeployedTemplate(Stack stack, JsonNode deployedTemplate, String region,
                                                Set<String> noEvidenceForms) {
        Map<String, String> digests = stack.dynamicReferenceDigestsSnapshot();
        return comparedTemplate(deployedTemplate, deployedParameters(stack), stack, region, value -> {
            String digest = digests.get(value);
            // A digest of "unresolvable" is what an older record may hold; it is no evidence either.
            if (digest == null || digest.startsWith(UNRESOLVABLE_PREFIX)) {
                digest = UNRECORDED_DIGEST_PREFIX + UUID.randomUUID();
                noEvidenceForms.add(digest);
            }
            return digest;
        });
    }

    /**
     * Starts the compared form made up for a dynamic reference whose value the stack never recorded
     * (or could not resolve when it recorded). Such a form differs from any update by construction,
     * so it is no evidence about the old value. It only builds the text; the forms are recognised by
     * the set {@code comparedDeployedTemplate} fills.
     */
    private static final String UNRECORDED_DIGEST_PREFIX = "unrecorded ";

    /** Starts the compared form made up for a dynamic reference that did not resolve. */
    private static final String UNRESOLVABLE_PREFIX = "unresolvable ";

    /** The parameter values the stack's template was deployed with. */
    private static Map<String, String> deployedParameters(Stack stack) {
        return stack.resolvedParametersSnapshot().isEmpty()
                ? stack.parametersSnapshot() : stack.resolvedParametersSnapshot();
    }

    /**
     * What each dynamic reference resolves to now, as the stack keeps it, or for a stack that goes back to its last
     * stable state what it had then ({@link #stableSsmReferenceValues}). An ssm-secure reference
     * resolves too, wherever it is, since only the digest is kept: AWS::RDS::DBInstance resolves its
     * master credentials with them.
     */
    private UnaryOperator<String> currentDynamicReferences(Stack stack, String region) {
        return currentDynamicReferences(stack, region, new HashSet<>());
    }

    /** As above, collecting into {@code unresolvable} the forms made up for references that did not resolve. */
    private UnaryOperator<String> currentDynamicReferences(Stack stack, String region, Set<String> unresolvable) {
        Map<String, String> stableParameters = stableSsmReferenceValues(stack);
        return value -> {
            try {
                return dynamicReferenceDigest(stack,
                        dynamicReferences.resolveAsDeployed(value, region, true, stableParameters));
            } catch (AwsException | IllegalStateException e) {
                // What CfnDynamicReferences cannot resolve fails the operation when it runs; until
                // then it is something to change. Only the reference text is logged, never a value.
                LOG.warnv("Stack {0}: a dynamic reference did not resolve ({1}): {2}", stack.getStackName(),
                        String.join(", ", CfnDynamicReferences.referencesIn(value)), e.getMessage());
                String form = UNRESOLVABLE_PREFIX + UUID.randomUUID();
                unresolvable.add(form);
                return form;
            }
        };
    }

    /**
     * Keeps, for the next update to compare against, what each dynamic reference in the template
     * the stack now has resolves to, keyed as {@link ComparedTemplate} hands them over. Run when an
     * operation commits, so one that fails and rolls back records nothing and the stack keeps what
     * its last deployment recorded; a reference the template no longer has is dropped. The values of plain SSM
     * parameters are kept as they are too, for {@link #previousDeployment}.
     */
    private void recordDynamicReferenceDigests(Stack stack, JsonNode template, String region) {
        Set<String> unresolvable = new HashSet<>();
        UnaryOperator<String> current = currentDynamicReferences(stack, region, unresolvable);
        Map<String, String> digests = new LinkedHashMap<>();
        Map<String, String> plainParameters = new LinkedHashMap<>(stableSsmReferenceValues(stack));
        try {
            comparedTemplate(template, deployedParameters(stack), stack, region, value -> {
                String digest = current.apply(value);
                // A reference that did not resolve is recorded as nothing, so it reads as unrecorded.
                if (!unresolvable.contains(digest)) {
                    digests.put(value, digest);
                }
                dynamicReferences.plainParameters(value, region).forEach(plainParameters::putIfAbsent);
                return digest;
            });
            // One that Fn::Base64 encodes is no difference by itself, so the compared form does not show it.
            String definitions = resolvedDefinitions(template, deployedParameters(stack), stack, region).toString();
            CfnDynamicReferences.referencesIn(definitions).stream()
                    .filter(reference -> !plainParameters.containsKey(reference))
                    .forEach(reference -> plainParameters.putAll(
                            dynamicReferences.plainParameters(reference, region)));
        } catch (AwsException e) {
            // Nothing recorded compares as a change, which the next update converges and records.
            LOG.warnv("Stack {0}: recording no dynamic reference digests; the template did not resolve: {1}",
                    stack.getStackName(), e.getMessage());
            digests.clear();
            plainParameters.clear();
        }
        stack.replaceDynamicReferenceDigests(digests);
        stack.replaceSsmReferenceValues(plainParameters);
    }

    /**
     * What a dynamic reference resolved to, as the stack keeps it: an HMAC-SHA256 under a random
     * key of the stack's own, so no value is stored, and the same value on two stacks does not
     * compare equal.
     */
    private static String dynamicReferenceDigest(Stack stack, String resolved) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stack.dynamicReferenceKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(resolved.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    private ObjectNode comparedTemplate(JsonNode template, Map<String, String> params, Stack stack,
                                        String region, UnaryOperator<String> dynamicReferenceValue) {
        String accountId = ownerAccount(stack);
        Map<String, Boolean> conditions = resolveConditions(template, params, stack, region, accountId);
        return ComparedTemplate.of(template, objectMapper, staticValues(template, params, stack, region, conditions),
                conditions, dynamicReferenceValue);
    }

    /** Resolves what does not depend on a resource, and leaves each dynamic reference as written. */
    private CloudFormationTemplateEngine staticValues(JsonNode template, Map<String, String> params, Stack stack,
                                                      String region, Map<String, Boolean> conditions) {
        Map<String, JsonNode> mappings = new HashMap<>();
        template.path("Mappings").properties().iterator().forEachRemaining(e -> mappings.put(e.getKey(), e.getValue()));
        return new CloudFormationTemplateEngine(ownerAccount(stack), region, stack.getStackName(), stack.getStackId(),
                params, Map.of(), Map.of(), conditions, mappings, objectMapper, name -> null);
    }

    private record PreparedChangeSetTemplate(String body, String failureReason) {}

    /**
     * Captures the submitted template's transform result before publishing the change set.
     * GetTemplate, preview and execution share this snapshot, even if an included S3 object changes.
     * The wrapping sentence mirrors real CloudFormation's own framing, measured against real AWS,
     * us-east-1: {@code "Transform AWS::Serverless-2016-10-31 failed with: Invalid Serverless
     * Application Specification document. Number of errors found: 1. "} followed by the
     * transform's own per-resource message. The count is always 1: {@code expandSamTemplate}
     * throws on the first bad resource rather than accumulating them.
     */
    private PreparedChangeSetTemplate prepareChangeSetTemplate(String stackName, String templateBody,
                                                               Map<String, String> parameters, String region,
                                                               Stack updated) {
        JsonNode template = readTemplate(templateBody);
        JsonNode expanded;
        try {
            expanded = awsIncludeProcessor.mergeIncludes(template, region);
        } catch (AwsException e) {
            // An Include failure is not a SAM validation error.
            return new PreparedChangeSetTemplate(null, e.getMessage());
        }
        boolean included = expanded != template;
        boolean sam = samTransformProcessor.hasSamTransform(expanded);
        if (sam) {
            try {
                expanded = samTransformProcessor.expandSamTemplate(expanded,
                        samTransformParameters(expanded, parameters, region), aliasIds(updated),
                        regionResolver.partitionForRegion(region));
            } catch (AwsException e) {
                return new PreparedChangeSetTemplate(null,
                        "Transform AWS::Serverless-2016-10-31 failed with: Invalid Serverless "
                                + "Application Specification document. Number of errors found: 1. "
                                + e.getMessage());
            } catch (Exception e) {
                // Unexpected processor failures remain real failures, never a successful preview.
                LOG.errorv("Stack {0} SAM transform preflight failed unexpectedly: {1}",
                        stackName, e.getMessage());
                throw e;
            }
        }
        if (!included && !sam) {
            return new PreparedChangeSetTemplate(templateBody, null);
        }
        // The transform succeeded but produced a template CloudFormation rejects: AWS fails the
        // change set with the template error itself, not a transform failure.
        try {
            requireValidConditionsIn(expanded);
        } catch (AwsException e) {
            return new PreparedChangeSetTemplate(null, e.getMessage());
        }
        try {
            return new PreparedChangeSetTemplate(
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(expanded), null);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize processed template for stack " + stackName, e);
        }
    }

    // ── DescribeChangeSet ─────────────────────────────────────────────────────

    public ChangeSet describeChangeSet(String stackName, String changeSetName, String region) {
        Stack stack = getStackForChangeSet(stackName, changeSetName, region, currentAccount());
        return getChangeSetOrThrow(stack, changeSetName, region, currentAccount());
    }

    /**
     * The change sets that CreateChangeSet made, without those a CreateStack or an UpdateStack ran. One that such a
     * request left behind unexecuted is told, as it can be executed or deleted.
     */
    List<ChangeSet> listChangeSets(String stackNameOrArn, String region) {
        Stack stack = resolveStackForDescribe(stackNameOrArn, region);
        if (stack == null) {
            throw new AwsException("ValidationError", "Stack [" + stackNameOrArn + "] does not exist", 400);
        }
        return stack.changeSetsSnapshot().values().stream()
                .filter(changeSet -> changeSet.getCreation() != null
                        || "AVAILABLE".equals(changeSet.getExecutionStatus())).toList();
    }

    /**
     * Computes the per-resource changes a change set would apply, by diffing its template against
     * the stack's currently deployed template. CREATE-type change sets (and stacks that have never
     * executed a template) report every resource with a truthy {@code Condition} as an Add.
     */
    public List<ResourceChange> computeChangeSetChanges(ChangeSet cs, String region) {
        if ("IMPORT".equalsIgnoreCase(cs.getChangeSetType()) && !"FAILED".equals(cs.getStatus())) {
            return cs.getResourcesToImport().stream().map(resource -> new ResourceChange(
                    "Import", resource.logicalResourceId(), cs.getImportPhysicalIds().get(resource.logicalResourceId()),
                    resource.resourceType(), null)).toList();
        }
        return computeChangeSetChanges(cs, region, null);
    }

    /**
     * What becomes of the resource there is now, by the logical ID of each change that takes it from the stack: a
     * removal follows its {@code DeletionPolicy}, a replacement its {@code UpdateReplacePolicy}.
     */
    Map<String, String> policyActions(ChangeSet cs, List<ResourceChange> changes, String region) {
        Map<String, StackResource> held = getStackOrThrow(cs.getStackId(), region).resourcesSnapshot();
        JsonNode resources = null;
        Map<String, String> actions = new HashMap<>();
        for (ResourceChange change : changes) {
            StackResource resource = held.get(change.logicalResourceId());
            if ("Remove".equals(change.action())) {
                actions.put(change.logicalResourceId(), kept(resource == null ? null : resource.getDeletionPolicy()));
            } else if (REPLACEMENT_TRUE.equals(change.replacement())) {
                if (resources == null) {
                    resources = parsedOrNull(changeSetExecutionTemplate(cs));
                    resources = resources == null ? objectMapper.missingNode() : resources.path("Resources");
                }
                actions.put(change.logicalResourceId(), "ReplaceAnd" + kept(JsonNodes.asText(
                        resources.path(change.logicalResourceId()).path("UpdateReplacePolicy"), null)));
            }
        }
        return actions;
    }

    private static String kept(String policy) {
        if ("Snapshot".equals(policy)) {
            return policy;
        }
        return policy != null && policy.startsWith("Retain") ? "Retain" : "Delete";
    }

    private List<ResourceChange> computeTemplateChanges(ChangeSet cs, String region) {
        return computeChangeSetChanges(cs, region, null);
    }

    /**
     * As above. When {@code comparedProperties} is given, it receives for each modified resource the
     * {@code Properties} of the forms the diff compared, previous then current, so an update can tell
     * which of a resource's properties changed. A resource diffed on its definitions as written, or
     * modified only because it reads a replaced resource or a changed attribute, gets no entry.
     */
    private List<ResourceChange> computeChangeSetChanges(ChangeSet cs, String region,
                                                         Map<String, JsonNode[]> comparedProperties) {
        if ("FAILED".equals(cs.getStatus())) {
            // A SAM transform failure already recorded by createChangeSet (see
            // prepareChangeSetTemplate): the change set carries 0 changes, matching real
            // CloudFormation's own CreateChangeSet response for the same failure.
            return List.of();
        }
        Stack stack = getStackOrThrow(cs.getStackName(), region);
        String accountId = ownerAccount(stack);
        try {
            JsonNode newTemplate = parseTemplate(changeSetExecutionTemplate(cs));
            // Merge Fn::Transform/AWS::Include snippets before SAM expansion, matching AWS order:
            // an included fragment may itself carry SAM resources.
            newTemplate = mergeAwsIncludes(newTemplate, cs.getParameters(), region, accountId,
                    stack.getStackName(), stack.getStackId());
            if (samTransformProcessor.hasSamTransform(newTemplate)) {
                // The deployed stack's template is always the SAM-expanded form (see
                // executeTemplate); comparing the change set's raw SAM source against it would
                // report every SAM-generated resource as Add/Remove even on a no-op update.
                newTemplate = samTransformProcessor.expandSamTemplate(newTemplate,
                        samTransformParameters(newTemplate, cs.getParameters(), region), aliasIds(stack),
                        regionResolver.partitionForRegion(region));
            }
            JsonNode newResources = newTemplate.path("Resources");
            boolean createType = "CREATE".equalsIgnoreCase(cs.getChangeSetType())
                    || stack.getTemplateBody() == null;
            JsonNode oldTemplate = createType
                    ? null
                    : parseTemplate(deployedTemplateBody(stack, stack.getTemplateBody()));
            JsonNode oldResources = oldTemplate != null
                    ? oldTemplate.path("Resources")
                    : objectMapper.createObjectNode();

            Map<String, String> oldParams = stack.parametersSnapshot();
            // Prefer the SSM-resolved values captured by the last executeTemplate run; fall back to
            // the raw parameters for stacks persisted before resolvedParameters existed.
            Map<String, String> resolvedSnapshot = stack.resolvedParametersSnapshot();
            Map<String, String> oldResolvedParams = resolvedSnapshot.isEmpty() ? oldParams : resolvedSnapshot;
            // A parameter omitted from the update falls back to the template's Default when
            // ExecuteChangeSet actually runs it, so the preview must resolve the same defaults or
            // it will under-report changes to resources that depend on that fallback value.
            Map<String, String> newParams = resolveDefaultParameters(newTemplate,
                    cs.getParameters() != null ? cs.getParameters() : Map.of());
            // ExecuteChangeSet also resolves AWS::SSM::Parameter::Value<String> parameters, and
            // their list forms, against the live Parameter Store before applying resource changes,
            // and the stored SSM value can drift between deploys even when the referencing
            // parameter name is unchanged. Diff on the resolved values, like execution does, so the
            // preview agrees with what actually gets applied. A preview must not fail harder than
            // the operation it previews though: if the referenced SSM parameter is missing, fall
            // back to the unresolved values here and let ExecuteChangeSet raise that
            // ValidationError when it actually resolves them.
            Map<String, String> ssmResolvedNewParams;
            try {
                ssmResolvedNewParams = resolvedUpdateParameters(stack, newTemplate, newParams, settingsWith(stack, cs),
                        region);
            } catch (AwsException e) {
                ssmResolvedNewParams = withTopics(newParams, settingsWith(stack, cs));
            }
            final Map<String, String> newResolvedParams = ssmResolvedNewParams;
            Set<String> changedParams = new HashSet<>();
            newResolvedParams.forEach((k, v) -> {
                if (!Objects.equals(v, oldResolvedParams.get(k))) {
                    changedParams.add(k);
                }
            });
            // A parameter that was deployed but that the new template no longer declares, and the
            // update does not pass, is absent from the new values, as it is when ExecuteChangeSet
            // runs; flag its disappearance too, not just a value change. One the template still
            // declares has a value or a Default: createChangeSet refuses the update otherwise.
            oldResolvedParams.keySet().forEach(k -> {
                if (!newResolvedParams.containsKey(k)) {
                    changedParams.add(k);
                }
            });

            // A resource whose Condition depends on a changed parameter can flip from excluded to
            // included (or back) even when its own definition text is unchanged; ExecuteChangeSet
            // applies that as an Add or Remove (see hasRemovedOrConditionFalseResources /
            // deleteRemovedOrConditionFalseResources), so the preview must evaluate Conditions too
            // rather than only scanning each resource's own Ref/Sub usage. A resource is "active" in
            // the deployed stack precisely when it's present in stack.getResources() - the same
            Map<String, Boolean> oldConditions = oldTemplate != null
                    ? resolveConditions(oldTemplate, oldResolvedParams, stack, region, regionResolver.getAccountId())
                    : Map.of();
            Map<String, Boolean> newConditions = resolveConditions(
                    newTemplate, newResolvedParams, stack, region, regionResolver.getAccountId());
            Set<String> changedConditions = new HashSet<>();
            newConditions.forEach((name, val) -> {
                if (!Objects.equals(val, oldConditions.get(name))) {
                    changedConditions.add(name);
                }
            });
            oldConditions.forEach((name, val) -> {
                if (!newConditions.containsKey(name)) {
                    changedConditions.add(name);
                }
            });
            // One whose create failed or was rolled back is deleted and created again.
            Set<String> deployedIds = stack.resourcesSnapshot().values().stream()
                    .filter(resource -> !isUndoneCreate(resource))
                    .map(StackResource::getLogicalId).collect(Collectors.toSet());

            // A resource is modified when what CloudFormation compares of it differs (see
            // ComparedTemplate): a DependsOn, or a literal rewritten as a function, is no change,
            // while a used mapping value or a dynamic reference whose stored value moved is. A
            // template that cannot be brought to that form falls back to its definitions as written
            // and the parameters and conditions they read.
            JsonNode[] compared = new JsonNode[2];
            Set<String> currentReferenceForms = new HashSet<>();
            Set<String> noEvidenceForms = new HashSet<>();
            if (oldTemplate != null) {
                try {
                    compared[0] = comparedDeployedTemplate(stack, oldTemplate, region, noEvidenceForms)
                            .path("Resources");
                    UnaryOperator<String> currentReferences = currentDynamicReferences(stack, region);
                    compared[1] = comparedTemplate(newTemplate, newResolvedParams, stack, region, value -> {
                        String form = currentReferences.apply(value);
                        currentReferenceForms.add(form);
                        return form;
                    }).path("Resources");
                } catch (AwsException e) {
                    // A condition or a mapping the comparison cannot resolve fails the execution
                    // with its own error; the preview diffs the definitions as written until then.
                    LOG.debugv("Diffing a change set as written; a template did not resolve: {0}", e.getMessage());
                    compared[0] = null;
                }
            }

            ReplacementDecider replacementDecider = new ReplacementDecider(stack, region, compared, oldResolvedParams,
                    newResolvedParams, oldConditions, newConditions, oldTemplate, newTemplate, changedParams,
                    changedConditions, currentReferenceForms, noEvidenceForms, comparedProperties != null);
            Map<String, CfnReplacement> replacements = new HashMap<>();
            List<ResourceChange> changes = new ArrayList<>();
            newResources.properties().iterator().forEachRemaining(e -> {
                String logicalId = e.getKey();
                JsonNode newDef = e.getValue();
                String resourceType = JsonNodes.asText(newDef.path("Type"));
                JsonNode oldDef = oldResources.get(logicalId);
                String newConditionName = JsonNodes.asText(newDef.path("Condition"), null);
                boolean newActive = newConditionName == null
                        || newConditions.getOrDefault(newConditionName, false);
                if (oldDef == null) {
                    if (newActive) {
                        changes.add(new ResourceChange("Add", logicalId, null, resourceType, null));
                    }
                    return;
                }
                boolean wasDeployed = deployedIds.contains(logicalId);
                if (wasDeployed && !newActive) {
                    // Condition flipped true -> false: the definition text is unchanged, but
                    // ExecuteChangeSet deletes the resource (see deleteRemovedOrConditionFalseResources).
                    changes.add(new ResourceChange("Remove", logicalId,
                            resourcePhysicalId(stack, logicalId), JsonNodes.asText(oldDef.path("Type")), null));
                } else if (!wasDeployed && newActive) {
                    // Condition flipped false -> true: never created before, ExecuteChangeSet creates
                    // it now.
                    changes.add(new ResourceChange("Add", logicalId, null, resourceType, null));
                } else if (newActive
                        && ((compared[0] != null
                                ? !compared[0].path(logicalId).equals(compared[1].path(logicalId))
                                : !oldDef.equals(newDef)
                                        || referencesAnyParameter(newDef, changedParams)
                                        || referencesAnyCondition(newDef, changedConditions))
                        || STACK_TYPE.equals(resourceType))) {
                    boolean typeChanged = !JsonNodes.asText(oldDef.path("Type")).equals(resourceType);
                    CfnReplacement replacement = typeChanged ? CfnReplacement.ALWAYS
                            : replacementDecider.replacement(resourceType, logicalId, oldDef, newDef, null);
                    if (replacement != CfnReplacement.NEVER) {
                        replacements.put(logicalId, replacement);
                    }
                    if (comparedProperties != null && compared[0] != null) {
                        comparedProperties.put(logicalId, new JsonNode[] {
                                compared[0].path(logicalId).path("Properties"),
                                compared[1].path(logicalId).path("Properties")});
                    }
                    JsonNode comparedOld = compared[0] != null ? compared[0].path(logicalId) : null;
                    JsonNode comparedNew = compared[0] != null ? compared[1].path(logicalId) : null;
                    // Details are descriptive and only DescribeChangeSet reads them: execution (which passes
                    // comparedProperties) must not be able to fail on them.
                    List<ChangeDetail> details = comparedProperties != null ? List.of()
                            : changeDetails(resourceType, logicalId, oldDef, newDef, comparedOld, comparedNew,
                                    changedParams, changedConditions, replacementDecider);
                    changes.add(new ResourceChange("Modify", logicalId,
                            resourcePhysicalId(stack, logicalId), resourceType,
                            replacement.value(),
                            changeScope(details), details));
                }
            });
            oldResources.properties().iterator().forEachRemaining(e -> {
                if (!newResources.has(e.getKey())) {
                    changes.add(new ResourceChange("Remove", e.getKey(),
                            resourcePhysicalId(stack, e.getKey()),
                            JsonNodes.asText(e.getValue().path("Type")), null));
                }
            });

            Set<String> alreadyChangedIds = changes.stream()
                    .map(ResourceChange::logicalResourceId)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            Map<String, Set<String>> inPlaceChangedAttributes = new HashMap<>();
            for (ResourceChange change : changes) {
                if ("Modify".equals(change.action()) && !replacements.containsKey(change.logicalResourceId())) {
                    String logicalId = change.logicalResourceId();
                    JsonNode oldDef = oldResources.get(logicalId);
                    JsonNode newDef = newResources.get(logicalId);
                    String resourceType = newDef != null ? JsonNodes.asText(newDef.path("Type")) : "";
                    Set<String> attrs = expectedChangedAttributes(resourceType, oldDef, newDef);
                    if (!attrs.isEmpty()) {
                        inPlaceChangedAttributes.put(logicalId, attrs);
                    }
                }
            }

            if (!replacements.isEmpty() || !inPlaceChangedAttributes.isEmpty()) {
                Set<String> allResourceIds = new LinkedHashSet<>();
                newResources.propertyNames().iterator().forEachRemaining(allResourceIds::add);
                Map<String, String> physicalIds = new HashMap<>();
                for (StackResource resource : stack.resourcesSnapshot().values()) {
                    if (resource.getPhysicalId() != null) {
                        physicalIds.put(resource.getLogicalId(), resource.getPhysicalId());
                    }
                }
                CloudFormationTemplateEngine dependencyEngine = new CloudFormationTemplateEngine(
                        ownerAccount(stack), region, stack.getStackName(), stack.getStackId(),
                        newResolvedParams, physicalIds, Map.of(), newConditions, Map.of(), objectMapper, null);

                List<String> sortedLogicalIds = topologicalSort(newResources, newConditions);
                Set<String> dependencyDetailIds = new HashSet<>();
                // With what reads a changed resource, as that one may get another value too. A resource comes after
                // what it reads, so whether that one is in here is known by then.
                Set<String> changing = new HashSet<>(alreadyChangedIds);
                replacementDecider.changing = changing;
                boolean anyNewChange = true;
                while (anyNewChange) {
                    anyNewChange = false;
                    for (String logicalId : sortedLogicalIds) {
                        JsonNode newDef = newResources.get(logicalId);
                        String newConditionName = JsonNodes.asText(newDef.path("Condition"), null);
                        boolean newActive = newConditionName == null
                                || newConditions.getOrDefault(newConditionName, false);
                        if (!newActive || !deployedIds.contains(logicalId)) {
                            continue;
                        }
                        Set<String> propertyDependencies = new LinkedHashSet<>();
                        collectDependencies(newDef.path("Properties"), allResourceIds, propertyDependencies, newConditions);
                        collectDependencies(newDef.path("UpdatePolicy"), allResourceIds, propertyDependencies, newConditions);
                        collectDependencies(newDef.path("Metadata"), allResourceIds, propertyDependencies, newConditions);

                        if (!Collections.disjoint(propertyDependencies, changing)) {
                            changing.add(logicalId);
                        }
                        boolean dependsOnReplaced = propertyDependencies.stream().anyMatch(replacements::containsKey);
                        boolean referencesChangedAttr = false;
                        if (!dependsOnReplaced) {
                            for (Map.Entry<String, Set<String>> entry : inPlaceChangedAttributes.entrySet()) {
                                if (referencesAnyAttribute(newDef.path("Properties"), entry.getKey(), entry.getValue(),
                                        newConditions, dependencyEngine)
                                        || referencesAnyAttribute(newDef.path("UpdatePolicy"), entry.getKey(),
                                                entry.getValue(), newConditions, dependencyEngine)
                                        || referencesAnyAttribute(newDef.path("Metadata"), entry.getKey(),
                                                entry.getValue(), newConditions, dependencyEngine)) {
                                    referencesChangedAttr = true;
                                    break;
                                }
                            }
                        }

                        boolean settles = replacements.get(logicalId) == CfnReplacement.CONDITIONAL;
                        if (dependsOnReplaced || referencesChangedAttr || settles) {
                            String resourceType = JsonNodes.asText(newDef.path("Type"));
                            JsonNode oldDef = oldResources.get(logicalId);
                            boolean typeChanged = oldDef != null && !JsonNodes.asText(oldDef.path("Type")).equals(resourceType);

                            JsonNode props = newDef.path("Properties");
                            Map<String, CfnReplacement> conditional = compared[0] != null
                                    ? dispatcher.conditionalReplacements(resourceType,
                                            compared[0].path(logicalId).path("Properties"),
                                            compared[1].path(logicalId).path("Properties"))
                                    : dispatcher.conditionalReplacements(resourceType,
                                            oldDef == null ? props : oldDef.path("Properties"), props);
                            CfnReplacement referenceReplacement = CfnReplacement.NEVER;
                            for (Map.Entry<String, CfnReplacement> pointer : replacementRequirements(resourceType,
                                    props, props, conditional).entrySet()) {
                                for (JsonNode subtree : CfnCreateOnlyProperties.subtreesAt(resourceType,
                                        pointer.getKey(), props)) {
                                    Set<String> fieldDeps = new LinkedHashSet<>();
                                    collectDependencies(subtree, allResourceIds, fieldDeps, newConditions);
                                    for (String dependency : fieldDeps) {
                                        referenceReplacement = referenceReplacement.stronger(pointer.getValue().weaker(
                                                replacements.getOrDefault(dependency, CfnReplacement.NEVER)));
                                    }
                                    for (Map.Entry<String, Set<String>> entry : inPlaceChangedAttributes.entrySet()) {
                                        if (referencesAnyAttribute(subtree, entry.getKey(), entry.getValue(),
                                                newConditions, dependencyEngine)) {
                                            referenceReplacement = referenceReplacement.stronger(
                                                    pointer.getValue().weaker(CfnReplacement.CONDITIONAL));
                                        }
                                    }
                                }
                            }
                            CfnReplacement directReplacement = typeChanged ? CfnReplacement.ALWAYS
                                    : replacementDecider.replacement(resourceType, logicalId, oldDef, newDef, null);
                            CfnReplacement previous = replacements.getOrDefault(logicalId, CfnReplacement.NEVER);
                            CfnReplacement replacement = previous.stronger(
                                    directReplacement.stronger(referenceReplacement));
                            String replacementState = replacement.value();
                            if (comparedProperties == null && oldDef != null && !typeChanged) {
                                dependencyDetailIds.add(logicalId);
                            }
                            if (replacement != previous) {
                                replacements.put(logicalId, replacement);
                                anyNewChange = true;
                            }
                            if (alreadyChangedIds.contains(logicalId)) {
                                raiseReplacement(changes, logicalId, replacementState,
                                        !settles || comparedProperties != null ? null
                                                : changeDetails(resourceType, logicalId, oldDef, newDef,
                                                        compared[0] != null ? compared[0].path(logicalId) : null,
                                                        compared[0] != null ? compared[1].path(logicalId) : null,
                                                        changedParams, changedConditions, replacementDecider));
                            } else {
                                alreadyChangedIds.add(logicalId);
                                changes.add(new ResourceChange("Modify", logicalId,
                                        resourcePhysicalId(stack, logicalId), resourceType, replacementState));
                                anyNewChange = true;
                                Set<String> attrs = expectedChangedAttributes(resourceType, oldDef, newDef);
                                if (!attrs.isEmpty()) {
                                    inPlaceChangedAttributes.put(logicalId, attrs);
                                }
                            }
                        }
                    }
                }
                if (!dependencyDetailIds.isEmpty()) {
                    Map<String, String> replacementStates = new HashMap<>();
                    for (ResourceChange change : changes) {
                        if (replacementRank(change.replacement()) > 0) {
                            replacementStates.put(change.logicalResourceId(), change.replacement());
                        }
                    }
                    changes.replaceAll(change -> {
                        String logicalId = change.logicalResourceId();
                        if (!dependencyDetailIds.contains(logicalId)) {
                            return change;
                        }
                        return change.withDetails(replacementDecider.dependencyDetails(
                                change.resourceType(), logicalId, oldResources.get(logicalId), newResources.get(logicalId),
                                subtree -> changedResourceReads(subtree, replacementStates, inPlaceChangedAttributes,
                                        newConditions, dependencyEngine)));
                    });
                }
            }
            if (comparedProperties == null) {
                changes.replaceAll(ResourceChange::withAutomaticNestedStack);
                if (cs.getTags() != null && !cs.getTags().equals(stack.tagsSnapshot())) {
                    addStackTagChanges(changes, retagged(stack, newTemplate, newResolvedParams, newConditions,
                            cs.getTags(), region));
                }
            }
            return changes;
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("ValidationError",
                    "Unable to compute changes for change set " + cs.getChangeSetName()
                            + ": " + e.getMessage(), 400);
        }
    }

    /**
     * Adds what other tags of the stack change: a resource that is given them is modified in place, with
     * {@code Tags} for the {@code Scope} and for the target of the detail
     * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_ResourceChange.html">
     * ResourceChange</a>). One that is replaced or removed anyway is listed for that alone.
     */
    private static void addStackTagChanges(List<ResourceChange> changes, Map<String, StackResource> tagged) {
        Set<ChangeDetail> detail = Set.of(new ChangeDetail("Tags", null, "Never", "Static", null, null));
        changes.replaceAll(change -> tagged.remove(change.logicalResourceId()) != null
                && REPLACEMENT_FALSE.equals(change.replacement()) ? change.withDetails(detail) : change);
        tagged.forEach((logicalId, resource) -> changes.add(new ResourceChange("Modify", logicalId,
                resource.getPhysicalId(), resource.getResourceType(), REPLACEMENT_FALSE).withDetails(detail)));
    }

    /** The resources in {@code template} that an update of the stack's tags to {@code tags} changes. */
    private Map<String, StackResource> retagged(Stack stack, JsonNode template, Map<String, String> params,
                                                Map<String, Boolean> conditions, Map<String, String> tags,
                                                String region) {
        Map<String, StackResource> retagged = stack.resourcesSnapshot();
        Map<String, String> ids = new HashMap<>();
        Map<String, Map<String, String>> attributes = new HashMap<>();
        collectResourceReferences(retagged, ids, attributes);
        String accountId = ownerAccount(stack);
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(accountId, region, stack.getStackName(),
                stack.getStackId(), params, ids, attributes, conditions, templateMappings(template), objectMapper,
                exportResolver(accountId, region), value -> value);
        JsonNode resources = template.path("Resources");
        retagged.entrySet().removeIf(resource -> !resources.has(resource.getKey())
                || !CfnStackTags.changes(resource.getValue(), tags,
                        resources.path(resource.getKey()).path("Properties"), engine));
        return retagged;
    }

    /** The values of {@code ResourceChange.Replacement} that AWS defines. */
    private static final String REPLACEMENT_TRUE = "True";
    private static final String REPLACEMENT_FALSE = "False";
    private static final String REPLACEMENT_CONDITIONAL = "Conditional";

    /**
     * Raises the Replacement of a change already in the list when a later pass of the dependency
     * walk proves more: False to Conditional or True, Conditional to True. It never lowers one.
     *
     * @param details those of the change from now on, or null when they stay
     */
    private static void raiseReplacement(List<ResourceChange> changes, String logicalId, String replacement,
                                         List<ChangeDetail> details) {
        for (int i = 0; i < changes.size(); i++) {
            ResourceChange change = changes.get(i);
            if (change.logicalResourceId().equals(logicalId)
                    && replacementRank(replacement) > replacementRank(change.replacement())) {
                changes.set(i, new ResourceChange(change.action(), change.logicalResourceId(),
                        change.physicalResourceId(), change.resourceType(), replacement,
                        change.scope(), details == null ? change.details() : details));
            }
        }
    }

    private static int replacementRank(String replacement) {
        return REPLACEMENT_TRUE.equals(replacement) ? 2 : REPLACEMENT_CONDITIONAL.equals(replacement) ? 1 : 0;
    }

    /** Whether the test holds for any create-only value of the properties: a registry pointer, or a table field. */
    private static boolean anyCreateOnlyValue(String resourceType, JsonNode props, Predicate<JsonNode> test) {
        return anyCreateOnlyValue(resourceType, props, null, test);
    }

    private static boolean anyCreateOnlyValue(String resourceType, JsonNode props, String property,
                                              Predicate<JsonNode> test) {
        if (props == null || !props.isObject()) {
            return false;
        }
        if (CfnCreateOnlyProperties.hasSchema(resourceType)) {
            return CfnCreateOnlyProperties.createOnlySubtrees(resourceType, props, property).stream()
                    .anyMatch(test);
        }
        for (Iterator<String> it = props.propertyNames().iterator(); it.hasNext(); ) {
            String field = it.next();
            if ((property == null || property.equals(field))
                    && CfnCreateOnlyProperties.isCreateOnly(resourceType, field) && test.test(props.get(field))) {
                return true;
            }
        }
        return false;
    }

    /** True if a resource's definition references any of the given (changed) parameter names. */
    private boolean referencesAnyParameter(JsonNode resourceDef, Set<String> parameterNames) {
        if (parameterNames.isEmpty()) {
            return false;
        }
        String json = resourceDef.toString();
        for (String name : parameterNames) {
            if (json.contains("\"Ref\":\"" + name + "\"")
                    || Pattern.compile("\\$\\{\\s*" + Pattern.quote(name) + "\\s*}").matcher(json).find()) {
                return true;
            }
        }
        return false;
    }

    /** True if a resource's definition references any of the given condition names. */
    private boolean referencesAnyCondition(JsonNode resourceDef, Set<String> conditionNames) {
        if (conditionNames.isEmpty()) {
            return false;
        }
        String json = resourceDef.toString();
        for (String name : conditionNames) {
            if (json.contains("\"Condition\":\"" + name + "\"")
                    || json.contains("\"Fn::If\":[\"" + name + "\"")
                    || json.contains("[\"" + name + "\"")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Decides whether a modified resource's change replaces it, for the change set. For a type in the
     * create-only table the values decide, not the template text: both property sets are resolved
     * against the state the stack is in (parameters, conditions, mappings, imports, the ids and
     * attributes of its resources), so {@code !Ref App} and {@code !Join ['', [!Ref App]]} are one
     * value. A dynamic reference is compared through the forms the diff kept, which hold a digest
     * of the value it resolved to when the stack was last deployed. The template text is the answer only where a
     * value cannot be resolved. A value that reads a resource replaced in the same update has no id
     * to compare yet, and stays a replacement through the dependency pass of the diff.
     *
     * <p>A dynamic reference on either side of a create-only property sends the decision to the
     * compared forms. Those hold an HMAC digest of what a reference resolved to, never the value,
     * so a plain value on the other side is digested under the same key before the two are compared.
     * A form made up for a reference whose old value the stack never recorded is no evidence about
     * it (it is recognised by identity, not by its text): that property alone is decided by its
     * template text, the others by the compared forms. The diff itself still reports such a resource
     * as changed, which converges it.
     *
     * <p>The preview compares all create-only properties of such a resource that way. The update itself
     * does so only for those that hold a dynamic reference, and compares what the others resolve to: one
     * that is written another way and names the same value does not replace the resource.
     *
     * <p>A create-only value that reads an attribute of a resource the update changes is known only
     * during the update, so its resource is {@code Conditional}: "If the RequiresRecreation field is Always
     * and the Evaluation field is Dynamic, Replacement is Conditional"
     * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_ResourceChange.html">
     * ResourceChange</a>). {@code ExecuteChangeSet} then decides from the resolved values.
     */
    private final class ReplacementDecider {
        private final Stack stack;
        private final String region;
        private final JsonNode[] compared;
        private final Map<String, String> oldParams;
        private final Map<String, String> newParams;
        private final Map<String, Boolean> oldConditions;
        private final Map<String, Boolean> newConditions;
        private final JsonNode oldTemplate;
        private final JsonNode newTemplate;
        private final Set<String> changedParams;
        private final Set<String> changedConditions;
        /** The compared forms that stand for a resolved dynamic reference, not for a plain value. */
        private final Set<String> referenceForms;
        /** The compared forms of the deployed template that carry no evidence about the old value. */
        private final Set<String> noEvidenceForms;
        /** Whether the update itself asks, not a preview of it. */
        private final boolean updates;
        /** Logical ids whose resolution failure was logged in this computation. */
        private final Set<String> warned = new HashSet<>();
        /** The resources this update may change: every one, until the diff knows which. */
        private Set<String> changing;

        ReplacementDecider(Stack stack, String region, JsonNode[] compared, Map<String, String> oldParams,
                           Map<String, String> newParams, Map<String, Boolean> oldConditions,
                           Map<String, Boolean> newConditions, JsonNode oldTemplate, JsonNode newTemplate,
                           Set<String> changedParams, Set<String> changedConditions,
                           Set<String> currentReferenceForms, Set<String> noEvidenceForms, boolean updates) {
            this.stack = stack;
            this.region = region;
            this.compared = compared;
            this.oldParams = oldParams;
            this.newParams = newParams;
            this.oldConditions = oldConditions;
            this.newConditions = newConditions;
            this.oldTemplate = oldTemplate;
            this.newTemplate = newTemplate;
            this.changedParams = changedParams;
            this.changedConditions = changedConditions;
            this.referenceForms = new HashSet<>(stack.dynamicReferenceDigestsSnapshot().values());
            this.referenceForms.addAll(currentReferenceForms);
            this.referenceForms.addAll(noEvidenceForms);
            this.noEvidenceForms = noEvidenceForms;
            this.updates = updates;
            this.changing = Set.copyOf(newTemplate.path("Resources").propertyNames());
        }

        CfnReplacement replacement(String resourceType, String logicalId, JsonNode oldDef, JsonNode newDef,
                                   String property) {
            if (oldDef == null) {
                return CfnReplacement.NEVER;
            }
            JsonNode[] written = writtenProperties(logicalId, oldDef, newDef);
            boolean comparedAvailable = compared != null && compared[0] != null && compared[1] != null;
            JsonNode oldPreview = comparedAvailable
                    ? compared[0].path(logicalId).path("Properties") : written[0];
            JsonNode newPreview = comparedAvailable
                    ? compared[1].path(logicalId).path("Properties") : written[1];
            Map<String, CfnReplacement> conditional = dispatcher.conditionalReplacements(resourceType, oldPreview,
                    newPreview);
            CfnReplacement result = CfnReplacement.NEVER;
            JsonNode[] resolved = null;
            boolean resolvedAttempted = false;
            for (Map.Entry<String, CfnReplacement> entry : replacementRequirements(resourceType,
                    written[0], written[1], conditional).entrySet()) {
                String pointer = entry.getKey();
                if (!CfnCreateOnlyProperties.isUnder(pointer, property) || entry.getValue() == CfnReplacement.NEVER) {
                    continue;
                }
                List<JsonNode> newValues = CfnCreateOnlyProperties.subtreesAt(resourceType, pointer, newPreview);
                boolean weakOutput = newValues.stream().anyMatch(value -> value.findValue("Fn::GetStackOutput") != null);
                boolean externalOutput = weakOutput
                        || newValues.stream().anyMatch(value -> value.findValue("Fn::ImportValue") != null);
                boolean previewChanged = CfnCreateOnlyProperties.createOnlyPointerChanged(resourceType, pointer,
                        oldPreview, newPreview)
                        || !comparedAvailable && writtenPointerChanged(resourceType, pointer, written[0], written[1]);
                if (weakOutput || externalOutput && previewChanged) {
                    result = result.stronger(entry.getValue().weaker(CfnReplacement.CONDITIONAL));
                    continue;
                }
                boolean schemaPointer = CfnCreateOnlyProperties.hasSchema(resourceType)
                        && CfnCreateOnlyProperties.replacementPointers(resourceType).contains(pointer);
                boolean changed;
                if (schemaPointer) {
                    boolean dynamic = anyCreateOnlyValue(resourceType, written[0], null,
                            ReplacementDecider::holdsDynamicReference)
                            || anyCreateOnlyValue(resourceType, written[1], null,
                                    ReplacementDecider::holdsDynamicReference);
                    if (!resolvedAttempted && (updates || !dynamic || !comparedAvailable)) {
                        resolved = resolvedForms(logicalId, written[0], written[1]);
                        resolvedAttempted = true;
                    }
                    if (updates && resolved != null) {
                        dynamic &= dynamicAt(resourceType, pointer, resolved);
                    }
                    if (dynamic && comparedAvailable) {
                        changed = comparedPointerChanged(resourceType, pointer, logicalId, written[0], written[1]);
                    } else {
                        changed = resolved == null || dynamic
                                ? writtenPointerChanged(resourceType, pointer, written[0], written[1])
                                        || comparedPointerChanged(resourceType, pointer, logicalId, written[0],
                                                written[1])
                                : CfnCreateOnlyProperties.createOnlyPointerChanged(resourceType, pointer, resolved[0],
                                        resolved[1]);
                    }
                } else {
                    // Going back to the last stable state, a resource keeps what no update was let replace it for.
                    changed = isRollingBack(stack) && comparedAvailable && noEvidence(resourceType, pointer, oldPreview)
                            ? writtenPointerChanged(resourceType, pointer, written[0], written[1]) : previewChanged;
                }
                if (changed) {
                    CfnReplacement certainty = !schemaPointer && newValues.stream()
                            .anyMatch(CloudFormationService::hasUnresolvedReference)
                            || schemaPointer && knownDuringTheUpdate(resourceType, pointer, written)
                            ? CfnReplacement.CONDITIONAL : CfnReplacement.ALWAYS;
                    result = result.stronger(entry.getValue().weaker(certainty));
                }
            }
            return result;
        }

        /**
         * Whether the new value is an attribute of a resource the update changes. One with a dynamic reference is not
         * left to the execution, which resolves the old one to what it is by now.
         */
        private boolean knownDuringTheUpdate(String resourceType, String pointer, JsonNode[] written) {
            if (dynamicAt(resourceType, pointer, written)) {
                return false;
            }
            boolean[] found = {false};
            CfnCreateOnlyProperties.subtreesAt(resourceType, pointer, written[1]).forEach(value ->
                    visitResourceReads(value, newConditions, false, (id, getAtt, subAttribute) ->
                            found[0] |= (getAtt != null || subAttribute != null) && changing.contains(id)));
            return found[0];
        }

        private boolean comparedPointerChanged(String resourceType, String pointer, String logicalId,
                                               JsonNode oldProps, JsonNode newProps) {
            if (compared == null || compared[0] == null || compared[1] == null) {
                return false;
            }
            JsonNode before = compared[0].path(logicalId).path("Properties");
            JsonNode after = compared[1].path(logicalId).path("Properties");
            JsonNode oldCompared = withoutMissing(before, after);
            JsonNode newCompared = withoutMissing(after, before);
            return noEvidence(resourceType, pointer, oldCompared)
                    ? writtenPointerChanged(resourceType, pointer, oldProps, newProps)
                    : CfnCreateOnlyProperties.createOnlyPointerChanged(resourceType, pointer,
                            digested(resourceType, oldCompared), digested(resourceType, newCompared));
        }

        boolean decide(String resourceType, String logicalId, JsonNode oldDef, JsonNode newDef) {
            return decide(resourceType, logicalId, null, oldDef, newDef);
        }

        /** {@link #decide} for the create-only values at and under one top-level property; all when null. */
        private boolean decide(String resourceType, String logicalId, String property, JsonNode oldDef,
                               JsonNode newDef) {
            JsonNode[] props = writtenProperties(logicalId, oldDef, newDef);
            JsonNode oldProps = props[0];
            JsonNode newProps = props[1];
            boolean asWritten = requiresReplacement(resourceType, oldProps, newProps, changedParams,
                    changedConditions, property);
            if (!CfnCreateOnlyProperties.hasSchema(resourceType) || !oldProps.isObject() || !newProps.isObject()) {
                return asWritten || comparedChanged(resourceType, logicalId, oldProps, newProps, property);
            }
            // The comparison mode is the whole resource's, so one property's answer agrees with it.
            boolean dynamic = anyCreateOnlyValue(resourceType, oldProps, null,
                    ReplacementDecider::holdsDynamicReference)
                    || anyCreateOnlyValue(resourceType, newProps, null,
                            ReplacementDecider::holdsDynamicReference);
            Boolean resolved = resolvedChange(resourceType, logicalId, oldProps, newProps, property);
            if (resolved == null) {
                return asWritten || comparedChanged(resourceType, logicalId, oldProps, newProps, property);
            }
            if (dynamic) {
                return compared == null || compared[0] == null
                        ? asWritten : comparedChanged(resourceType, logicalId, oldProps, newProps, property);
            }
            return resolved;
        }

        /** The old and the new Properties as {@link #decide} reads them: as written, without AWS::NoValue. */
        private JsonNode[] writtenProperties(String logicalId, JsonNode oldDef, JsonNode newDef) {
            JsonNode oldBlock = withoutMissing(oldDef.path("Properties"), newDef.path("Properties"));
            JsonNode newBlock = withoutMissing(newDef.path("Properties"), oldDef.path("Properties"));
            return new JsonNode[] {
                    withoutNoValue(logicalId, oldBlock, oldParams, oldConditions, oldTemplate),
                    withoutNoValue(logicalId, newBlock, newParams, newConditions, newTemplate)};
        }

        /**
         * Whether the update of one top-level property recreates the resource: {@link #decide}'s rule for
         * the create-only values at and under that property.
         */
        boolean recreates(String resourceType, String logicalId, String property, JsonNode oldDef,
                          JsonNode newDef) {
            return decide(resourceType, logicalId, property, oldDef, newDef);
        }

        private Set<ChangeDetail> dependencyDetails(String resourceType, String logicalId, JsonNode oldDef,
                                                    JsonNode newDef, Function<JsonNode, Set<ResourceRead>> reads) {
            Set<ChangeDetail> details = new LinkedHashSet<>();
            JsonNode props = newDef.path("Properties");
            props.properties().iterator().forEachRemaining(field -> {
                String property = field.getKey();
                Set<ResourceRead> causes = reads.apply(field.getValue());
                if (causes.isEmpty()) {
                    return;
                }
                boolean recreates = recreates(resourceType, logicalId, property, oldDef, newDef)
                        || anyCreateOnlyValue(resourceType, props, property,
                                subtree -> !reads.apply(subtree).isEmpty());
                boolean tags = "Tags".equals(property);
                for (ResourceRead cause : causes) {
                    details.add(new ChangeDetail(tags ? "Tags" : "Properties", tags ? null : property,
                            recreates ? "Always" : "Never", cause.evaluation(), cause.source(), cause.entity()));
                }
            });
            return details;
        }

        /** The block as written with every AWS::NoValue member left out, by the side's own conditions. */
        private JsonNode withoutNoValue(String logicalId, JsonNode block, Map<String, String> params,
                                        Map<String, Boolean> conditions, JsonNode template) {
            try {
                JsonNode omitted = engineOver(ownerAccount(stack), params, Map.of(), Map.of(), conditions, template)
                        .omitNoValue(block);
                return omitted.isMissingNode() ? block : omitted;
            } catch (RuntimeException e) {
                if (warned.add(logicalId)) {
                    LOG.warnv("AWS::NoValue members of {0} could not be left out for the diff; the preview "
                            + "compares the block as written: {1}", logicalId, e.getMessage());
                }
                return block;
            }
        }

        /**
         * A missing Properties block counts as an empty one when the other side has a block, as adding or
         * dropping every property in it does.
         */
        private JsonNode withoutMissing(JsonNode block, JsonNode other) {
            return block.isMissingNode() && other.isObject() ? objectMapper.createObjectNode() : block;
        }

        /** Whether the old or the new value under the pointer holds a dynamic reference. */
        private static boolean dynamicAt(String resourceType, String pointer, JsonNode[] sides) {
            return Stream.of(sides).flatMap(props -> CfnCreateOnlyProperties.subtreesAt(resourceType, pointer, props)
                    .stream()).anyMatch(ReplacementDecider::holdsDynamicReference);
        }

        private static boolean holdsDynamicReference(JsonNode subtree) {
            return CfnDynamicReferences.holdsDynamicReference(subtree.toString());
        }

        /**
         * Whether a create-only property differs, decided per property: between the compared forms
         * (a reference's digest against a plain value's), or, where the old form carries no evidence,
         * by the template text of that property alone.
         * Limited to the pointers at and under one top-level property; all when it is null.
         */
        private boolean comparedChanged(String resourceType, String logicalId, JsonNode oldProps,
                                        JsonNode newProps, String property) {
            if (compared == null || compared[0] == null || compared[1] == null
                    || !CfnCreateOnlyProperties.hasSchema(resourceType)) {
                return false;
            }
            JsonNode before = compared[0].path(logicalId).path("Properties");
            JsonNode after = compared[1].path(logicalId).path("Properties");
            JsonNode comparedBefore = withoutMissing(before, after);
            after = withoutMissing(after, before);
            before = comparedBefore;
            if (!before.isObject() || !after.isObject()) {
                return false;
            }
            JsonNode digestedBefore = digested(resourceType, before);
            JsonNode digestedAfter = digested(resourceType, after);
            for (String pointer : CfnCreateOnlyProperties.replacementPointers(resourceType)) {
                if (!CfnCreateOnlyProperties.isUnder(pointer, property)) {
                    continue;
                }
                boolean changed = noEvidence(resourceType, pointer, before)
                        ? writtenPointerChanged(resourceType, pointer, oldProps, newProps)
                        : CfnCreateOnlyProperties.createOnlyPointerChanged(resourceType, pointer, digestedBefore,
                                digestedAfter);
                if (changed) {
                    return true;
                }
            }
            return false;
        }

        /** Whether the old compared form under the pointer holds a form made up for a missing digest. */
        private boolean noEvidence(String resourceType, String pointer, JsonNode oldCompared) {
            return CfnCreateOnlyProperties.subtreesAt(resourceType, pointer, oldCompared).stream()
                    .anyMatch(subtree -> holdsText(subtree, noEvidenceForms::contains));
        }

        /** The answer of the template text for one pointer, as {@code requiresReplacement} gives it for all. */
        private boolean writtenPointerChanged(String resourceType, String pointer, JsonNode oldProps,
                                              JsonNode newProps) {
            return CfnCreateOnlyProperties.createOnlyPointerChanged(resourceType, pointer, oldProps, newProps)
                    || CfnCreateOnlyProperties.subtreesAt(resourceType, pointer, newProps).stream().anyMatch(subtree ->
                            referencesAnyParameter(subtree, changedParams)
                                    || referencesAnyCondition(subtree, changedConditions));
        }

        private static boolean holdsText(JsonNode node, Predicate<String> test) {
            if (node.isString()) {
                return test.test(node.stringValue(null));
            }
            for (JsonNode child : node) {
                if (holdsText(child, test)) {
                    return true;
                }
            }
            return false;
        }

        /** {@link #digested(JsonNode)} for what is compared of the properties, which a digest no longer tells. */
        private JsonNode digested(String resourceType, JsonNode props) {
            return digested(CfnCreateOnlyProperties.comparable(resourceType, props));
        }

        /** The node with every plain text value replaced by the digest the stack would keep for it. */
        private JsonNode digested(JsonNode node) {
            if (node.isString()) {
                return referenceForms.contains(node.stringValue(null)) ? node
                        : StringNode.valueOf(dynamicReferenceDigest(stack, node.stringValue(null)));
            }
            if (node.isObject()) {
                ObjectNode out = objectMapper.createObjectNode();
                node.properties().iterator().forEachRemaining(e -> out.set(e.getKey(), digested(e.getValue())));
                return out;
            }
            if (node.isArray()) {
                ArrayNode out = objectMapper.createArrayNode();
                node.forEach(child -> out.add(digested(child)));
                return out;
            }
            return node;
        }

        /** Whether a create-only value differs once both sides are resolved; null when one cannot be. */
        private Boolean resolvedChange(String resourceType, String logicalId, JsonNode oldProps,
                                       JsonNode newProps, String property) {
            JsonNode[] resolved = resolvedForms(logicalId, oldProps, newProps);
            return resolved == null ? null
                    : CfnCreateOnlyProperties.createOnlyValueChanged(resourceType, resolved[0], resolved[1], property);
        }

        private JsonNode[] resolvedForms(String logicalId, JsonNode oldProps, JsonNode newProps) {
            try {
                Map<String, String> physicalIds = new HashMap<>();
                Map<String, Map<String, String>> attributes = new HashMap<>();
                for (StackResource resource : stack.resourcesSnapshot().values()) {
                    if (resource.getPhysicalId() != null) {
                        physicalIds.put(resource.getLogicalId(), resource.getPhysicalId());
                        attributes.put(resource.getLogicalId(), resource.getAttributes());
                    }
                }
                String accountId = ownerAccount(stack);
                return new JsonNode[] {
                        engineOver(accountId, oldParams, physicalIds, attributes, oldConditions, oldTemplate)
                                .resolveNodeOmittingNoValue(oldProps),
                        engineOver(accountId, newParams, physicalIds, attributes, newConditions, newTemplate)
                                .resolveNodeOmittingNoValue(newProps)};
            } catch (RuntimeException e) {
                if (warned.add(logicalId)) {
                    LOG.warnv("Create-only values of {0} could not be resolved for the diff; "
                            + "the preview falls back to the template text: {2}", logicalId, e.getMessage());
                }
                return null;
            }
        }

        private CloudFormationTemplateEngine engineOver(String accountId, Map<String, String> params,
                                                        Map<String, String> physicalIds,
                                                        Map<String, Map<String, String>> attributes,
                                                        Map<String, Boolean> conditions, JsonNode template) {
            return new CloudFormationTemplateEngine(accountId, region, stack.getStackName(), stack.getStackId(),
                    params, physicalIds, attributes, conditions, templateMappings(template), objectMapper,
                    exportResolver(accountId, region), value -> value);
        }
    }

    /**
     * Whether a create-only property resolves differently now than the previous template resolved
     * to under the previous deployment: its own parameters, conditions and mappings, and the ids
     * and attributes the update started from ({@code previous}). The preview cannot see this for a
     * resource the update itself changed after the preview was computed. A value that cannot be
     * resolved, or a previous deployment that is not known ({@code previous} null), is no evidence
     * of a change, and what the other properties read is not asked.
     */
    private static boolean resolvedCreateOnlyChanged(String resourceType, String logicalId, JsonNode priorProps,
                                                     JsonNode props, CloudFormationTemplateEngine current,
                                                     CloudFormationTemplateEngine previous) {
        if (previous == null || priorProps == null || props == null
                || !CfnCreateOnlyProperties.hasSchema(resourceType)) {
            return false;
        }
        boolean dynamic = false;
        for (JsonNode subtree : CfnCreateOnlyProperties.createOnlySubtrees(resourceType, props)) {
            String text = subtree.toString();
            dynamic |= text.contains("\"Ref\"") || text.contains("\"Fn::");
        }
        if (!dynamic) {
            return false;
        }
        boolean changed = false;
        for (String property : CfnCreateOnlyProperties.replacementProperties(resourceType)) {
            try {
                changed |= CfnCreateOnlyProperties.createOnlyValueChanged(resourceType,
                        previous.resolveNodeOmittingNoValue(only(property, priorProps)),
                        current.resolveNodeOmittingNoValue(only(property, props)), property);
            } catch (RuntimeException e) {
                LOG.warnv("Resolved create-only values of {0} ({1}) at {2} could not be compared; the update adds no "
                        + "replacement for them beyond the engine''s own decision: {3}", logicalId, resourceType,
                        property, e.getMessage());
            }
        }
        return changed;
    }

    private static ObjectNode only(String property, JsonNode props) {
        ObjectNode one = JsonNodeFactory.instance.objectNode();
        if (props.has(property)) {
            one.set(property, props.get(property));
        }
        return one;
    }

    private boolean requiresReplacement(String resourceType, JsonNode oldProps, JsonNode newProps,
                                        Set<String> changedParams, Set<String> changedConditions,
                                        String property) {
        // The caller reads a dropped or an added Properties block as an empty one, so only a resource
        // without a block on either side reaches here with a missing node.
        if (oldProps == null || oldProps.isMissingNode() || newProps == null || newProps.isMissingNode()) {
            return false;
        }
        if (CfnCreateOnlyProperties.hasSchema(resourceType)) {
            // The registry table names the exact pointers; only a value at one of them replaces.
            if (CfnCreateOnlyProperties.createOnlyValueChanged(resourceType, oldProps, newProps, property)) {
                return true;
            }
            for (JsonNode subtree : CfnCreateOnlyProperties.createOnlySubtrees(resourceType, newProps, property)) {
                if (referencesAnyParameter(subtree, changedParams) || referencesAnyCondition(subtree, changedConditions)) {
                    return true;
                }
            }
            return false;
        }
        for (Iterator<String> it = newProps.propertyNames().iterator(); it.hasNext(); ) {
            String field = it.next();
            if ((property == null || property.equals(field))
                    && CfnCreateOnlyProperties.isCreateOnly(resourceType, field)) {
                JsonNode oldVal = oldProps.get(field);
                JsonNode newVal = newProps.get(field);
                if (!newVal.equals(oldVal)) {
                    return true;
                }
                if (referencesAnyParameter(newVal, changedParams) || referencesAnyCondition(newVal, changedConditions)) {
                    return true;
                }
            }
        }
        for (Iterator<String> it = oldProps.propertyNames().iterator(); it.hasNext(); ) {
            String field = it.next();
            if ((property == null || property.equals(field))
                    && CfnCreateOnlyProperties.isCreateOnly(resourceType, field) && !newProps.has(field)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, CfnReplacement> replacementRequirements(String resourceType, JsonNode oldProps,
                                                                      JsonNode newProps,
                                                                      Map<String, CfnReplacement> conditional) {
        Map<String, CfnReplacement> requirements = new LinkedHashMap<>();
        if (CfnCreateOnlyProperties.hasSchema(resourceType)) {
            CfnCreateOnlyProperties.replacementPointers(resourceType)
                    .forEach(pointer -> requirements.put(pointer, CfnReplacement.ALWAYS));
        } else {
            Set<String> fields = new LinkedHashSet<>();
            oldProps.properties().forEach(entry -> fields.add(entry.getKey()));
            newProps.properties().forEach(entry -> fields.add(entry.getKey()));
            fields.stream().filter(field -> CfnCreateOnlyProperties.isCreateOnly(resourceType, field))
                    .forEach(field -> requirements.put(field, CfnReplacement.ALWAYS));
        }
        conditional.forEach((property, requirement) -> requirements.merge(property, requirement, CfnReplacement::stronger));
        return requirements;
    }

    private static boolean hasUnresolvedReference(JsonNode value) {
        if (value == null) {
            return false;
        }
        // ComparedTemplate already folds parameter-only expressions and inactive conditions.
        // Remaining references need resource or external-stack values available at execution.
        for (String function : List.of("Ref", "Fn::GetAtt", "Fn::ImportValue", "Fn::GetStackOutput", "Fn::Sub")) {
            if (value.findValue(function) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * One change of a resource. {@code scope} and {@code details} are those of {@code
     * DescribeChangeSet}, built on the describe path only: for a Modify, one detail per property or attribute
     * the template diff found and, from the dependency pass, one per property that reads a replaced resource or an
     * attribute changed in place, and one for other tags of the stack; a nested stack with none of these gets {@code Properties} scope and an
     * {@code Automatic} detail as described by {@link #withAutomaticNestedStack()}. Empty for an Add and a Remove.
     */
    public record ResourceChange(String action, String logicalResourceId, String physicalResourceId,
                                 String resourceType, String replacement,
                                 List<String> scope, List<ChangeDetail> details) {
        public ResourceChange(String action, String logicalResourceId, String physicalResourceId,
                              String resourceType, String replacement) {
            this(action, logicalResourceId, physicalResourceId, resourceType, replacement, List.of(), List.of());
        }

        /**
         * A nested stack listed as modified with no detail of its own gets ChangeSource Automatic, which AWS
         * documents for an unchanged nested stack. The
         * <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/change-sets-for-nested-stacks.html">
         * AWS describe-change-set example</a> uses {@code Properties} for both the scope and target attribute,
         * {@code Never} for {@code RequiresRecreation}, and {@code Dynamic} for {@code Evaluation}.
         * It omits {@code Target.Name} and {@code CausingEntity}.
         */
        private ResourceChange withAutomaticNestedStack() {
            if (!"Modify".equals(action) || !STACK_TYPE.equals(resourceType) || !details.isEmpty()
                    || !REPLACEMENT_FALSE.equals(replacement)) {
                return this;
            }
            ChangeDetail detail = new ChangeDetail("Properties", null, "Never", "Dynamic", "Automatic", null);
            return new ResourceChange(action, logicalResourceId, physicalResourceId, resourceType, replacement,
                    List.of(detail.attribute()), List.of(detail));
        }

        private ResourceChange withDetails(Set<ChangeDetail> more) {
            if (more == null || more.isEmpty() || !"Modify".equals(action)) {
                return this;
            }
            Set<ChangeDetail> merged = new LinkedHashSet<>(details);
            merged.addAll(more);
            return new ResourceChange(action, logicalResourceId, physicalResourceId, resourceType, replacement,
                    changeScope(merged), List.copyOf(merged));
        }
    }

    /**
     * An AWS {@code ResourceChangeDetail}: {@code attribute} and {@code name} are its Target (no name
     * unless the attribute is Properties), {@code requiresRecreation} is set for Properties and Tags
     * only. A reference names its parameter, resource or resource attribute in {@code causingEntity}.
     */
    public record ChangeDetail(String attribute, String name, String requiresRecreation, String evaluation,
                               String changeSource, String causingEntity) {}

    private static List<String> changeScope(Collection<ChangeDetail> details) {
        return details.stream().map(ChangeDetail::attribute).distinct().toList();
    }

    private static final List<String> RESOURCE_ATTRIBUTES = List.of(
            "Metadata", "DeletionPolicy", "UpdateReplacePolicy", "UpdatePolicy");

    /**
     * The details of a resource the template diff found modified: one entry per property and per
     * resource-level attribute that differs, in the forms the diff compared ({@code comparedOld} and
     * {@code comparedNew}, null when the template did not resolve and the definitions as written were diffed).
     * See {@link #addDetails}.
     * {@code RequiresRecreation} is {@code Always} when the replacement decision's rule for the create-only
     * pointers at and under the property says the update recreates, and {@code Never} otherwise.
     * {@code Conditionally} preserves an output or provider decision that is known only during execution.
     */
    private List<ChangeDetail> changeDetails(String resourceType, String logicalId, JsonNode oldDef,
                                             JsonNode newDef, JsonNode comparedOld, JsonNode comparedNew,
                                             Set<String> changedParams, Set<String> changedConditions,
                                             ReplacementDecider decider) {
        List<ChangeDetail> details = new ArrayList<>();
        PropertyChanges.between(resourceType, true, oldDef.path("Properties"), newDef.path("Properties"),
                comparedOld != null ? comparedOld.path("Properties") : null,
                comparedNew != null ? comparedNew.path("Properties") : null)
                .byName().values().stream()
                .filter(c -> comparedOld != null
                        ? !comparedOld.path("Properties").path(c.name())
                                .equals(comparedNew.path("Properties").path(c.name()))
                        : c.kind() != PropertyChanges.Kind.UNCHANGED
                                || readsChange(c.current(), changedParams, changedConditions))
                .forEach(c -> {
                    boolean tags = "Tags".equals(c.name());
                    addDetails(details, tags ? "Tags" : "Properties", tags ? null : c.name(),
                            switch (decider.replacement(resourceType, logicalId, oldDef, newDef, c.name())) {
                                case ALWAYS -> "Always";
                                case CONDITIONAL -> "Conditionally";
                                case NEVER -> "Never";
                            }, c.prior(), c.current(), changedParams);
                });
        for (String attribute : RESOURCE_ATTRIBUTES) {
            JsonNode before = (comparedOld != null ? comparedOld : oldDef).path(attribute);
            JsonNode after = (comparedNew != null ? comparedNew : newDef).path(attribute);
            if (!before.equals(after)
                    || comparedOld == null && readsChange(newDef.path(attribute), changedParams, changedConditions)) {
                addDetails(details, attribute, null, null, oldDef.path(attribute), newDef.path(attribute),
                        changedParams);
            }
        }
        return details;
    }

    private boolean readsChange(JsonNode written, Set<String> changedParams, Set<String> changedConditions) {
        return written != null && (referencesAnyParameter(written, changedParams)
                || referencesAnyCondition(written, changedConditions));
    }

    /**
     * A difference in the written values is a static DirectModification, one that shows only after the
     * parameters or conditions are applied a dynamic one. Each changed parameter the written value reads
     * adds a static ParameterReference either way, as AWS reports a Ref of a changed parameter.
     */
    private void addDetails(List<ChangeDetail> details, String attribute, String name, String recreation,
                            JsonNode writtenBefore, JsonNode writtenAfter, Set<String> changedParams) {
        boolean written = !Objects.equals(writtenBefore, writtenAfter);
        details.add(new ChangeDetail(attribute, name, recreation, written ? "Static" : "Dynamic",
                "DirectModification", null));
        for (String parameter : new TreeSet<>(changedParams)) {
            if (writtenAfter != null && referencesAnyParameter(writtenAfter, Set.of(parameter))) {
                details.add(new ChangeDetail(attribute, name, recreation, "Static", "ParameterReference",
                        parameter));
            }
        }
    }

    private String resourcePhysicalId(Stack stack, String logicalId) {
        StackResource resource = stack.getResources().get(logicalId);
        return resource != null ? resource.getPhysicalId() : null;
    }

    public void signalResource(String stackName, String logicalId, String uniqueId, String status, String region) {
        if (stackName == null || stackName.isBlank()) {
            throw new AwsException("ValidationError", "StackName is required.", 400);
        }
        Stack stack = getStackOrThrow(stackName, region);
        resourceSignals.signal(stack.getStackId(), logicalId, uniqueId, status, event -> {
            StackResource resource = stack.getResources().get(logicalId);
            addEvent(stack, logicalId, resource.getPhysicalId(), resource.getResourceType(),
                    "UPDATE_IN_PROGRESS".equals(stack.getStatus()) ? "UPDATE_IN_PROGRESS" : "CREATE_IN_PROGRESS",
                    event);
        });
    }

    // ── ExecuteChangeSet ──────────────────────────────────────────────────────

    public Future<?> executeChangeSet(String stackName, String changeSetName, String region) {
        return executeChangeSet(stackName, changeSetName, region, regionResolver.getAccountId());
    }

    /** Executes CreateStack's initial change set with its creation rollback policy. */
    public Future<?> executeCreateChangeSet(String stackName, String changeSetName, String region,
                                            boolean disableRollback) {
        return executeCreateChangeSet(stackName, changeSetName, region, disableRollback, null);
    }

    public Future<?> executeCreateChangeSet(String stackName, String changeSetName, String region,
                                            boolean disableRollback, String clientRequestToken) {
        return executeCreateChangeSet(stackName, changeSetName, region,
                disableRollback ? OnFailure.DO_NOTHING : OnFailure.ROLLBACK, clientRequestToken);
    }

    Future<?> executeCreateChangeSet(String stackName, String changeSetName, String region,
                                     OnFailure onFailure, String clientRequestToken) {
        return claimAndSubmitExecution(stackName, changeSetName, region, regionResolver.getAccountId(),
                false, onFailure, clientRequestToken);
    }

    /**
     * Entry point for the {@code ExecuteChangeSet} operation itself, as opposed to the execute that
     * {@code CreateStack}/{@code UpdateStack} run internally right after creating their own change
     * set.
     *
     * <p>Real CloudFormation refuses to execute a change set that is not {@code AVAILABLE}, for
     * example one a failed SAM transform already marked {@code FAILED}/{@code UNAVAILABLE}: it
     * throws {@code InvalidChangeSetStatus}, naming the change set's ARN and its current status,
     * and leaves the stack exactly where it was. Routing that check through a separate entry point
     * keeps {@code CreateStack}/{@code UpdateStack} able to reach {@code CREATE_FAILED} (or its
     * update equivalent) when their own change set failed - executing it unconditionally is how
     * that failure surfaces on those paths, and floci must still expose it there.
     */
    public Future<?> executeChangeSetForRequest(String stackName, String changeSetName, String region) {
        return executeChangeSetForRequest(stackName, changeSetName, region, null, null);
    }

    /** As above, with ExecuteChangeSet's own DisableRollback, null where the change set's applies. */
    public Future<?> executeChangeSetForRequest(String stackName, String changeSetName, String region,
                                                Boolean disableRollback, String clientRequestToken) {
        return claimAndSubmitExecution(stackName, changeSetName, region, regionResolver.getAccountId(), true,
                disableRollback == null ? null : disableRollback ? OnFailure.DO_NOTHING : OnFailure.ROLLBACK,
                clientRequestToken);
    }

    /**
     * The execute {@code CreateStack} and {@code UpdateStack} run, as
     * {@link #executeChangeSet(String, String, String)}, for a request that carries a token.
     */
    public Future<?> executeChangeSetWithToken(String stackName, String changeSetName, String region,
                                               String clientRequestToken) {
        return executeChangeSetWithToken(stackName, changeSetName, region, false, clientRequestToken);
    }

    public Future<?> executeChangeSetWithToken(String stackName, String changeSetName, String region,
                                               boolean disableRollback, String clientRequestToken) {
        return claimAndSubmitExecution(stackName, changeSetName, region, regionResolver.getAccountId(), false,
                disableRollback ? OnFailure.DO_NOTHING : OnFailure.ROLLBACK, clientRequestToken);
    }

    /**
     * Refuses an update that does not disable rollback where the stack's last operation failed and was not undone:
     * "When you update a stack that's in a FAILED state, you must select Preserve successfully provisioned resources"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html).
     */
    void requireDisableRollbackWhenPaused(String stackName, String region, boolean disableRollback) {
        requireDisableRollbackWhenPaused(resolveStack(stackName, region, currentAccount()), disableRollback);
    }

    private static void requireDisableRollbackWhenPaused(Stack stack, boolean disableRollback) {
        if (stack != null && !disableRollback
                && ("CREATE_FAILED".equals(stack.getStatus()) || "UPDATE_FAILED".equals(stack.getStatus()))) {
            throw new AwsException("ValidationError", PAUSED_UPDATE_NEEDS_DISABLE_ROLLBACK.formatted(stack.getStatus()), 400);
        }
    }

    /**
     * Executes a change set, provisioning its resources into {@code accountId}'s namespace.
     *
     * <p>Provisioning runs on a background executor thread that has no inherited request scope, so
     * the downstream service calls would otherwise fall back to the default account. The resources
     * are materialized under a synthetic request scope bound to {@code accountId} so a single-stack
     * deployment lands in the caller's account, and a StackSet instance lands in its target account.
     *
     * <p>Unlike {@link #executeChangeSetForRequest}, this does not require the change set to be
     * {@code AVAILABLE}: {@code CreateStack}/{@code UpdateStack} call this directly right after
     * creating their own change set, and must still reach {@code CREATE_FAILED} (or its update
     * equivalent) when that change set failed, for example from a failed SAM transform. It still
     * refuses one that is already executing or has already executed.
     */
    public Future<?> executeChangeSet(String stackName, String changeSetName, String region, String accountId) {
        return executeChangeSet(stackName, changeSetName, region, accountId, StackSetRoles.DEFAULTS,
                OnFailure.ROLLBACK);
    }

    /**
     * As above, for an instance of a StackSet that deploys as {@code roles}. A
     * stack that fails to create is deleted: for a stack instance "the CreateStack call overrides the default setting
     * and sets the value of OnFailure to DELETE" (CreateStack in the API reference).
     */
    public Future<?> executeChangeSet(String stackName, String changeSetName, String region, String accountId,
                                      StackSetRoles roles) {
        return executeChangeSet(stackName, changeSetName, region, accountId, roles, OnFailure.DELETE);
    }

    private Future<?> executeChangeSet(String stackName, String changeSetName, String region, String accountId,
                                       StackSetRoles roles, OnFailure onCreateFailure) {
        return asStackSetInstance(accountId, region, roles,
                () -> claimAndSubmitExecution(stackName, changeSetName, region, accountId, false,
                        onCreateFailure, null));
    }

    private record ClaimedExecution(ChangeSet changeSet, boolean isCreate, StackEvent start, ExecutionIdentity identity,
                                    CompletableFuture<Void> done) {}

    private record DeferredDelete(List<String> retain, String roleArn, String clientRequestToken,
                                  ExecutionIdentity identity) {}

    private record ChangeSetState(String status, String executionStatus) {}

    private record StackMutationSnapshot(String status, String statusReason, Instant lastUpdatedTime,
                                         String changeSetId, boolean disableRollback,
                                         boolean deleteOnCreateFailure, String roleArn, String roleBoundaryArn,
                                         String clientRequestToken,
                                         List<StackEvent> events,
                                         List<StackOperation> operations,
                                         Map<String, ChangeSet> changeSets,
                                         Map<ChangeSet, ChangeSetState> changeSetStates,
                                         String stackPolicyBody, String templateBody, String originalTemplateBody) {}

    // compute() holds the stack's per-key lock for the whole claim, so only one racing execution can win.
    private Future<?> claimAndSubmitExecution(String stackNameOrArn, String changeSetName, String region,
                                              String accountId, boolean requireAvailable, OnFailure requested,
                                              String clientRequestToken) {
        String canonicalStackName = getStackForChangeSet(stackNameOrArn, changeSetName, region,
                accountId).getStackName();
        String partition = AwsRegions.partitionFor(region);
        ExecutionIdentity caller = operationCaller(accountId, region);

        ClaimedExecution[] claimed = new ClaimedExecution[1];
        StackMutationSnapshot[] snapshot = new StackMutationSnapshot[1];
        Stack stack = stacks.compute(stackKey(accountId, canonicalStackName, region), (k, existing) -> {
            if (existing == null) {
                throw new AwsException("ValidationError",
                        "Stack with id " + stackNameOrArn + " does not exist", 400);
            }
            ChangeSet cs = getChangeSetOrThrow(existing, changeSetName, region, accountId);
            String deletingStatus = reportedStackStatus(existing);
            if (deletionPreventsUpdate(deletingStatus)) {
                throw new AwsException("InvalidChangeSetStatus", "ChangeSet [" + cs.getChangeSetId()
                        + "] cannot be executed while its stack is in status [" + deletingStatus + "]", 400);
            }
            String executionStatus = cs.getExecutionStatus();
            boolean eligible = requireAvailable
                    ? "AVAILABLE".equals(executionStatus)
                    : executionStatus == null || !executionStatus.startsWith("EXECUTE_");
            if (!eligible) {
                throw invalidChangeSetStatus(cs);
            }
            String roleArn = cs.getRoleArn() != null ? cs.getRoleArn() : existing.getRoleArn();
            ExecutionIdentity identity = stackOutputRoles.executionIdentity(
                    roleArn, accountId, existing.getStackId(), partition, caller);
            boolean isCreate = "CREATE".equalsIgnoreCase(cs.getChangeSetType()) ||
                    "CREATE_IN_PROGRESS".equals(existing.getStatus());
            boolean isImport = "IMPORT".equalsIgnoreCase(cs.getChangeSetType());
            DeploymentConfig deployment = cs.getDeploymentConfig();
            if (requested != null && cs.getOnStackFailure() != null) {
                throw new AwsException("ValidationError", "Either DisableRollback or OnStackFailure can be specified, "
                        + "but not both. Validation error as OnStackFailure parameter was specified during "
                        + "CreateChangeSet.", 400);
            }
            OnFailure onFailure = requested != null ? requested
                    : cs.getOnStackFailure() != null ? OnFailure.valueOf(cs.getOnStackFailure())
                    : deployment != null && deployment.disableRollback() ? OnFailure.DO_NOTHING : OnFailure.ROLLBACK;
            if (!isCreate && !isImport) {
                requireDisableRollbackWhenPaused(existing, onFailure == OnFailure.DO_NOTHING);
            }
            snapshot[0] = snapshot(existing);
            ExecutionIdentity capped = capRoles(existing,
                    roleBoundary(caller) != null ? roleBoundary(caller) : cs.getDelegatedRoleBoundaryArn(), identity);
            if (!isImport) {
                existing.setDisableRollback(onFailure == OnFailure.DO_NOTHING);
                existing.setDeploymentMode(deployment == null || DeploymentConfig.STANDARD.equals(deployment.mode())
                        ? null : deployment.mode());
            }
            if (isCreate) {
                existing.setSettings(cs.getSettings());
            } else {
                existing.setUpcomingSettings(cs.getSettings());
            }
            if (!isCreate && !isImport && "CREATE_FAILED".equals(existing.getStatus())) {
                // Without a last stable state, which tells this stack from one whose first update fails.
                existing.setDeployedTemplateBody(Objects.requireNonNullElse(existing.getTemplateBody(), "{}"));
            }
            if (!isImport && existing.getDeployedTemplateBody() != null
                    && "IMPORT_ROLLBACK_COMPLETE".equals(existing.getStatus())) {
                // "A last known stable state includes any status in a *_COMPLETE", this one too
                // (https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_RollbackStack.html).
                existing.setLastStableState(snapshotForUpdate(existing)
                        .deployedFrom(existing.getDeployedTemplateBody()));
            }
            if (isCreate) {
                existing.setDeleteOnCreateFailure(onFailure == OnFailure.DELETE);
            }
            cs.setExecutionStatus("EXECUTE_IN_PROGRESS");
            if (requireAvailable) {
                // CloudFormation deletes every other change set on the stack once one of them executes.
                synchronized (existing.getChangeSets()) {
                    existing.getChangeSets().values().removeIf(other -> other != cs);
                }
            } else {
                for (ChangeSet other : existing.changeSetsSnapshot().values()) {
                    if (other != cs && "AVAILABLE".equals(other.getExecutionStatus())) {
                        other.setExecutionStatus("OBSOLETE");
                    }
                }
            }
            existing.setRoleArn(roleArn);
            if (isCreate && cs.getStackPolicyBody() != null) {
                existing.setStackPolicyBody(cs.getStackPolicyBody());
            }
            if (isCreate) {
                // The stack has its template once CreateStack answers, as GetTemplate and GetTemplateSummary read
                // it on AWS, not only once its creation starts, which waits for a free operation thread.
                existing.setOriginalTemplateBody(cs.getTemplateBody());
                existing.setTemplateBody(cs.getProcessedTemplateBody() != null
                        ? cs.getProcessedTemplateBody()
                        : cs.getTemplateBody());
            }
            String status = isImport ? "IMPORT_IN_PROGRESS" : isCreate ? "CREATE_IN_PROGRESS" : "UPDATE_IN_PROGRESS";
            existing.setClientRequestToken(clientRequestToken);
            existing.setStatus(status);
            if (requireAvailable) {
                existing.setChangeSetId(cs.getChangeSetId());
            }
            if (requireAvailable || !isCreate) {
                // A stack CreateStack makes has no update yet; one a change set makes has, on AWS.
                existing.setLastUpdatedTime(now());
            }
            StackEvent start = recordEvent(existing, existing.getStackName(), existing.getStackId(),
                    STACK_TYPE, status, USER_INITIATED);
            cs.setExecutionOperationId(existing.getOperations().getLast().getOperationId());
            CompletableFuture<Void> done = new CompletableFuture<>();
            runningExecutions.put(existing.getStackId(), done);
            claimed[0] = new ClaimedExecution(cs, isCreate, start, capped, done);
            return existing;
        });
        try {
            persistStack(stack);
            return submitExecution(stack, claimed[0], region, accountId);
        } catch (RuntimeException e) {
            try {
                if (e instanceof AwsException aws && "LimitExceededException".equals(aws.getErrorCode())) {
                    Stack restored = restoreStack(accountId, canonicalStackName, region, snapshot[0]);
                    if (restored != null) {
                        persistStack(restored);
                    }
                }
            } finally {
                endExecution(stack, claimed[0].done(), region, accountId);
            }
            throw e;
        }
    }

    private AwsException invalidChangeSetStatus(ChangeSet cs) {
        String detail = "FAILED".equals(cs.getStatus())
                ? "status of [" + cs.getStatus() + "]"
                : "execution status of [" + cs.getExecutionStatus() + "]";
        return new AwsException("InvalidChangeSetStatus",
                "ChangeSet [" + cs.getChangeSetId() + "] cannot be executed in its current " + detail, 400);
    }

    private Future<?> submitExecution(Stack stack, ClaimedExecution claimed, String region, String accountId) {
        ChangeSet cs = claimed.changeSet();
        Map<String, String> params = cs.getParameters() != null ? cs.getParameters() : Map.of();

        return submitOperation(claimed.identity(), () -> RequestScopes.runAs(accountId, region, () -> {
            publish(stack, claimed.start());
            try {
                if ("IMPORT".equalsIgnoreCase(cs.getChangeSetType())) {
                    synchronized (importOwnershipLock) {
                        executeImport(stack, cs, region, accountId, claimed.identity());
                    }
                } else {
                    executeTemplate(stack, cs.getTemplateBody(), changeSetExecutionTemplate(cs), params, cs.getTags(), claimed.isCreate(),
                            region, accountId, claimed.identity(), cs.getStackPolicyBody(), cs.getResourceTypes(),
                            false, stack.isDisableRollback(), cs.getCreation() == null && !cs.isDisableValidation(),
                            RollbackSkips.NONE);
                }
                String status = stack.getStatus();
                boolean deleted = "DELETE_COMPLETE".equals(status);
                cs.setExecutionStatus(status != null && (deleted || status.contains("ROLLBACK") || status.endsWith("_FAILED"))
                    ? "EXECUTE_FAILED" : "EXECUTE_COMPLETE");
                if (cs.getProcessedTemplateBody() == null && "EXECUTE_COMPLETE".equals(cs.getExecutionStatus())) {
                    cs.setProcessedTemplateBody(stack.getTemplateBody());
                }
                if (!deleted) {
                    persistStack(stack);
                }
            } catch (RuntimeException | Error e) {
                LOG.errorv(e, "Stack {0} execution aborted unexpectedly", stack.getStackName());
                throw e;
            } finally {
                endExecution(stack, claimed.done(), region, accountId);
            }
        }));
    }

    /**
     * Ends an execution and runs the delete requested while it ran, if any. Both happen under the
     * stack's lock, so a DeleteStack either defers to the execution or finds it ended and deletes the
     * stack itself; it never deletes alongside a running execution. An execution that a newer one
     * has replaced leaves the deferred delete to the newer one, which the delete is waiting on.
     * {@code done} fails when the deferred delete does, as the future of a delete started directly.
     */
    private void endExecution(Stack stack, CompletableFuture<Void> done, String region, String accountId) {
        String stackId = stack.getStackId();
        List<DeferredDelete> deferred = new ArrayList<>(1);
        StackEvent[] start = new StackEvent[1];
        try {
            stacks.compute(stackKey(accountId, stack.getStackName(), region), (k, existing) -> {
                if (!runningExecutions.remove(stackId, done)) {
                    return existing;
                }
                waitConditionSignals.clearCancellation(stackId);
                DeferredDelete deletion = deferredDeletes.get(stackId);
                if (deletion == null) {
                    return existing;
                }
                try {
                    if (existing != null && stackId.equals(existing.getStackId())) {
                        existing.setRoleArn(deletion.roleArn());
                        existing.setClientRequestToken(deletion.clientRequestToken());
                        start[0] = startDelete(existing, deletion.retain());
                        deferred.add(deletion);
                    }
                } finally {
                    deferredDeletes.remove(stackId, deletion);
                }
                return existing;
            });
            if (!deferred.isEmpty()) {
                DeferredDelete deletion = deferred.getFirst();
                CloudFormationExecutionScope.run(deletion.identity(), () -> {
                    publish(stack, start[0]);
                    deleteStackResources(stack, deletion.retain(), region, accountId);
                });
            }
            done.complete(null);
        } catch (RuntimeException e) {
            LOG.errorv(e, "Stack {0} execution cleanup failed", stack.getStackName());
            done.completeExceptionally(e);
        }
    }

    /** Moves the stack to DELETE_IN_PROGRESS; the delete sends the event of it as it begins. */
    private StackEvent startDelete(Stack stack, List<String> retain) {
        stack.setRetainResources(retain);
        stack.setStatusReason(null);
        stack.setStatus("DELETE_IN_PROGRESS");
        return recordEvent(stack, stack.getStackName(), stack.getStackId(),
                STACK_TYPE, "DELETE_IN_PROGRESS", USER_INITIATED);
    }

    // ── DeleteChangeSet ───────────────────────────────────────────────────────

    public void deleteChangeSet(String stackName, String changeSetName, String region) {
        String accountId = currentAccount();
        boolean byArnAlone = (stackName == null || stackName.isBlank())
                && AwsArnUtils.looksLikeArn(changeSetName);
        Stack stack = byArnAlone
                ? findStackForChangeSetArn(changeSetName, region, accountId)
                : getStackForChangeSet(stackName, changeSetName, region, accountId);
        ChangeSet cs = stack == null ? null : findChangeSet(stack, changeSetName, region, accountId);
        if (cs == null) {
            // CloudFormation answers success for a change set the stack does not have, whatever
            // the stack's status, named by its stack and name or by its ARN alone (measured,
            // eu-west-1, 2026-10-04 and 2026-10-17). The AWS CDK deletes its
            // change set by name before every deploy and relies on it, since it deletes the one
            // that had nothing to change.
            return;
        }
        stack.getChangeSets().remove(cs.getChangeSetName());
        persistStack(stack);
    }

    // ── DeleteStack ───────────────────────────────────────────────────────────

    public void deleteStack(String stackName, List<String> retainResources, String region) {
        deleteStack(stackName, retainResources, region, regionResolver.getAccountId());
    }

    public Future<?> deleteStackWithRole(String stackName, List<String> retainResources, String region,
                                         String roleArn, String clientRequestToken) {
        return deleteStack(stackName, retainResources, region, currentAccount(), roleArn, clientRequestToken);
    }

    /**
     * Deletes a StackSet instance's stack in {@code accountId}, as the instance: the resources are removed as the
     * target account's execution role, not as the administrator who asked ({@link #asStackSetInstance}).
     */
    public Future<?> deleteStack(String stackName, String region, String accountId) {
        return deleteStack(stackName, region, accountId, StackSetRoles.DEFAULTS);
    }

    /** As above, for an instance of a StackSet that deploys as {@code roles}. */
    public Future<?> deleteStack(String stackName, String region, String accountId, StackSetRoles roles) {
        return asStackSetInstance(accountId, region, roles, () -> deleteStack(stackName, List.of(), region, accountId));
    }

    /**
     * Deletes a stack, removing its resources from {@code accountId}'s namespace. The account must
     * match the one the resources were provisioned into (the caller's account for a single-stack
     * deployment, or the target account for a StackSet instance). {@code retainResources} names
     * resources of a {@code DELETE_FAILED} stack that the delete leaves in place, as AWS allows
     * only from that status.
     *
     * @return a future that completes when the resources have been removed; already-gone stacks
     *         complete immediately. Callers that need synchronous deletion (e.g. StackSet instance
     *         removal) can await it. It fails when the delete is canceled because another stack
     *         imports an export of this one.
     */
    public Future<?> deleteStack(String stackName, List<String> retainResources, String region, String accountId) {
        return deleteStack(stackName, retainResources, region, accountId, null, null);
    }

    /** Deletes in the caller's account with the request's token and the stack's existing role. */
    public Future<?> deleteStackForRequest(String stackName, List<String> retainResources, String region,
                                           String clientRequestToken) {
        return deleteStack(stackName, retainResources, region, regionResolver.getAccountId(), null, clientRequestToken);
    }

    private Future<?> deleteStack(String stackName, List<String> retainResources, String region, String accountId,
                                   String roleArn, String clientRequestToken) {
        validateRetainResources(retainResources);
        purgeExpiredDeletedStacks();
        Stack stack = resolveStack(stackName, region, accountId);
        if (stack == null) {
            if (AwsArnUtils.looksLikeArn(stackName)) {
                try {
                    AwsArnUtils.Arn arn = AwsArnUtils.parse(stackName);
                    if (!accountId.equals(arn.accountId()) || !region.equals(arn.region())) {
                        throw new AwsException("ValidationError",
                                "Stack with id " + stackName + " does not exist", 400);
                    }
                } catch (IllegalArgumentException e) {
                    throw new AwsException("ValidationError",
                            "Stack with id " + stackName + " does not exist", 400);
                }
            }
            return CompletableFuture.completedFuture(null); // Already gone — no-op
        }
        // The check, the move to DELETE_IN_PROGRESS and the submission are one step under the
        // stack's lock. A retried or racing delete therefore finds either the stack as it was or a
        // deletion already running, and starts no second one; a stack that took this name since it
        // was resolved is a different stack, and is left alone.
        String stackId = stack.getStackId();
        List<String> retain = List.copyOf(retainResources);
        Future<?>[] submitted = new Future<?>[1];
        stacks.compute(stackKey(accountId, stack.getStackName(), region), (k, existing) -> {
            if (existing == null || !existing.getStackId().equals(stackId)) {
                return existing;
            }
            if (isBeingDeleted(existing.getStatus())) {
                // A retry of the running delete is a no-op; one that would retain otherwise is refused.
                if ("DELETE_IN_PROGRESS".equals(existing.getStatus()) && !retain.equals(existing.getRetainResources())) {
                    throw new AwsException("ValidationError",
                            RETAIN_DIFFERS_FROM_DELETE.formatted(existing.getStackId()), 400);
                }
                return existing;
            }
            requireNoTerminationProtection(existing);
            if (!retain.isEmpty()) {
                if (!"DELETE_FAILED".equals(existing.getStatus())) {
                    throw new AwsException("ValidationError",
                            RETAIN_STACK_NOT_DELETE_FAILED.formatted(existing.getStackId()), 400);
                }
                for (String logicalId : retain) {
                    StackResource resource = existing.getResources().get(logicalId);
                    if (resource == null || "DELETE_COMPLETE".equals(resource.getStatus())) {
                        throw new AwsException("ValidationError", RETAIN_INVALID_STATE, 400);
                    }
                }
            }
            String exportInUse = exportInUseByDelete(existing);
            if (exportInUse != null) {
                // AWS accepts the call, then cancels the delete without the stack leaving its status. A caller that
                // waits for the deletion, such as a StackSet instance removal, is told it did not happen.
                cancelDelete(existing, exportInUse);
                submitted[0] = CompletableFuture.failedFuture(new IllegalStateException(exportInUse));
                return existing;
            }
            String selectedRole = roleArn != null ? roleArn : existing.getRoleArn();
            stackOutputRoles.validateExecutionRole(
                    selectedRole, accountId, existing.getStackId(), AwsRegions.partitionFor(region));
            CompletableFuture<Void> running = runningExecutions.get(existing.getStackId());
            if (running != null) {
                // Keep the deferred request's role, token and identity separate from the running execution.
                ExecutionIdentity identity = stackOutputRoles.executionIdentity(
                        selectedRole, accountId, existing.getStackId(), AwsRegions.partitionFor(region),
                        operationCaller(accountId, region));
                deferredDeletes.putIfAbsent(existing.getStackId(),
                        new DeferredDelete(retain, selectedRole, clientRequestToken, identity));
                waitConditionSignals.cancel(existing.getStackId());
                submitted[0] = running;
                return existing;
            }
            StackMutationSnapshot snapshot = snapshot(existing);
            existing.setRoleArn(selectedRole);
            existing.setClientRequestToken(clientRequestToken);
            StackEvent start = startDelete(existing, retain);
            try {
                ExecutionIdentity identity = stackOutputRoles.executionIdentity(
                        selectedRole, accountId, existing.getStackId(), AwsRegions.partitionFor(region),
                        operationCaller(accountId, region));
                submitted[0] = submitOperation(identity, () -> RequestScopes.runAs(accountId, region, () -> {
                    publish(existing, start);
                    deleteStackResources(existing, retain, region, accountId);
                }));
            } catch (AwsException e) {
                restore(existing, snapshot);
                throw e;
            }
            return existing;
        });
        return submitted[0] != null ? submitted[0] : CompletableFuture.completedFuture(null);
    }

    /** Real AWS rejects deletion of a protected stack and leaves it unchanged. */
    private static void requireNoTerminationProtection(Stack stack) {
        if (stack.isEnableTerminationProtection()) {
            throw new AwsException("ValidationError", "Stack [" + stack.getStackId()
                    + "] cannot be deleted while TerminationProtection is enabled", 400);
        }
    }

    /**
     * Refuses a malformed {@code RetainResources} as AWS does, before the stack is looked up: a
     * logical id outside 1 to 255 characters, then one named twice.
     */
    private static void validateRetainResources(List<String> retainResources) {
        if (retainResources.stream().anyMatch(id -> id.isEmpty() || id.codePointCount(0, id.length()) > 255)) {
            throw SmithyValidationErrors.validationError("Value '" + retainResources + "' at 'resourcesToRetain'"
                    + " failed to satisfy constraint: Member must satisfy constraint: [Member must have length"
                    + " less than or equal to 255, Member must have length greater than or equal to 1]");
        }
        if (new HashSet<>(retainResources).size() != retainResources.size()) {
            throw new AwsException("ValidationError", RETAIN_NOT_UNIQUE, 400);
        }
    }

    // ── Operations a stopped process left unfinished ──────────────────────────

    /**
     * Takes up each stack stored in the middle of an operation, whose process is gone: AWS has no request that ends an
     * {@code _IN_PROGRESS} status, so the stack would keep it. A delete goes on and a create is rolled back, both on
     * the operation executor. An update is left for the caller to roll back or delete, and one that was only cleaning
     * up is complete, by what the User Guide says of each status
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/view-stack-events.html#cfn-console-view-stack-data-resources-status-codes).
     */
    private void settleInterruptedOperations() {
        // The stored statuses, as what becomes of a nested stack depends on what its parent was doing.
        Map<String, String> interrupted = new LinkedHashMap<>();
        for (Stack stack : stacks.values()) {
            if (stack.getStackId() != null && interruptedOperation(stack.getStatus()) != null) {
                interrupted.put(stack.getStackId(), stack.getStatus());
            }
        }
        if (interrupted.isEmpty()) {
            return;
        }
        List<Stack> unfinished = stacks.values().stream()
                .filter(stack -> interrupted.containsKey(stack.getStackId())).toList();
        trackNestedStacks(unfinished);
        // Taken up once every stack is settled, as a root's rollback or delete works on its nested stacks too.
        List<Runnable> resumed = new ArrayList<>();
        for (Stack stack : unfinished) {
            // A nested stack that waited for the root to end its update is undone with a root that was not done.
            String status = isUndoneWithItsRoot(stack, interrupted) ? "UPDATE_IN_PROGRESS" : stack.getStatus();
            String reason = "Floci stopped before the " + interruptedOperation(status) + " of the stack finished.";
            LOG.warnv("Stack {0} was {1} when Floci stopped", stack.getStackName(), status);
            try {
                settleInterruptedOperation(stack, status, interrupted.get(stack.getParentId()), reason, resumed);
            } catch (RuntimeException e) {
                LOG.errorv(e, "Could not settle stack {0}, which was {1} when Floci stopped", stack.getStackName(), status);
            }
        }
        resumed.forEach(Runnable::run);
    }

    private boolean isUndoneWithItsRoot(Stack nested, Map<String, String> interrupted) {
        Stack stack = nested;
        while (stack != null && stack.getUpdateRollbackSnapshot() != null
                && "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS".equals(interrupted.get(stack.getStackId()))) {
            String parentId = stack.getParentId();
            String parentStatus = interrupted.get(parentId);
            if ("UPDATE_IN_PROGRESS".equals(parentStatus) || "UPDATE_ROLLBACK_IN_PROGRESS".equals(parentStatus)) {
                return true;
            }
            stack = stacks.values().stream().filter(other -> Objects.equals(parentId, other.getStackId()))
                    .findFirst().orElse(null);
        }
        return false;
    }

    /** What a stack in the status is doing, or null for a status that no operation holds. */
    private static String interruptedOperation(String status) {
        return switch (status == null ? "" : status) {
            case "CREATE_IN_PROGRESS" -> "create";
            case "ROLLBACK_IN_PROGRESS" -> "create rollback";
            case "DELETE_IN_PROGRESS" -> "delete";
            case "UPDATE_IN_PROGRESS" -> "update";
            case "UPDATE_ROLLBACK_IN_PROGRESS" -> "update rollback";
            case "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS" -> "update cleanup";
            case "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS" -> "update rollback cleanup";
            case "IMPORT_IN_PROGRESS", "IMPORT_ROLLBACK_IN_PROGRESS" -> "import";
            default -> null;
        };
    }

    private void settleInterruptedOperation(Stack stack, String status, String parentStatus, String reason,
                                            List<Runnable> resumed) {
        settleInterruptedResources(stack, status, reason);
        for (ChangeSet changeSet : stack.changeSetsSnapshot().values()) {
            if ("EXECUTE_IN_PROGRESS".equals(changeSet.getExecutionStatus())) {
                changeSet.setExecutionStatus("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS".equals(status)
                        ? "EXECUTE_COMPLETE" : "EXECUTE_FAILED");
            }
        }
        switch (status) {
            case "CREATE_IN_PROGRESS", "ROLLBACK_IN_PROGRESS" -> {
                if (stack.isDisableRollback() || stack.getParentId() != null) {
                    // Neither deletes anything: a parent's rollback or delete does it for a nested stack.
                    rollbackFailedExecution(stack, stack.getRegion(), true, reason, null, Set.of(), null);
                } else {
                    resumed.add(() -> resumeInterrupted(stack, "ROLLBACK_FAILED", () ->
                            rollbackFailedExecution(stack, stack.getRegion(), true, reason, null, Set.of(), null)));
                    persistStack(stack);
                }
            }
            case "DELETE_IN_PROGRESS" -> {
                if (parentStatus == null) {
                    resumed.add(() -> resumeInterrupted(stack, "DELETE_FAILED", () -> deleteStackResources(
                            stack, stack.getRetainResources(), stack.getRegion(), ownerAccount(stack))));
                    recordEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, status, reason);
                    persistStack(stack);
                } else {
                    // The parent's operation deletes it again, where the parent's create is what is undone as such.
                    settle(stack, "CREATE_IN_PROGRESS".equals(parentStatus) || "ROLLBACK_IN_PROGRESS".equals(parentStatus)
                            ? "CREATE_FAILED" : "DELETE_FAILED", reason);
                }
            }
            case "UPDATE_IN_PROGRESS", "UPDATE_ROLLBACK_IN_PROGRESS" -> settle(stack, "UPDATE_ROLLBACK_FAILED", reason);
            // The update is committed. What it still had to delete stays on the stack for its next update or its delete.
            case "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS" -> {
                stack.setUpdateRollbackSnapshot(null);
                stack.setUpdateRollbackResourceIds(null);
                stack.adoptUpcomingSettings();
                settle(stack, "UPDATE_COMPLETE", reason);
            }
            case "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS" -> {
                stack.setUpdateRollbackSnapshot(null);
                stack.setUpdateRollbackResourceIds(null);
                settle(stack, "UPDATE_ROLLBACK_COMPLETE", reason);
            }
            // An import changes no resource, and stores nothing of itself on the stack before it is complete.
            default -> settle(stack, "IMPORT_ROLLBACK_COMPLETE", reason);
        }
    }

    /**
     * Gives the resources of the interrupted operation a status that its rollback, a delete and {@code ResourcesToSkip}
     * act on. A resource being created has a physical id only where it was made and waited for its signals, or is a
     * nested stack; without one nothing says whether it exists.
     */
    private void settleInterruptedResources(Stack stack, String status, String reason) {
        List<String> owed = "UPDATE_IN_PROGRESS".equals(status) || "UPDATE_ROLLBACK_IN_PROGRESS".equals(status)
                ? Objects.requireNonNullElse(stack.getUpdateRollbackResourceIds(), List.of()) : List.of();
        StackUpdateSnapshot previous = stack.getUpdateRollbackSnapshot();
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            String settled = null;
            if ("CREATE_IN_PROGRESS".equals(resource.getStatus())) {
                settled = "CREATE_FAILED";
                if (resource.getPhysicalId() != null) {
                    resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
                }
            } else if ("UPDATE_IN_PROGRESS".equals(resource.getStatus()) || owed.contains(resource.getLogicalId())
                    && previous != null && previous.resources().containsKey(resource.getLogicalId())) {
                settled = "UPDATE_FAILED";
            }
            if (settled != null) {
                resource.setStatus(settled);
                resource.setStatusReason(reason);
                addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(), resource.getResourceType(),
                        settled, reason);
            }
        }
    }

    /** Gives the resource of each nested stack that one of {@code parents} was creating its id, as its end would. */
    private void trackNestedStacks(List<Stack> parents) {
        for (Stack parent : parents) {
            for (Stack nested : stacks.values()) {
                if (!Objects.equals(parent.getStackId(), nested.getParentId())) {
                    continue;
                }
                for (StackResource resource : parent.resourcesSnapshot().values()) {
                    if (STACK_TYPE.equals(resource.getResourceType()) && resource.getPhysicalId() == null
                            && nested.getStackName().equals(parent.getStackName() + "-" + resource.getLogicalId())) {
                        resource.setPhysicalId(nested.getStackId());
                    }
                }
            }
        }
    }

    private void settle(Stack stack, String status, String reason) {
        stack.setStatusReason(reason);
        addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, status, reason);
        stack.setStatus(status);
        persistStack(stack);
    }

    /**
     * Runs the rest of an interrupted operation, which no request asks for: it acts as the stack's service role, and
     * without one as nobody, so that IAM enforcement refuses it what it checks and the stack ends {@code failed}.
     */
    private void resumeInterrupted(Stack stack, String failed, Runnable operation) {
        String region = stack.getRegion();
        String accountId = ownerAccount(stack);
        CompletableFuture<Void> done = new CompletableFuture<>();
        boolean deletes = "DELETE_IN_PROGRESS".equals(stack.getStatus());
        if (!deletes) {
            // A DeleteStack waits for the rollback, as for that of a running create.
            runningExecutions.put(stack.getStackId(), done);
        }
        try {
            executor.execute(() -> RequestScopes.runAs(accountId, region, () -> {
                try {
                    ExecutionIdentity identity = stackOutputRoles.executionIdentity(stack.getRoleArn(), accountId,
                            stack.getStackId(), AwsRegions.partitionFor(region), operationCaller(accountId, region));
                    CloudFormationExecutionScope.run(identity, operation);
                } catch (RuntimeException | Error e) {
                    LOG.errorv("Stack {0} could not be taken up again: {1}", stack.getStackName(), e.getMessage());
                    if (interruptedOperation(stack.getStatus()) != null) {
                        settle(stack, failed, e.getMessage());
                    }
                } finally {
                    if (!deletes) {
                        endExecution(stack, done, region, accountId);
                    }
                }
            }));
        } catch (RejectedExecutionException e) {
            settle(stack, failed, operationLimitExceeded().getMessage());
            if (!deletes) {
                endExecution(stack, done, region, accountId);
            }
        }
    }

    // ── ContinueUpdateRollback ────────────────────────────────────────────────

    /**
     * Retries the rollback of a stack in {@code UPDATE_ROLLBACK_FAILED}, the only status AWS accepts
     * it from; any other status is refused here, before anything changes, as is a malformed request
     * or a forced rollback that also names skips. The status check and the move to
     * {@code UPDATE_ROLLBACK_IN_PROGRESS} are one step under the stack's lock, so a racing update or
     * second retry is refused. Everything else, the {@code resourcesToSkip} checks against the stack
     * included, runs on the operation executor, because AWS accepts the call and reports a bad skip
     * as the reason the rollback failed again.
     */
    public Future<?> continueUpdateRollback(
            String stackNameOrArn, List<String> resourcesToSkip, boolean forceRollback, String region) {
        return continueUpdateRollback(stackNameOrArn, resourcesToSkip, forceRollback, region, null);
    }

    public Future<?> continueUpdateRollback(
            String stackNameOrArn, List<String> resourcesToSkip, boolean forceRollback, String region,
            String clientRequestToken) {
        return continueUpdateRollback(stackNameOrArn, resourcesToSkip, forceRollback, region, null, clientRequestToken);
    }

    public Future<?> continueUpdateRollback(
            String stackNameOrArn, List<String> resourcesToSkip, boolean forceRollback, String region, String roleArn,
            String clientRequestToken) {
        validateContinueUpdateRollback(stackNameOrArn, resourcesToSkip);
        if (forceRollback && !resourcesToSkip.isEmpty()) {
            throw new AwsException("ValidationError", FORCE_WITH_SKIPS, 400);
        }
        List<String> skips = List.copyOf(resourcesToSkip);
        return claimRollback(stackNameOrArn, region, roleArn, clientRequestToken, existing -> {
            if (!"UPDATE_ROLLBACK_FAILED".equals(existing.getStatus())) {
                throw new AwsException("ValidationError", CONTINUE_ROLLBACK_REFUSED, 400);
            }
            return "UPDATE_ROLLBACK_IN_PROGRESS";
        }, CONTINUE_ROLLBACK_REFUSED, (stack, identity) ->
                resumeUpdateRollback(stack, new Continuation(skips, forceRollback, identity), region)).done();
    }

    /**
     * RollbackStack: "Rolls back the specified stack to the last known stable state from CREATE_FAILED or
     * UPDATE_FAILED stack statuses. This operation will delete a stack if it doesn't contain a last known stable state"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_RollbackStack.html). With
     * {@code retainExceptOnCreate} the resources created since that state are deleted even where their
     * {@code DeletionPolicy} is {@code Retain}.
     */
    ClaimedRollback rollbackStack(String stackNameOrArn, boolean retainExceptOnCreate, String region, String roleArn,
                                  String clientRequestToken) {
        validateStackName(stackNameOrArn);
        return claimRollback(stackNameOrArn, region, roleArn, clientRequestToken, existing -> {
            if (!Set.of("CREATE_FAILED", "UPDATE_FAILED").contains(existing.getStatus())) {
                throw new AwsException("ValidationError",
                        ROLLBACK_REFUSED.formatted(existing.getStackId(), reportedStackStatus(existing)), 400);
            }
            if (existing.getLastStableState() != null) {
                return "UPDATE_ROLLBACK_IN_PROGRESS";
            }
            requireNoTerminationProtection(existing);
            return "DELETE_IN_PROGRESS";
        }, null, (stack, identity) -> {
            if (retainExceptOnCreate) {
                deleteCreatedResourcesToo(stack);
            }
            if (stack.getLastStableState() == null) {
                deleteAsCreateRollback(stack, region);
            } else {
                rollBackToStableState(stack, RollbackSkips.NONE, identity, region);
            }
        });
    }

    record ClaimedRollback(String stackId, String operationId, Future<?> done) {}

    /**
     * Moves the stack to the status {@code claim} answers for it, unless that refuses, and runs {@code rollback} on the
     * operation executor. A stack whose delete waits is refused, with {@code refusal} where the action has its own. The
     * rollback may make a role again that is gone, so the stack carries the caller's boundary as from an update.
     */
    private ClaimedRollback claimRollback(String stackNameOrArn, String region, String roleArn,
                                          String clientRequestToken, Function<Stack, String> claim, String refusal,
                                          BiConsumer<Stack, ExecutionIdentity> rollback) {
        String accountId = currentAccount();
        Stack found = resolveStack(stackNameOrArn, region, accountId);
        if (found == null) {
            throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(stackNameOrArn), 400);
        }
        // The role a request names is refused before the stack's status is.
        stackOutputRoles.validateExecutionRole(roleArn, accountId, found.getStackId(),
                AwsRegions.partitionFor(region));
        // Refused before the stack changes too, where the caller's session has ended.
        ExecutionIdentity caller = operationCaller(accountId, region);
        String stackName = found.getStackName();
        StackMutationSnapshot[] snapshot = new StackMutationSnapshot[1];
        ExecutionIdentity[] identity = new ExecutionIdentity[1];
        StackEvent[] start = new StackEvent[1];
        String[] operationId = new String[1];
        CompletableFuture<Void> done = new CompletableFuture<>();
        Stack stack = stacks.compute(stackKey(accountId, stackName, region), (k, existing) -> {
            if (existing == null) {
                throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(stackNameOrArn), 400);
            }
            String status = claim.apply(existing);
            if (deferredDeletes.containsKey(existing.getStackId())) {
                throw new AwsException("ValidationError", refusal != null ? refusal
                        : ROLLBACK_REFUSED.formatted(existing.getStackId(), reportedStackStatus(existing)), 400);
            }
            String selectedRole = roleArn != null ? roleArn : existing.getRoleArn();
            ExecutionIdentity executing = stackOutputRoles.executionIdentity(
                    selectedRole, accountId, existing.getStackId(), AwsRegions.partitionFor(region), caller);
            snapshot[0] = snapshot(existing);
            existing.setRoleArn(selectedRole);
            identity[0] = capRoles(existing, roleBoundary(caller), executing);
            existing.setClientRequestToken(clientRequestToken);
            existing.setStatus(status);
            runningExecutions.put(existing.getStackId(), done);
            if ("UPDATE_ROLLBACK_FAILED".equals(snapshot[0].status())) {
                StackOperations.begin(existing, StackOperations.CONTINUE_ROLLBACK, now());
            }
            start[0] = recordEvent(existing, existing.getStackName(), existing.getStackId(), STACK_TYPE, status,
                    USER_INITIATED);
            operationId[0] = existing.getOperations().getLast().getOperationId();
            return existing;
        });
        try {
            persistStack(stack);
            return new ClaimedRollback(stack.getStackId(), operationId[0],
                    submitOperation(identity[0], () -> RequestScopes.runAs(accountId, region, () -> {
                        try {
                            publish(stack, start[0]);
                            rollback.accept(stack, identity[0]);
                        } finally {
                            endExecution(stack, done, region, accountId);
                        }
                    })));
        } catch (RuntimeException e) {
            try {
                if (e instanceof AwsException aws && "LimitExceededException".equals(aws.getErrorCode())) {
                    Stack restored = restoreStack(accountId, stackName, region, snapshot[0]);
                    if (restored != null) {
                        persistStack(restored);
                    }
                }
            } finally {
                endExecution(stack, done, region, accountId);
            }
            throw e;
        }
    }

    /**
     * Refuses a malformed ContinueUpdateRollback request as AWS does, before the stack is looked up:
     * every constraint violation of {@code StackName} and {@code ResourcesToSkip} in one
     * {@code ValidationError}, with AWS's texts. A skip has no length limit.
     */
    private static void validateContinueUpdateRollback(String stackNameOrArn, List<String> resourcesToSkip) {
        List<String> violations = stackNameViolations(stackNameOrArn);
        if (resourcesToSkip.stream().anyMatch(skip -> !RESOURCE_TO_SKIP.matcher(skip).matches())) {
            violations.add("Value '" + resourcesToSkip + "' at 'resourcesToSkip' failed to satisfy constraint:"
                    + " Member must satisfy constraint: [Member must satisfy regular expression pattern: "
                    + RESOURCE_TO_SKIP.pattern() + "]");
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    /** Refuses a {@code StackName} AWS's model refuses, before anything else in the request is checked. */
    private static void validateStackName(String stackNameOrArn) {
        List<String> violations = stackNameViolations(stackNameOrArn);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    private static List<String> stackNameViolations(String stackNameOrArn) {
        List<String> violations = new ArrayList<>();
        if (stackNameOrArn == null) {
            violations.add(SmithyValidationErrors.notNull("stackName"));
        } else {
            if (stackNameOrArn.isEmpty()) {
                violations.add("Value '' at 'stackName' failed to satisfy constraint:"
                        + " Member must have length greater than or equal to 1");
            }
            if (!STACK_NAME.matcher(stackNameOrArn).matches()) {
                violations.add("Value '" + stackNameOrArn + "' at 'stackName' failed to satisfy constraint:"
                        + " Member must satisfy regular expression pattern: " + STACK_NAME.pattern());
            }
        }
        return violations;
    }

    /** The descriptions {@code stack}'s template holds. */
    StackDescriptions descriptions(Stack stack) {
        String template = stack.getTemplateBody() == null ? stack.getOriginalTemplateBody() : stack.getTemplateBody();
        StackDescriptions known = stack.getDescriptions();
        if (known != null && Objects.equals(known.source(), template)) {
            return known;
        }
        StackDescriptions read;
        try {
            read = template == null ? StackDescriptions.none(null)
                    : StackDescriptions.of(template, new CloudFormationTemplateParser(objectMapper).parse(template));
        } catch (CloudFormationTemplateParser.TemplateFormatException unreadable) {
            LOG.debugv("No descriptions of stack {0}: {1}", stack.getStackName(), unreadable.getMessage());
            read = StackDescriptions.none(template);
        }
        stack.setDescriptions(read);
        return read;
    }

    /** The ID of the stack at the top of those that nest {@code stack}, null where none does. */
    String rootId(Stack stack) {
        String root = null;
        for (String parent = stack.getParentId(); parent != null && !parent.equals(root); ) {
            root = parent;
            Stack above = resolveStackForDescribe(parent, stack.getRegion(), stack.getAccountId());
            parent = above == null ? null : above.getParentId();
        }
        return root;
    }

    private StackMutationSnapshot snapshot(Stack stack) {
        Map<ChangeSet, ChangeSetState> states = new IdentityHashMap<>();
        for (ChangeSet changeSet : stack.changeSetsSnapshot().values()) {
            states.put(changeSet, new ChangeSetState(changeSet.getStatus(), changeSet.getExecutionStatus()));
        }
        return new StackMutationSnapshot(stack.getStatus(), stack.getStatusReason(), stack.getLastUpdatedTime(),
                stack.getChangeSetId(), stack.isDisableRollback(),
                stack.isDeleteOnCreateFailure(), stack.getRoleArn(), stack.getDelegatedRoleBoundaryArn(),
                stack.getClientRequestToken(),
                stack.eventsSnapshot(), stack.operationsSnapshot(), stack.changeSetsSnapshot(), states,
                stack.getStackPolicyBody(), stack.getTemplateBody(), stack.getOriginalTemplateBody());
    }

    private void restore(Stack stack, StackMutationSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        stack.setDisableRollback(snapshot.disableRollback());
        stack.setDeleteOnCreateFailure(snapshot.deleteOnCreateFailure());
        stack.setRoleArn(snapshot.roleArn());
        stack.setDelegatedRoleBoundaryArn(snapshot.roleBoundaryArn());
        stack.setClientRequestToken(snapshot.clientRequestToken());
        stack.setStatusReason(snapshot.statusReason());
        stack.setStatus(snapshot.status());
        stack.setLastUpdatedTime(snapshot.lastUpdatedTime());
        stack.setChangeSetId(snapshot.changeSetId());
        stack.setStackPolicyBody(snapshot.stackPolicyBody());
        stack.setTemplateBody(snapshot.templateBody());
        stack.setOriginalTemplateBody(snapshot.originalTemplateBody());
        stack.setEvents(new ArrayList<>(snapshot.events()));
        stack.setOperations(snapshot.operations());
        stack.setChangeSets(new LinkedHashMap<>(snapshot.changeSets()));
        snapshot.changeSetStates().forEach((changeSet, state) -> {
            changeSet.setStatus(state.status());
            changeSet.setExecutionStatus(state.executionStatus());
        });
    }

    private Stack restoreStack(String accountId, String stackName, String region,
                               StackMutationSnapshot snapshot) {
        return stacks.compute(stackKey(accountId, stackName, region), (key, current) -> {
            if (current != null) {
                restore(current, snapshot);
            }
            return current;
        });
    }

    private Future<?> submitOperation(ExecutionIdentity identity, Runnable operation) {
        try {
            return executor.submit(() -> CloudFormationExecutionScope.run(identity, operation));
        } catch (RejectedExecutionException e) {
            throw operationLimitExceeded();
        }
    }

    static AwsException operationLimitExceeded() {
        return new AwsException("LimitExceededException",
                "Too many CloudFormation operations are in progress.", 400);
    }

    // ── GetTemplate ───────────────────────────────────────────────────────────

    private static final String STAGE_PROCESSED = "Processed";
    private static final String STAGE_ORIGINAL = "Original";

    // AWS's own enum order for the ValidationError message (measured against a real account).
    private static final List<String> TEMPLATE_STAGE_ENUM = List.of(STAGE_PROCESSED, STAGE_ORIGINAL);
    // AWS's own StagesAvailable order (Original first), which every GetTemplate call reports.
    private static final List<String> TEMPLATE_STAGES_AVAILABLE = List.of(STAGE_ORIGINAL, STAGE_PROCESSED);

    public record TemplateResponse(String body, List<String> stagesAvailable) {}

    public TemplateResponse getTemplate(String stackName, String changeSetName, String templateStage, String region) {
        // AWS validates TemplateStage before it looks the stack up (measured against a real
        // account: an invalid stage is rejected the same way whether or not the stack exists), so
        // this must run before getStackOrThrow.
        String stage = validateTemplateStage(templateStage);
        if (changeSetName != null) {
            ChangeSet changeSet = describeChangeSet(stackName, changeSetName, region);
            String processed = changeSet.getProcessedTemplateBody();
            if (STAGE_PROCESSED.equals(stage) && processed == null) {
                throw new AwsException("ValidationError",
                        "Processed template is not available for change set " + changeSet.getChangeSetId(), 400);
            }
            return new TemplateResponse(STAGE_PROCESSED.equals(stage) ? processed : changeSet.getTemplateBody(),
                    processed == null ? List.of(STAGE_ORIGINAL) : TEMPLATE_STAGES_AVAILABLE);
        }
        Stack stack = getStackOrThrow(stackName, region);
        // Processed is the SAM/AWS::Include-expanded form templateBody holds once creation is
        // claimed (and updated by executeTemplate).
        // Original (also the default, matching real AWS) is the template exactly as the caller
        // submitted it. originalTemplateBody is only absent for stacks persisted by a floci version
        // predating this field, hence the fallback to templateBody; getTemplateSummary reads the
        // same field for the same reason. templateBody is only absent while a new stack waits for its
        // operation thread, hence the fallback the other way: without a transform the two are the same.
        String body = STAGE_PROCESSED.equals(stage) ? stack.getTemplateBody() : stack.getOriginalTemplateBody();
        if (body == null) {
            body = STAGE_PROCESSED.equals(stage) ? stack.getOriginalTemplateBody() : stack.getTemplateBody();
        }
        return new TemplateResponse(body != null ? body : "{}", TEMPLATE_STAGES_AVAILABLE);
    }

    private String validateTemplateStage(String templateStage) {
        // null means the caller omitted TemplateStage; "" means the caller sent it present and
        // empty. AWS rejects the latter (measured against a real account) and only defaults the
        // former, so this must not treat blank the same as absent.
        if (templateStage == null) {
            return STAGE_ORIGINAL;
        }
        if (!TEMPLATE_STAGE_ENUM.contains(templateStage)) {
            throw SmithyValidationErrors.validationError(
                    "Value '" + templateStage + "' at 'templateStage' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: ["
                            + String.join(", ", TEMPLATE_STAGE_ENUM) + "]");
        }
        return templateStage;
    }

    private static String changeSetExecutionTemplate(ChangeSet changeSet) {
        // Older persisted change sets have no snapshot. Execution retains their previous behavior;
        // GetTemplate does not reconstruct a historical preview from today's mutable S3 objects.
        String processed = changeSet.getProcessedTemplateBody();
        return processed != null ? processed : changeSet.templateForExecution();
    }

    // ── GetTemplateSummary ────────────────────────────────────────────────────

    // IAM resource types whose corresponding property, when a literal string, requires
    // CAPABILITY_NAMED_IAM instead of the weaker CAPABILITY_IAM.
    private static final Map<String, String> IAM_RESOURCE_NAME_PROPERTY = Map.of(
            "AWS::IAM::Role", "RoleName",
            "AWS::IAM::User", "UserName",
            "AWS::IAM::Group", "GroupName",
            "AWS::IAM::ManagedPolicy", "ManagedPolicyName",
            "AWS::IAM::InstanceProfile", "InstanceProfileName");

    /**
     * Summarizes a template's Parameters, Resources, Transform and Metadata sections. The template is
     * an existing stack's, a TemplateBody, which is a stack set's where the request names one, or the
     * one at a TemplateURL. Floci does not enforce IAM capabilities on CreateStack/UpdateStack, so the
     * Capabilities/CapabilitiesReason fields here are informational only, derived by scanning for
     * AWS::IAM:: resource types.
     */
    public TemplateSummary getTemplateSummary(String stackName, String templateBody, String templateUrl,
                                              String region) {
        requireOneTemplate(stackName, templateBody, templateUrl);
        String resolvedBody;
        if (stackName != null && !stackName.isBlank()) {
            Stack stack = getStackOrThrow(stackName, region);
            // Summarize the template as submitted, not the SAM-expanded version stack.getTemplateBody()
            // holds post-transform. originalTemplateBody is only absent for stacks persisted by a
            // floci version predating this field; there is no way to recover the pre-transform body
            // for those, so this falls back to the (already-transformed) templateBody until the
            // stack's next CreateChangeSet/UpdateStack call backfills the field.
            resolvedBody = stack.getOriginalTemplateBody() != null
                    ? stack.getOriginalTemplateBody()
                    : stack.getTemplateBody() != null ? stack.getTemplateBody() : "{}";
        } else {
            resolvedBody = resolveTemplateBody(templateBody, templateUrl, region);
        }
        boolean isDeployed = stackName != null && !stackName.isBlank();
        return isDeployed ? keptTemplateSummary(resolvedBody)
                : buildTemplateSummary(requireValidTemplate(resolvedBody));
    }

    /** The summary of a template that a stack or a stack set has, which is not held to the rules for a given one. */
    TemplateSummary keptTemplateSummary(String templateBody) {
        return buildTemplateSummary(readTemplate(templateBody));
    }

    /**
     * "You must specify only one of the following parameters: StackName, StackSetName, TemplateBody, or TemplateURL."
     * The refusal of a stack beside a template is as AWS's evaluation suite records it.
     *
     * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_GetTemplateSummary.html">GetTemplateSummary</a>
     * @see <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/cloudformation/check_get_template_summary_stackname_and_templatebody_together_rejected.py">The recorded refusal</a>
     */
    static void requireOneTemplate(String... sources) {
        if (Arrays.stream(sources).filter(source -> source != null && !source.isBlank()).count() != 1) {
            throw new AwsException("ValidationError",
                    "Exactly one of Template URL, Template Body, Stack Name must be specified.", 400);
        }
    }

    private AttributeValueResolver resourceValueResolver(JsonNode definitions) {
        return resourceValueResolver(logicalId -> definitions.path(logicalId).path("Type").asText());
    }

    private AttributeValueResolver resourceValueResolver(UnaryOperator<String> typeOf) {
        return new AttributeValueResolver() {
            @Override
            public JsonNode resolve(String logicalId, String attributeName, String value) {
                return dispatcher.attributeValue(typeOf.apply(logicalId), attributeName, value);
            }

            @Override
            public String referenceValue(String logicalId, String physicalId) {
                return dispatcher.referenceValue(typeOf.apply(logicalId), physicalId);
            }
        };
    }

    /** Each parameter the template declares, with its {@link #parameterType}. */
    private static Map<String, String> parameterTypes(JsonNode template) {
        Map<String, String> types = new HashMap<>();
        template.path("Parameters").properties()
                .forEach(entry -> types.put(entry.getKey(), parameterType(entry.getValue())));
        return types;
    }

    /** A parameter declaration's {@code Type}, {@code String} when the template leaves it out. */
    private static String parameterType(JsonNode declaration) {
        return declaration.hasNonNull("Type") ? JsonNodes.asText(declaration.get("Type")) : "String";
    }

    private TemplateSummary buildTemplateSummary(JsonNode template) {
        String description = template.hasNonNull("Description") ? JsonNodes.asText(template.get("Description")) : null;
        String version = template.hasNonNull("AWSTemplateFormatVersion")
                ? JsonNodes.asText(template.get("AWSTemplateFormatVersion"))
                : "2010-09-09";

        List<TemplateSummary.ParameterDeclaration> parameters = new ArrayList<>();
        JsonNode paramsNode = template.path("Parameters");
        if (paramsNode.isObject()) {
            paramsNode.properties().iterator().forEachRemaining(entry -> {
                JsonNode p = entry.getValue();
                List<String> allowedValues = new ArrayList<>();
                if (p.path("AllowedValues").isArray()) {
                    for (JsonNode allowedValue : p.path("AllowedValues")) {
                        allowedValues.add(JsonNodes.asText(allowedValue));
                    }
                }
                parameters.add(new TemplateSummary.ParameterDeclaration(
                        entry.getKey(),
                        p.hasNonNull("Default") ? JsonNodes.asText(p.get("Default")) : null,
                        JsonNodes.asBoolean(p.path("NoEcho"), false),
                        p.hasNonNull("Description") ? JsonNodes.asText(p.get("Description")) : null,
                        parameterType(p),
                        allowedValues));
            });
        }

        LinkedHashSet<String> resourceTypes = new LinkedHashSet<>();
        Map<String, List<String>> importableLogicalIds = new LinkedHashMap<>();
        boolean hasNamedIamResource = false;
        JsonNode resourcesNode = template.path("Resources");
        if (resourcesNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> resourceEntries = resourcesNode.properties().iterator();
            while (resourceEntries.hasNext()) {
                Map.Entry<String, JsonNode> entry = resourceEntries.next();
                JsonNode resource = entry.getValue();
                JsonNode typeNode = resource.path("Type");
                if (!typeNode.isString()) {
                    continue;
                }
                String type = JsonNodes.asText(typeNode);
                resourceTypes.add(type);
                if (!dispatcher.importIdentifiers(type).isEmpty()) {
                    importableLogicalIds.computeIfAbsent(type, ignored -> new ArrayList<>()).add(entry.getKey());
                }
                String nameProperty = IAM_RESOURCE_NAME_PROPERTY.get(type);
                // Presence alone counts as named, even when the value is an intrinsic function
                // (Ref, Fn::Sub, Fn::Join, ...) that only resolves at deploy time - CloudFormation
                // requires CAPABILITY_NAMED_IAM whenever the property is set at all.
                if (nameProperty != null && resource.path("Properties").has(nameProperty)) {
                    hasNamedIamResource = true;
                }
            }
        }

        List<String> declaredTransforms = new ArrayList<>();
        JsonNode transformNode = template.path("Transform");
        if (transformNode.isString()) {
            declaredTransforms.add(JsonNodes.asText(transformNode));
        } else if (transformNode.isArray()) {
            transformNode.forEach(t -> {
                if (t.isString()) {
                    declaredTransforms.add(JsonNodes.asText(t));
                }
            });
        }
        // AWS reports AWS::Include in DeclaredTransforms for the embedded Fn::Transform form too,
        // even with no top-level Transform section (measured against us-east-1).
        if (!declaredTransforms.contains(AwsIncludeProcessor.AWS_INCLUDE)
                && awsIncludeProcessor.containsAwsInclude(template)) {
            declaredTransforms.add(AwsIncludeProcessor.AWS_INCLUDE);
        }

        List<String> iamResourceTypes = resourceTypes.stream()
                .filter(t -> t.startsWith("AWS::IAM::"))
                .toList();
        List<String> capabilities = iamResourceTypes.isEmpty()
                ? List.of()
                : List.of(hasNamedIamResource ? "CAPABILITY_NAMED_IAM" : "CAPABILITY_IAM");
        String capabilitiesReason = iamResourceTypes.isEmpty()
                ? null
                : "The following resource(s) require capabilities: [" + String.join(", ", iamResourceTypes) + "]";

        String metadata = template.hasNonNull("Metadata") ? template.get("Metadata").toString() : null;

        List<TemplateSummary.ResourceIdentifierSummary> identifiers = importableLogicalIds.entrySet().stream()
                .map(entry -> new TemplateSummary.ResourceIdentifierSummary(entry.getKey(),
                        dispatcher.importIdentifiers(entry.getKey()).stream().sorted().toList(), entry.getValue()))
                .toList();
        return new TemplateSummary(description, parameters, new ArrayList<>(resourceTypes), version,
                declaredTransforms, capabilities, capabilitiesReason, metadata, identifiers);
    }

    // ── DescribeStackEvents ───────────────────────────────────────────────────

    /**
     * The missing-stack message is the one AWS uses for this operation, {@code Stack [name] does
     * not exist}, which differs from DescribeStacks' {@code Stack with id name does not exist}.
     * Clients tell the two apart by text: the CDK's stack-event poller swallows exactly the
     * bracketed form once a stack it is watching has been deleted (its stack lookup swallows the
     * other), so any other wording escapes the poller and fails {@code cdk destroy --all} after
     * the first stack.
     */
    public List<StackEvent> describeStackEvents(String stackName, String region) {
        Stack stack = resolveStackForDescribe(stackName, region);
        if (stack == null) {
            throw new AwsException("ValidationError",
                    "Stack [" + stackName + "] does not exist", 400);
        }
        List<StackEvent> events = stack.eventsSnapshot();
        Collections.reverse(events);
        return events;
    }

    // ── DescribeEvents ────────────────────────────────────────────────────────

    /**
     * The events of a stack's operations, of one operation, or of the creation of one change set, newest first, a page
     * at a time. Each of the three selectors is enough; an operation given with a stack must be that stack's.
     */
    StackOperations.Page describeEvents(String stackName, String changeSetName, String operationId, boolean failedOnly,
                                        String nextToken, String region) {
        String accountId = currentAccount();
        List<StackOperation> operations;
        Stack stack;
        if (changeSetName != null) {
            if (stackName == null && !AwsArnUtils.looksLikeArn(changeSetName)) {
                throw new AwsException("ValidationError",
                        "StackName must be specified if ChangeSetName is not specified as an ARN.", 400);
            }
            stack = getStackForChangeSet(stackName, changeSetName, region, accountId);
            StackOperation creation = getChangeSetOrThrow(stack, changeSetName, region, accountId).getCreation();
            operations = creation == null ? List.of() : List.of(creation);
        } else if (stackName != null) {
            stack = resolveStackForDescribe(stackName, region, accountId);
            if (stack == null) {
                throw new AwsException("ValidationError", "Stack: " + stackName + " does not exist", 400);
            }
            operations = stack.operationsSnapshot();
        } else if (operationId != null) {
            stack = findStackForOperation(operationId, region, accountId);
            operations = List.of();
        } else {
            throw new AwsException("ValidationError",
                    "One of ChangeSetName, OperationId or StackName must be specified.", 400);
        }
        if (operationId != null) {
            StackOperation operation = stack == null ? null : StackOperations.find(stack, operationId);
            if (operation == null || changeSetName != null && !operations.contains(operation)) {
                throw new AwsException("ValidationError", "Operation ID does not exist for Stack.", 400);
            }
            operations = List.of(operation);
        }
        List<OperationEvent> events = StackOperations.events(stack, operations);
        return StackOperations.page(stack, failedOnly
                ? events.stream().filter(OperationEvent::failure).toList() : events, nextToken);
    }

    // ── DescribeStackResources ────────────────────────────────────────────────

    /** Public response projection leaves stored resources and lifecycle identities unchanged. */
    public String publicPhysicalId(String resourceType, String physicalId) {
        return dispatcher.publicPhysicalId(resourceType, physicalId);
    }

    public List<StackResource> describeStackResources(String stackName, String region) {
        return describeStackResources(stackName, null, null, region);
    }

    /**
     * The stack's resources, narrowed by the two filters {@code DescribeStackResources} accepts.
     *
     * <p>AWS takes either {@code StackName} or {@code PhysicalResourceId}, never both: given a
     * physical id it answers with the whole stack that resource belongs to, rather than that one
     * resource. {@code LogicalResourceId} is only a filter on the result, so naming one the stack
     * does not have is an empty answer; {@code DescribeStackResource}, the singular action where
     * the resource is required rather than optional, is the one that raises for a miss.
     *
     * <p>Both filters being silently ignored is worse than it sounds for a caller that filters and
     * then reads the first member: it gets whichever resource the stack happens to list first.
     * Serverless Framework resolves an AppSync API id exactly that way.
     */
    public List<StackResource> describeStackResources(String stackName, String logicalResourceId,
                                                      String physicalResourceId, String region) {
        return describeStackResourcesView(stackName, logicalResourceId, physicalResourceId, region).resources();
    }

    /** The stack a call resolved to and the resources it answered with; the stack's own name and
     * id are what AWS stamps on every member, and the caller may not have supplied either. */
    public record StackResourcesView(String stackName, String stackId, List<StackResource> resources) {
    }

    /** @see #describeStackResources(String, String, String, String) */
    public StackResourcesView describeStackResourcesView(String stackName, String logicalResourceId,
                                                         String physicalResourceId, String region) {
        return stackResourcesView(stackName, logicalResourceId, physicalResourceId, region, RESOURCES_STACK_MISSING);
    }

    /** The stack {@code DescribeStackResource} looks in, which words a missing stack differently from its siblings. */
    public StackResourcesView describeStackResourceView(String stackName, String region) {
        return stackResourcesView(stackName, null, null, region, RESOURCE_STACK_MISSING);
    }

    private StackResourcesView stackResourcesView(String stackName, String logicalResourceId,
                                                  String physicalResourceId, String region, String stackMissing) {
        boolean hasStackName = stackName != null && !stackName.isBlank();
        boolean hasPhysicalId = physicalResourceId != null && !physicalResourceId.isBlank();
        // AWS words both and neither the same.
        if (hasStackName == hasPhysicalId) {
            throw new AwsException("ValidationError",
                    "Either StackName or PhysicalResourceId must be specified.", 400);
        }

        // A physical id names the stack, it does not narrow it: AWS returns "the associated
        // resources of the stack that the resource belongs to", which is the whole stack.
        Stack stack = hasStackName
                ? resolveStackForDescribe(stackName, region)
                : stackContaining(physicalResourceId, region);
        if (stack == null) {
            throw new AwsException("ValidationError", stackMissing.formatted(stackName), 400);
        }
        List<StackResource> resources = new ArrayList<>(stack.resourcesSnapshot().values());

        // Only a filter on the result. The reference documents no error for a logical id the
        // stack does not have, and DescribeStackResource, the singular action where the resource
        // is required rather than optional, is the one that raises for a miss.
        if (logicalResourceId != null && !logicalResourceId.isBlank()) {
            resources.removeIf(r -> !logicalResourceId.equals(r.getLogicalId()));
        }
        return new StackResourcesView(stack.getStackName(), stack.getStackId(), resources);
    }

    /**
     * The stack owning a physical id, for the {@code PhysicalResourceId}-only form of the call.
     *
     * <p>Live stacks are considered before deleted ones, newest first within each group.
     * {@code listStacks} answers oldest first and keeps deleted stacks for their retention window,
     * so walking it directly resolves a redeployed resource to the stack that used to own it.
     */
    private Stack stackContaining(String physicalResourceId, String region) {
        List<Stack> candidates = new ArrayList<>(listStacks(region));
        candidates.sort(Comparator
                .comparing((Stack s) -> "DELETE_COMPLETE".equals(s.getStatus()))
                .thenComparing(Stack::getCreationTime, Comparator.reverseOrder()));
        for (Stack stack : candidates) {
            boolean owns = stack.resourcesSnapshot().values().stream()
                    .anyMatch(r -> physicalResourceId.equals(r.getPhysicalId()));
            if (owns) {
                return stack;
            }
        }
        throw new AwsException("ValidationError",
                "Stack for " + physicalResourceId + " does not exist", 400);
    }

    // ── ListStacks ────────────────────────────────────────────────────────────

    /**
     * Summaries for the region's stacks, the ones still within the deleted-stack retention window
     * included. AWS keeps a deleted stack in ListStacks as {@code DELETE_COMPLETE} long after
     * DescribeStacks has stopped answering for it by name, which is how a client reconciles what
     * it deployed against what is left. A name reused after a delete lists twice, once per stack
     * id, as it does on AWS.
     *
     * <p>Reduced by stack id, because a stack being deleted is briefly in both maps: it is
     * retained before it is removed from the live one, so that it is never in neither.
     *
     * <p>The maps are read one after the other, the live one first and in full, rather than as one
     * concatenated pipeline. A delete retains before it removes, so reading in that order leaves a
     * stack mid-handover in at least one of the two views. Building both views up front breaks
     * that: a {@link ConcurrentHashMap} view reflects the table at some point at or since its own
     * creation and is not guaranteed to reflect a modification made after it, so a retained view
     * created before the retain need never show the stack, while a live view created after it can
     * already miss it. Traversing the retained view second does not rescue this, because it is
     * creation and not traversal that bounds the guarantee.
     */
    public List<Stack> listStacks(String region) {
        String accountId = currentAccount();
        Instant current = now();
        Map<String, Stack> byStackId = new LinkedHashMap<>();
        stacks.values().stream()
                .filter(s -> accountId.equals(ownerAccount(s)) && region.equals(s.getRegion()))
                .forEach(s -> byStackId.putIfAbsent(s.getStackId(), s));
        deletedStacks.values().stream()
                .filter(entry -> !entry.isExpired(current))
                .map(DeletedStackEntry::stack)
                .filter(s -> accountId.equals(ownerAccount(s)) && region.equals(s.getRegion()))
                .forEach(s -> byStackId.putIfAbsent(s.getStackId(), s));
        return byStackId.values().stream()
                .sorted(Comparator.comparing(Stack::getCreationTime))
                .toList();
    }

    // ── ListExports ─────────────────────────────────────────────────────────

    public Map<String, ExportEntry> listExports(String region) {
        Map<String, ExportEntry> result = new LinkedHashMap<>();
        String accountId = currentAccount();
        for (Stack stack : stacks.values()) {
            if (!accountId.equals(ownerAccount(stack)) || !region.equals(stack.getRegion())) {
                continue;
            }
            for (Map.Entry<String, String> entry : stack.exportsSnapshot().entrySet()) {
                result.put(entry.getKey(), new ExportEntry(entry.getKey(), entry.getValue(), stack.getStackId()));
            }
        }
        return result;
    }

    public record ExportEntry(String name, String value, String exportingStackId) {}

    // ── Private ───────────────────────────────────────────────────────────────

    private static Set<String> obsoleteExportNames(Set<String> former, Set<String> retained) {
        Set<String> obsolete = new LinkedHashSet<>(former);
        obsolete.removeAll(retained);
        return obsolete;
    }

    /**
     * Removes the exports of a stack that go. An update registers its exports first and calls this afterwards, so
     * another stack's {@code Fn::ImportValue} finds each export that stays at every moment of the update, as on AWS.
     */
    private void removeExports(String accountId, String region, Set<String> names) {
        for (String name : names) {
            removeExport(accountId, region, name);
        }
    }

    private void removeExport(String accountId, String region, String exportName) {
        String logicalKey = exportKey(region, exportName);
        exports.remove(accountExportKey(accountId, logicalKey));
        exportBackend.deleteForAccount(accountId, logicalKey);
    }

    /**
     * Why an update that leaves {@code stack} exporting {@code newExports} cannot proceed, or null. An export another
     * stack imports keeps its value and stays: an update that changes it, or leaves it out, is rolled back.
     */
    private String exportInUseByUpdate(Stack stack, Map<String, String> oldExports, Map<String, String> newExports) {
        for (Map.Entry<String, String> old : oldExports.entrySet()) {
            boolean removed = !newExports.containsKey(old.getKey());
            if (!removed && Objects.equals(old.getValue(), newExports.get(old.getKey()))) {
                continue;
            }
            String importer = importerOf(stack, old.getKey());
            if (importer != null) {
                return (removed ? EXPORT_DELETE_IN_USE : EXPORT_UPDATE_IN_USE).formatted(old.getKey(), importer);
            }
        }
        return null;
    }

    /**
     * Why DeleteStack cannot delete {@code stack}, or null: an export another stack imports goes with it. A stack
     * nested under another is deleted with it, so only a stack of its own is asked.
     */
    private String exportInUseByDelete(Stack stack) {
        if (stack.getParentId() != null) {
            return null;
        }
        for (String exportName : stack.exportsSnapshot().keySet()) {
            String importer = importerOf(stack, exportName);
            if (importer != null) {
                return EXPORT_DELETE_IN_USE.formatted(exportName, importer);
            }
        }
        return null;
    }

    /** The delete is answered and not run: the stack keeps its status, and its reason and a stack event say why. */
    private void cancelDelete(Stack stack, String reason) {
        LOG.infov("The delete of stack {0} is canceled: {1}", stack.getStackName(), reason);
        stack.setStatusReason(reason);
        StackEvent event = newEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, stack.getStatus(),
                reason);
        StackOperations.recordCanceledDelete(stack, event);
        notifyTopics(stack, event, notificationTopics(stack), operationCaller(ownerAccount(stack), stack.getRegion()));
        persistStack(stack);
    }

    /**
     * The name of the stack that imports {@code exportName} of {@code exporter}, or null: one of the exporter's
     * account and Region, so a stack of another account or Region, which can only import its own, is never one. The
     * exporter itself and the stacks nested under it do not count, so a stack that imports its own export's old value
     * is not held by it. A stack that is deleted, or whose create failed, imports nothing. Of several the first by
     * name answers, as it is the one a retry names again.
     */
    private String importerOf(Stack exporter, String exportName) {
        String accountId = ownerAccount(exporter);
        Set<String> own = stackIdsUnder(exporter);
        String importer = null;
        for (Stack candidate : stacks.values()) {
            if (own.contains(candidate.getStackId()) || !accountId.equals(ownerAccount(candidate))
                    || !Objects.equals(exporter.getRegion(), candidate.getRegion())
                    || !holdsImports(candidate.getStatus())
                    || !candidate.getImportedExports().contains(exportName)) {
                continue;
            }
            if (importer == null || candidate.getStackName().compareTo(importer) < 0) {
                importer = candidate.getStackName();
            }
        }
        return importer;
    }

    /** Whether a stack in {@code status} still holds the imports it recorded. */
    private static boolean holdsImports(String status) {
        return switch (status) {
            case "CREATE_FAILED", "ROLLBACK_IN_PROGRESS", "ROLLBACK_COMPLETE", "ROLLBACK_FAILED",
                 "DELETE_COMPLETE" -> false;
            default -> true;
        };
    }

    /** The id of {@code root} and of every stack nested under it, at any depth. */
    private Set<String> stackIdsUnder(Stack root) {
        Set<String> ids = new HashSet<>();
        ids.add(root.getStackId());
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Stack candidate : stacks.values()) {
                if (candidate.getParentId() != null && ids.contains(candidate.getParentId())
                        && ids.add(candidate.getStackId())) {
                    grew = true;
                }
            }
        }
        return ids;
    }

    static String exportKey(String region, String exportName) {
        return region + ":" + exportName;
    }
    private String accountExportKey(String accountId, String logicalKey) {
        return accountId + ":" + logicalKey;
    }


    private void validateExportNameAvailable(String region, String exportName,
                                             Map<String, String> oldExports,
                                             Map<String, String> newExports) {
        if (newExports.containsKey(exportName)) {
            throw new AwsException("ValidationError",
                    "Export with name " + exportName + " is already defined by this stack", 400);
        }
        if (!oldExports.containsKey(exportName) && exports.containsKey(accountExportKey(currentAccount(), region + ":" + exportName))) {
            throw new AwsException("ValidationError",
                    "Export with name " + exportName + " is already exported by another stack", 400);
        }
    }

    static Map<String, String> resolveDefaultParameters(JsonNode template, Map<String, String> callerParams) {
        Map<String, String> resolved = new HashMap<>(callerParams != null ? callerParams : Map.of());
        JsonNode paramDefs = template.path("Parameters");
        if (paramDefs.isObject()) {
            paramDefs.properties().iterator().forEachRemaining(e -> {
                String paramName = e.getKey();
                JsonNode paramDef = e.getValue();
                if (!resolved.containsKey(paramName) && paramDef.has("Default")) {
                    resolved.put(paramName, JsonNodes.asText(paramDef.path("Default")));
                }
            });
        }
        return resolved;
    }

    private record ChangeSetIncludes(String body, String failureReason) {
        private static final ChangeSetIncludes NONE = new ChangeSetIncludes(null, null);
    }

    private ChangeSetIncludes captureChangeSetIncludes(JsonNode submitted, Map<String, String> params,
                                                       String region, String accountId, String stackName, String stackId) {
        try {
            JsonNode included = mergeAwsIncludes(submitted, params, region, accountId, stackName, stackId);
            if (included == submitted) {
                return ChangeSetIncludes.NONE;
            }
            String body = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(included);
            return new ChangeSetIncludes(body, null);
        } catch (AwsException e) {
            return new ChangeSetIncludes(null, e.getMessage());
        }
    }

    private JsonNode mergeAwsIncludes(JsonNode template, Map<String, String> params, String region,
                                      String accountId, String stackName, String stackId) {
        if (!awsIncludeProcessor.containsAwsInclude(template)) {
            return template;
        }
        return awsIncludeProcessor.mergeIncludes(template, includeParameters(template, params, region),
                region, accountId, stackName, stackId, exportResolver(accountId, region));
    }

    /**
     * The parameter values {@code AWS::Include} sees: the given ones over each {@code Default}, with
     * readable {@code AWS::SSM::Parameter::Value<String>} parameters read from Parameter Store and
     * unreadable ones omitted so an include that does not reference them still expands (for example
     * during {@code DescribeChangeSet}) while a {@code Location} that does reference one is rejected
     * as unresolved.
     */
    private Map<String, String> includeParameters(JsonNode template, Map<String, String> params, String region) {
        Map<String, String> resolved = resolveDefaultParameters(template, params);
        JsonNode paramDefs = template.path("Parameters");
        if (!paramDefs.isObject()) {
            return resolved;
        }
        paramDefs.properties().iterator().forEachRemaining(e -> {
            if (!"AWS::SSM::Parameter::Value<String>".equals(JsonNodes.asText(e.getValue().path("Type")))) {
                return;
            }
            String parameterName = resolved.get(e.getKey());
            if (parameterName == null || parameterName.isBlank()) {
                resolved.remove(e.getKey());
                return;
            }
            try {
                resolved.put(e.getKey(), reads.parameter(parameterName, false, region).value());
            } catch (AwsException ex) {
                LOG.debugv("Omitting unreadable SSM parameter {0} from AWS::Include context: {1}",
                        e.getKey(), ex.getMessage());
                resolved.remove(e.getKey());
            }
        });
        return resolved;
    }

    /** The logical ids of the Lambda aliases a stack has, none without a stack. The SAM transform keeps them. */
    private static Set<String> aliasIds(Stack stack) {
        return stack == null ? Set.of() : stack.resourcesSnapshot().values().stream()
                .filter(resource -> "AWS::Lambda::Alias".equals(resource.getResourceType()))
                .map(StackResource::getLogicalId).collect(Collectors.toSet());
    }

    /**
     * The parameter values the SAM transform sees: the given ones over each {@code Default}, with
     * {@code AWS::SSM::Parameter::Value<String>} parameters and their list forms already read from
     * Parameter Store, as CloudFormation resolves them before it runs the transform. A parameter
     * that cannot be fetched leaves the values unresolved here; the execution path reports that
     * failure with its own error.
     */
    private Map<String, String> samTransformParameters(JsonNode template, Map<String, String> params, String region) {
        Map<String, String> given = resolveDefaultParameters(template, params);
        try {
            return resolveSsmParameters(template, given, region);
        } catch (AwsException e) {
            LOG.debugv("SAM transform sees unresolved parameters: {0}", e.getMessage());
            return given;
        }
    }

    /**
     * Substitutes the values of {@code AWS::SSM::Parameter::Value<String>} parameters and of its
     * list forms, which carry an SSM parameter <em>name</em>, with the value stored in Parameter
     * Store for the stack's account and region, as real CloudFormation does before template
     * processing. A list form's stored value is a comma-separated string, which the template
     * engine splits like a {@code CommaDelimitedList}. Missing parameters fail the stack operation
     * with the real AWS ValidationError. {@code AWS::SSM::Parameter::Name} and the other
     * {@code AWS::SSM::Parameter::Value<...>} types are not resolved and pass through verbatim.
     */
    private Map<String, String> resolveSsmParameters(JsonNode template, Map<String, String> params, String region) {
        JsonNode paramDefs = template.path("Parameters");
        if (!paramDefs.isObject()) {
            return params;
        }
        Map<String, String> resolved = new HashMap<>(params);
        List<String> missing = new ArrayList<>();
        paramDefs.properties().iterator().forEachRemaining(e -> {
            if (!readsParameterStore(JsonNodes.asText(e.getValue().path("Type")))) {
                return;
            }
            String parameterName = resolved.get(e.getKey());
            if (parameterName == null || parameterName.isBlank()) {
                return;
            }
            try {
                // A plaintext type: a Secrets Manager reference needs decryption, so it is refused.
                resolved.put(e.getKey(), reads.parameter(parameterName, false, region).value());
            } catch (AwsException ex) {
                missing.add(parameterName);
            }
        });
        if (!missing.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Unable to fetch parameters [" + String.join(",", missing)
                            + "] from parameter store for this account", 400);
        }
        return resolved;
    }

    /**
     * The SSM parameter types resolveSsmParameters reads: the String form and the list forms the
     * template engine splits.
     */
    private static boolean readsParameterStore(String type) {
        return "AWS::SSM::Parameter::Value<String>".equals(type)
                || type.startsWith("AWS::SSM::Parameter::Value<")
                        && CloudFormationTemplateEngine.isListParameterType(type);
    }

    private ExecutionIdentity changeSetIdentity(Stack stack, ChangeSet changeSet, String region, String accountId) {
        String partition = AwsRegions.partitionFor(region);
        return stackOutputRoles.executionIdentity(
                changeSet.getRoleArn() != null ? changeSet.getRoleArn() : stack.getRoleArn(),
                accountId, stack.getStackId(), partition, operationCaller(accountId, region));
    }

    private record PreparedImport(JsonNode template, Map<String, String> parameters,
                                  Map<String, String> resolvedParameters, Map<String, Boolean> conditions,
                                  Map<String, StackResource> resources, Map<String, String> physicalIds,
                                  Map<String, String> outputs, Map<String, String> exports,
                                  Map<String, String> outputExportNames, Set<String> importedExports) {
    }

    private PreparedImport prepareImport(Stack stack, ChangeSet changeSet, String region, String accountId,
                                         ExecutionIdentity identity) {
        Map<String, ResourceToImport> requested = new LinkedHashMap<>();
        for (ResourceToImport resource : changeSet.getResourcesToImport()) {
            if (requested.putIfAbsent(resource.logicalResourceId(), resource) != null) {
                throw importValidation("ResourcesToImport contains duplicate logical ID " + resource.logicalResourceId());
            }
            Set<String> identifiers = dispatcher.importIdentifiers(resource.resourceType());
            if (identifiers.isEmpty()) {
                throw importValidation("Resource type does not support import: " + resource.resourceType());
            }
            if (!identifiers.equals(resource.resourceIdentifier().keySet())
                    || resource.resourceIdentifier().values().stream().anyMatch(String::isBlank)) {
                throw importValidation("ResourceIdentifier for " + resource.logicalResourceId()
                        + " must specify " + identifiers);
            }
        }
        Set<String> additions = new LinkedHashSet<>();
        for (ResourceChange change : computeTemplateChanges(changeSet, region)) {
            if (!"Add".equals(change.action()) || !requested.containsKey(change.logicalResourceId())) {
                throw importValidation("An IMPORT change set cannot create, update or delete other resources: "
                        + change.logicalResourceId());
            }
            additions.add(change.logicalResourceId());
        }
        if (!additions.equals(requested.keySet())) {
            throw importValidation("ResourcesToImport must match the new resources in the template");
        }
        if (changeSet.getTags() != null && !changeSet.getTags().equals(stack.tagsSnapshot())) {
            throw importValidation("An IMPORT change set cannot change the existing stack tags");
        }

        JsonNode template = awsIncludeProcessor.mergeIncludes(readTemplate(changeSetExecutionTemplate(changeSet)),
                region);
        Map<String, String> supplied = changeSet.getParameters() == null ? Map.of() : changeSet.getParameters();
        if (samTransformProcessor.hasSamTransform(template)) {
            template = samTransformProcessor.expandSamTemplate(template, samTransformParameters(template, supplied, region),
                    aliasIds(stack),
                        regionResolver.partitionForRegion(region));
        }
        requireValidConditionsIn(template);
        Map<String, String> parameters = resolveDefaultParameters(template, supplied);
        Map<String, String> resolvedParameters = withTopics(resolveSsmParameters(template, parameters, region),
                settingsWith(stack, changeSet));
        Map<String, Boolean> conditions = resolveConditions(template, resolvedParameters, stack, region, accountId);
        Map<String, JsonNode> mappings = new LinkedHashMap<>();
        template.path("Mappings").properties().forEach(entry -> mappings.put(entry.getKey(), entry.getValue()));
        JsonNode definitions = template.path("Resources");
        String undeclaredType = undeclaredResourceType(definitions, conditions, changeSet.getResourceTypes());
        if (undeclaredType != null) {
            throw importValidation(undeclaredType);
        }
        Map<String, StackResource> resources = copyResources(stack.resourcesSnapshot());
        Map<String, String> physicalIds = new LinkedHashMap<>();
        Map<String, Map<String, String>> attributes = new LinkedHashMap<>();
        resources.forEach((logicalId, resource) -> {
            if (resource.getPhysicalId() != null) {
                physicalIds.put(logicalId, resource.getPhysicalId());
                attributes.put(logicalId, resource.getAttributes());
            }
        });
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(
                accountId, region, stack.getStackName(), stack.getStackId(), resolvedParameters,
                physicalIds, attributes, conditions, mappings, objectMapper,
                name -> exports.get(accountExportKey(accountId, exportKey(region, name))),
                value -> dynamicReferences.resolveDynamicReferences(value, region, false),
                (name, output, outputRegion, roleArn) ->
                        resolveStackOutput(accountId, name, output, outputRegion, roleArn, identity),
                parameterTypes(template),
                resourceValueResolver(definitions));
        Set<String> claimedPhysicalIds = new HashSet<>();
        for (String logicalId : topologicalSort(definitions, conditions)) {
            ResourceToImport request = requested.get(logicalId);
            if (request == null) {
                continue;
            }
            JsonNode definition = definitions.path(logicalId);
            if (!request.resourceType().equals(definition.path("Type").asText())) {
                throw importValidation("ResourceType does not match the template for " + logicalId);
            }
            String deletionPolicy = definition.path("DeletionPolicy").asText("");
            if (!Set.of("Delete", "Retain", "Snapshot", "RetainExceptOnCreate").contains(deletionPolicy)) {
                throw importValidation("Resource " + logicalId + " requires a valid DeletionPolicy for import");
            }
            StackResource resource = new StackResource();
            resource.setLogicalId(logicalId);
            resource.setResourceType(request.resourceType());
            resource.setDeletionPolicy(deletionPolicy);
            resource.setUpdateReplacePolicy(definition.path("UpdateReplacePolicy").asText(null));
            resource.setMetadata(resolvedMetadata(definition, engine));
            dispatcher.importResource(resource, engine.omitNoValue(definition.path("Properties")),
                    request.resourceIdentifier(), new ProvisionContext(engine, region, accountId, stack.getStackName()));
            if (resource.getPhysicalId() == null || resource.getPhysicalId().isBlank()) {
                throw importValidation("Import did not identify resource " + logicalId);
            }
            requireUnownedImport(resource, region, accountId);
            if (!claimedPhysicalIds.add(resource.getPhysicalId())) {
                throw importValidation("A resource cannot be imported under more than one logical ID");
            }
            resource.setStatus("IMPORT_COMPLETE");
            resource.setTimestamp(now());
            resources.put(logicalId, resource);
            physicalIds.put(logicalId, resource.getPhysicalId());
            attributes.put(logicalId, resource.getAttributes());
        }
        Map<String, String> outputs = new LinkedHashMap<>();
        Map<String, String> newExports = new LinkedHashMap<>();
        Map<String, String> outputExportNames = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> output : template.path("Outputs").properties()) {
            JsonNode definition = output.getValue();
            String condition = definition.path("Condition").asText(null);
            if (condition != null && !conditions.getOrDefault(condition, false)) {
                continue;
            }
            String value = CidrCanonicalizer.keepingIpv6Text(stack.outputsSnapshot().get(output.getKey()),
                    engine.resolveString(definition.path("Value"),
                            "Template format error: Every Value member must be a string."));
            outputs.put(output.getKey(), value);
            JsonNode export = definition.path("Export").path("Name");
            if (!export.isMissingNode()) {
                String name = engine.resolve(export);
                validateExportNameAvailable(region, name, stack.exportsSnapshot(), newExports);
                newExports.put(name, value);
                outputExportNames.put(output.getKey(), name);
            }
        }
        return new PreparedImport(template, parameters, resolvedParameters, conditions, resources, physicalIds,
                outputs, newExports, outputExportNames, CfnImports.importedNames(template, engine, conditions));
    }

    private void requireUnownedImport(StackResource resource, String region, String accountId) {
        for (Stack owner : stacks.values()) {
            if (!accountId.equals(ownerAccount(owner)) || !region.equals(owner.getRegion())
                    || "DELETE_COMPLETE".equals(owner.getStatus())) {
                continue;
            }
            for (StackResource existing : owner.resourcesSnapshot().values()) {
                if (resource.getResourceType().equals(existing.getResourceType())
                        && resource.getPhysicalId().equals(existing.getPhysicalId())) {
                    throw importValidation("Resource " + resource.getPhysicalId()
                            + " already belongs to stack " + owner.getStackId());
                }
            }
        }
    }

    private static AwsException importValidation(String reason) {
        return new AwsException("ValidationError", reason, 400);
    }

    private void executeImport(Stack stack, ChangeSet changeSet, String region, String accountId,
                               ExecutionIdentity identity) {
        StackUpdateSnapshot previous = snapshotForUpdate(stack);
        try {
            // Import providers only read existing resources. Validate the complete set before
            // committing ownership, and never send preexisting resources through create rollback.
            PreparedImport prepared = prepareImport(stack, changeSet, region, accountId, identity);
            String exportInUse = exportInUseByUpdate(stack, stack.exportsSnapshot(), prepared.exports());
            if (exportInUse != null) {
                throw importValidation(exportInUse);
            }
            stack.setOriginalTemplateBody(changeSet.getTemplateBody());
            stack.setTemplateBody(prepared.template().toString());
            stack.replaceParameters(prepared.parameters());
            stack.replaceResolvedParameters(prepared.resolvedParameters());
            synchronized (stack.getResources()) {
                stack.getResources().clear();
                stack.getResources().putAll(prepared.resources());
            }
            refreshTemplateUses(stack, prepared.template().path("Resources"),
                    prepared.conditions(), prepared.physicalIds());
            Set<String> formerExports = stack.exportsSnapshot().keySet();
            stack.replaceOutputs(prepared.outputs());
            stack.replaceExports(prepared.exports());
            stack.replaceOutputExportNames(prepared.outputExportNames());
            stack.setImportedExports(prepared.importedExports());
            // The import took only a template that has the other resources as they are deployed.
            stack.setDeployedTemplateBody(null);
            stack.setLastStableState(null);
            prepared.exports().forEach((name, value) -> {
                String key = exportKey(region, name);
                exports.put(accountExportKey(accountId, key), value);
                exportBackend.putForAccount(accountId, key, value);
            });
            removeExports(accountId, region, obsoleteExportNames(formerExports, prepared.exports().keySet()));
            recordDynamicReferenceDigests(stack, prepared.template(), region);
            for (ResourceToImport request : changeSet.getResourcesToImport()) {
                String physicalId = prepared.physicalIds().get(request.logicalResourceId());
                addEvent(stack, request.logicalResourceId(), physicalId, request.resourceType(), "IMPORT_IN_PROGRESS", null);
                addEvent(stack, request.logicalResourceId(), physicalId, request.resourceType(), "IMPORT_COMPLETE", null);
            }
            stack.adoptUpcomingSettings();
            // Reason and event before the status, which is the volatile publishing write.
            stack.setStatusReason(null);
            addEvent(stack, stack.getStackName(), stack.getStackId(), "AWS::CloudFormation::Stack",
                    "IMPORT_COMPLETE", null);
            stack.setStatus("IMPORT_COMPLETE");
            persistStack(stack);
        } catch (RuntimeException failure) {
            LOG.warnv("Import into stack {0} failed: {1}", stack.getStackName(), failure.getMessage());
            addEvent(stack, stack.getStackName(), stack.getStackId(), "AWS::CloudFormation::Stack",
                    "IMPORT_ROLLBACK_IN_PROGRESS", failure.getMessage());
            stack.setStatus("IMPORT_ROLLBACK_IN_PROGRESS");
            stack.setOriginalTemplateBody(previous.originalTemplateBody());
            stack.setTemplateBody(previous.templateBody());
            stack.replaceParameters(previous.parameters());
            stack.replaceResolvedParameters(previous.resolvedParameters());
            synchronized (stack.getResources()) {
                stack.getResources().clear();
                stack.getResources().putAll(previous.resources());
            }
            String ended = "IMPORT_ROLLBACK_COMPLETE";
            try {
                restoreOutputAndExportState(stack, region, previous);
            } catch (RuntimeException restoreFailure) {
                failure.addSuppressed(restoreFailure);
                ended = "IMPORT_ROLLBACK_FAILED";
                LOG.errorv("Import metadata rollback failed for stack {0}: {1}",
                        stack.getStackName(), restoreFailure.getMessage());
            }
            stack.setStatusReason(failure.getMessage());
            addEvent(stack, stack.getStackName(), stack.getStackId(), "AWS::CloudFormation::Stack",
                    ended, failure.getMessage());
            stack.setStatus(ended);
        }
    }

    /**
     * {@code nestedUpdate}: the update belongs to that of the parent, whose root commits or undoes both.
     * {@code refusesReplacement}: whether the root's operation runs with {@code DisableRollback}. A nested stack undoes
     * its own failed update all the same, but one that another stack fails stays, so it replaces nothing either.
     * {@code validates}: whether the template is validated first; a change set that was at its creation is not again.
     */
    private void executeTemplate(Stack stack, String originalTemplateBody, String templateBody, Map<String, String> params,
                                 Map<String, String> tags,
                                 boolean isCreate, String region, String accountId, ExecutionIdentity identity, String stackPolicy,
                                 List<String> resourceTypes, boolean nestedUpdate, boolean refusesReplacement,
                                 boolean validates, RollbackSkips skips) {
        Map<String, String> previousTags = stack.tagsSnapshot();
        Map<String, String> operationTags = tags == null ? previousTags : new LinkedHashMap<>(tags);
        boolean stackTagsChanged = !operationTags.equals(previousTags);
        // The snapshot retains the prior tags for rollback.
        StackUpdateSnapshot previousState = snapshotForUpdate(stack);
        RollbackDeployment rollbackDeployment = null;
        boolean updateCommitted = false;
        Set<String> attemptedResourceIds = new LinkedHashSet<>(skips.resourceIds());
        Map<String, StackResource> unknown = new HashMap<>();
        try {
            if (!isCreate) {
                recoverTypes(stack, region, logicalId -> true)
                        .forEach(resource -> unknown.put(resource.getLogicalId(), resource));
                leaveUnknown(stack, unknown.values(), templateBody, params, region);
                recoverResourceOwnership(stack, region, accountId, false, Set.of());
                deleteFailedCreates(stack, region);
                previousState = snapshotForUpdate(stack);
                if (stack.isDisableRollback()) {
                    // A failure undoes none of what the update set on the stack.
                    stack.replaceTags(operationTags);
                }
                if (!isRollingBack(stack)) {
                    // Kept while the update runs, so ContinueUpdateRollback can undo one that a restart cut off.
                    stack.setUpdateRollbackSnapshot(previousState.storedByTheFailedUpdate());
                    stack.setUpdateRollbackResourceIds(List.of());
                }
            }
            Map<String, JsonNode[]> comparedProperties = new HashMap<>();
            Set<String> replacedResourceIds = new HashSet<>();
            Set<String> changedResourceIds = isCreate
                    ? Set.of()
                    : changedResourceIds(stack, templateBody, params, region, comparedProperties,
                            replacedResourceIds);
            // The state the update started from, so a resolved value can be compared with what the
            // previous template resolved to while the loop below changes ids and attributes.
            PreviousDeployment previous = isCreate
                    ? new PreviousDeployment(objectMapper.missingNode(), null, objectMapper.missingNode(),
                            objectMapper.missingNode())
                    : previousDeployment(stack, previousState, region, accountId, identity);
            JsonNode previousResources = previous.resources();
            JsonNode template = parseTemplate(templateBody);
            stack.setOriginalTemplateBody(originalTemplateBody);

            // Merge Fn::Transform/AWS::Include snippets before SAM expansion, matching AWS order:
            // an included fragment may itself carry SAM resources. mergeIncludes returns the same
            // reference, unchanged, when the template carries no AWS::Include, which is what lets
            // the check below tell a real merge apart from a no-op one.
            JsonNode beforeInclude = template;
            template = mergeAwsIncludes(template, params, region, accountId,
                    stack.getStackName(), stack.getStackId());
            boolean includeMerged = template != beforeInclude;

            // Apply SAM transform if the template declares AWS::Serverless-2016-10-31
            boolean hasSamTransform = samTransformProcessor.hasSamTransform(template);
            if (hasSamTransform) {
                LOG.infov("Applying SAM transform for stack {0}", stack.getStackName());
                template = samTransformProcessor.expandSamTemplate(template, samTransformParameters(template, params, region),
                        aliasIds(stack),
                        regionResolver.partitionForRegion(region));
            }

            // Persist the merged/expanded tree, not the raw submitted body, whenever either
            // processor actually changed it, so the change-set baseline diffs against it instead of
            // against a stale Fn::Transform node. A template neither processor touched keeps its
            // submitted body byte for byte.
            // A template CloudFormation rejects outright fails before the stack takes it on, as the
            // synchronous check does for a template no transform touched.
            requireValidConditionsIn(template);
            if (includeMerged || hasSamTransform) {
                templateBody = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(template);
            }
            Map<String, Set<String>> removedDependencies =
                    removedResourceDependencies(stack, template.path("Resources"), region);
            stack.setTemplateBody(templateBody);

            // Merge default parameter values from the template with caller-supplied params
            Map<String, String> givenParams = resolveDefaultParameters(template, params);
            stack.replaceParameters(givenParams);
            Map<String, String> resolvedParams = resolvedUpdateParameters(stack, template, givenParams,
                    stack.settingsOfTheOperation(), region);
            Map<String, String> parameterTypes = parameterTypes(template);
            stack.setResolvedParameters(new LinkedHashMap<>(resolvedParams));

            // Resolve conditions first
            Map<String, Boolean> conditions = resolveConditions(template, resolvedParams, stack, region, accountId);
            if (!isCreate && !isRollingBack(stack)) {
                noteAttempted(stack, resolvedDefinitions(template, resolvedParams, stack, region));
            }

            // A resource of a type the request's ResourceTypes leaves out fails the stack before anything is
            // provisioned, as a failure that is no one resource's.
            String undeclaredType = undeclaredResourceType(template.path("Resources"), conditions, resourceTypes);
            if (undeclaredType != null) {
                rollbackFailedExecution(stack, region, isCreate, undeclaredType, previousState, attemptedResourceIds, null);
                return;
            }
            Optional<String> changedTypes = isCreate || goesBack(stack) ? Optional.empty()
                    : changedTypes(stack, template.path("Resources"), region, () -> conditions);
            if (changedTypes.isPresent()) {
                rollbackFailedExecution(stack, region, false, changedTypes.get(), previousState, attemptedResourceIds,
                        null);
                return;
            }

            // What CloudFormation checks before it provisions anything fails the operation as a whole: the stack
            // fails with the count of findings, and its rollback finds nothing to undo.
            List<ValidationFinding> earlyFindings = validates
                    ? earlyFindings(stack, template, resolvedParams, conditions, operationTags.keySet(), region,
                            accountId, identity)
                    : List.of();
            if (!earlyFindings.isEmpty()) {
                failEarlyValidation(stack, region, isCreate, earlyFindings, previousState, attemptedResourceIds);
                return;
            }

            // Mappings
            Map<String, JsonNode> mappings = templateMappings(template);

            // Process resources in order
            JsonNode resources = template.path("Resources");
            if (!isCreate && stackTagsChanged && resources.isObject()) {
                changedResourceIds.addAll(retagged(stack, template, resolvedParams, conditions, operationTags,
                        region).keySet());
                resources.properties().iterator().forEachRemaining(entry -> {
                    if (STACK_TYPE.equals(JsonNodes.asText(entry.getValue().path("Type")))) {
                        changedResourceIds.add(entry.getKey());
                    }
                });
            }
            Map<String, String> physicalIds = new LinkedHashMap<>();
            Map<String, Map<String, String>> resourceAttrs = new LinkedHashMap<>();

            Map<String, StackResource> recoveredAttributes = isCreate ? Map.of()
                    : recoverUnchangedResourceAttributes(stack, resources, changedResourceIds, conditions, region, accountId);

            // First pass: collect existing physicalIds
            collectResourceReferences(stack.resourcesSnapshot(), physicalIds, resourceAttrs);
            recoveredAttributes.forEach((logicalId, recovered) ->
                    resourceAttrs.put(logicalId, recovered.getAttributes()));

            Map<String, String> stableParameters = stableSsmReferenceValues(stack);
            Map<String, String> stableIds = stablePhysicalIds(stack);
            boolean goesBack = goesBack(stack);
            UnaryOperator<String> dynamicReferenceValue =
                    value -> dynamicReferences.resolveAsDeployed(value, region, false, stableParameters);
            BiFunction<Map<String, String>, Map<String, Map<String, String>>, CloudFormationTemplateEngine> engineFor =
                    (ids, attributes) -> deploymentEngine(stack, region, accountId, resolvedParams, ids, attributes,
                            conditions, mappings, parameterTypes, resources, identity,
                            isCreate && stack.isDisableRollback(), dynamicReferenceValue)
                            .withDeployedReferences(stableParameters)
                            .withStablePhysicalIds(stableIds)
                            .withGoesBack(goesBack)
                            .withStackTagKeys(operationTags.keySet());
            // What the previous template resolved to under the deployment it ran in, over the state
            // the update started from; null when that deployment is not known.
            // Going back to the last stable state, the previous values are those the failed update read.
            CloudFormationTemplateEngine previousEngine = isRollingBack(stack) ? previous.engine()
                    : previous.deployedEngine();
            rollbackDeployment = previousEngine == null ? null : new RollbackDeployment(previous, resources,
                    comparedProperties, engineFor.apply(physicalIds, resourceAttrs), false);
            RollbackDeployment ownRollback = rollbackDeployment;

            List<StackResource> failedResources = List.of();
            if (resources.isObject()) {
                CfnResourceClaims claims = new CfnResourceClaims();
                if (!isCreate) {
                    claims.seed(previousState.resources(), previousResources, previousEngine);
                }
                List<String> sortedLogicalIds = topologicalSort(resources, conditions);
                Set<String> templateIds = new LinkedHashSet<>();
                resources.propertyNames().iterator().forEachRemaining(templateIds::add);

                if (!isCreate) {
                    for (String logicalId : sortedLogicalIds) {
                        StackResource existing = stack.getResources().get(logicalId);
                        if (existing != null && (dispatcher.requiresUpdateRecovery(existing)
                                || "UPDATE_FAILED".equals(existing.getStatus())
                                || goesBack && dispatcher.keepsStableState(existing))) {
                            changedResourceIds.add(logicalId);
                        }
                    }
                }

                Function<String, String> customFunction = logicalId -> {
                    JsonNode resource = resources.path(logicalId);
                    // As the template names it: two resources of one function name it in the same way.
                    return dispatcher.isCustomResourceType(JsonNodes.asText(resource.path("Type")))
                            ? resource.path("Properties").path("ServiceToken").toString() : null;
                };
                ResourceCreation<StackResource> creation = new ResourceCreation<StackResource>(sortedLogicalIds,
                        creationDependencies(resources, sortedLogicalIds, conditions, previous),
                        maxConcurrentResources(), customFunction,
                        () -> isCreate && (deferredDeletes.containsKey(stack.getStackId())
                                || waitConditionSignals.isCancelled(stack.getStackId())),
                        () -> waitConditionSignals.cancel(stack.getStackId()),
                        worker -> Thread.ofVirtual().name("cloudformation-resource").start(worker),
                        work -> CloudFormationExecutionScope.call(identity,
                                () -> RequestScopes.callAs(accountId, region, work)))
                        .failingAlone(stack.isDisableRollback());
                // Provisions one resource, and answers it when that failed. It does so for several at once, which share
                // what is guarded by physicalIds.
                Function<String, StackResource> provision = logicalId -> {
                    JsonNode resDef = resources.get(logicalId);
                    String type = JsonNodes.asText(resDef.path("Type"));
                    String deletionPolicy = JsonNodes.asText(resDef.path("DeletionPolicy"), null);

                    CloudFormationTemplateEngine engine;
                    synchronized (physicalIds) {
                        // Everything this resource depends on is created, and is all its template values can name.
                        engine = engineFor.apply(new LinkedHashMap<>(physicalIds), new LinkedHashMap<>(resourceAttrs));
                    }
                    // AWS::NoValue removes the property, wherever the template puts it, so no
                    // provisioner sees it: not a member, a list item or a whole property.
                    JsonNode props = engine.omitNoValue(resDef.path("Properties"));

                    StackResource resource = stack.getResources().get(logicalId);
                    if (isUndeletedCreate(resource)) {
                        // What a rollback could not delete is not updated: the resource is made anew.
                        stack.getUndeletedResources().add(resource);
                        resource = null;
                    }
                    StackResource previousResource = resource;
                    if (previousResource != null && isDone(previousResource)
                            && previous.left().path(logicalId).isMissingNode()) {
                        // A stack stored by an earlier version may still have it.
                        dispatcher.forgetUndo(previousResource);
                    }
                    String priorId = previousResource != null ? previousResource.getPhysicalId() : null;
                    Map<String, String> priorAttrs = new HashMap<>();
                    if (previousResource != null && previousResource.getAttributes() != null) {
                        for (Map.Entry<String, String> entry : previousResource.getAttributes().entrySet()) {
                            if (entry.getValue() != null) {
                                priorAttrs.put(entry.getKey(), entry.getValue());
                            }
                        }
                    }
                    if (resource == null) {
                        resource = new StackResource();
                        resource.setLogicalId(logicalId);
                        resource.setResourceType(type);
                        stack.getResources().put(logicalId, resource);
                    }

                    // A logical id the stack did not hold is created, even on an update, as AWS
                    // reports it; that includes a resource whose condition just turned true.
                    boolean creating = isCreate || previousResource == null;
                    String inProgressStatus = creating
                            ? "CREATE_IN_PROGRESS"
                            : "UPDATE_IN_PROGRESS";
                    addEvent(
                            stack,
                            logicalId,
                            resource.getPhysicalId(),
                            type,
                            inProgressStatus,
                            null);
                    synchronized (physicalIds) {
                        attemptedResourceIds.add(logicalId);
                        if (!isCreate && !isRollingBack(stack)) {
                            stack.setUpdateRollbackResourceIds(List.copyOf(attemptedResourceIds));
                        }
                    }
                    persistProgress(stack);
                    CfnResourceSignals.Pending signals;
                    String metadata;
                    try {
                        metadata = resolvedMetadata(resDef, engine);
                        if (creating) {
                            // An instance reads it with cfn-init while its resource is still being created.
                            resource.setMetadata(metadata);
                        }
                        JsonNode creationPolicy = resDef.has("CreationPolicy")
                                ? engine.resolveNode(resDef.get("CreationPolicy")) : null;
                        signals = resourceSignals.begin(stack.getStackId(), logicalId, type, creationPolicy,
                                creationPolicy == null ? null : engine.resolveNode(props));
                    } catch (AwsException invalidPolicy) {
                        if (!creating) {
                            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR,
                                    CfnRollback.WROTE_NOTHING);
                        }
                        resource.setStatus(creating ? "CREATE_FAILED" : "UPDATE_FAILED");
                        resource.setStatusReason(invalidPolicy.getMessage());
                        addEvent(stack, logicalId, resource.getPhysicalId(), type,
                                resource.getStatus(), resource.getStatusReason());
                        return resource;
                    }
                    // Written after the resource's own event, so that a failure stands before the clean-up it caused.
                    List<StackEvent> failedDeletes = new ArrayList<>();
                    if (STACK_TYPE.equals(type)) {
                        resource = executeNestedStack(stack, logicalId,
                                props.isMissingNode() ? null : props,
                                engine, operationTags, region, accountId, isCreate, refusesReplacement,
                                previousResource, identity);
                    } else {
                        JsonNode previousDefinition = previousResources.path(logicalId);
                        boolean declaredBefore = type.equals(JsonNodes.asText(previousDefinition.path("Type")));
                        JsonNode deployedProps = declaredBefore && previousDefinition.path("Properties").isObject()
                                ? previousDefinition.path("Properties") : null;
                        String conflictingId = claims.claim(CfnResourceClaims.identity(type, logicalId, props, engine),
                                logicalId, priorId, stack.getResources());
                        JsonNode left = previous.left().path(logicalId);
                        String notUndone = conflictingId == null ? null
                                : conflictingId + " already exists in stack " + stack.getStackId();
                        try {
                            if (notUndone == null && !left.isMissingNode()
                                    && finishUndo(stack, resource, region, ownRollback)) {
                                left = objectMapper.missingNode();
                            }
                        } catch (RuntimeException e) {
                            notUndone = reasonOf(e);
                        }
                        JsonNode priorProps = DeployedTemplate.withLeft(deployedProps, left);
                        JsonNode provisionProps = props.isMissingNode() ? null : props;
                        JsonNode[] comparedForms = comparedProperties.get(logicalId);
                        boolean updating = ProvisionContext.isUpdate(resource.getPhysicalId());
                        // The preview's Replacement, or a create-only value that resolves differently now
                        // than it did when the stack was last updated: a resource this update changed
                        // after the preview was computed (a GetAtt of a resource whose attributes moved).
                        // A block that was missing counts as an empty one, as in the preview.
                        boolean replaces = replacedResourceIds.contains(logicalId)
                                || (updating && resolvedCreateOnlyChanged(type, logicalId,
                                        declaredBefore && deployedProps == null
                                                ? objectMapper.createObjectNode() : deployedProps,
                                        provisionProps, engine,
                                        CloudFormationTemplateEngine.forReplacement(previousEngine, engine)));
                        // After that decision: the tags of the stack are no reason to replace a resource.
                        Map<String, String> priorStackTags = CfnStackTags.held(type, resource);
                        Map<String, String> stackTags = CfnStackTags.of(type, operationTags,
                                updating && !replaces ? resource : null);
                        priorProps = !declaredBefore && priorProps == null ? null
                                : CfnStackTags.merged(type, priorProps, priorStackTags, previousEngine);
                        provisionProps = CfnStackTags.merged(type, provisionProps, stackTags, engine);
                        PropertyChanges changes = PropertyChanges.between(type,
                                updating, priorProps,
                                provisionProps,
                                comparedForms != null ? comparedForms[0] : null,
                                comparedForms != null ? comparedForms[1] : null,
                                updating ? replaces : null);
                        if (updating) {
                            changes = CfnResolvedChanges.withResolvedMoves(changes, logicalId, type, previousEngine,
                                    engine, resource);
                            if (!stableParameters.isEmpty()) {
                                changes = CfnResolvedChanges.withoutUnmoved(changes, logicalId, engine, resource);
                            }
                            changes = CfnStackTags.withMoved(changes, type, priorStackTags, stackTags);
                        }
                        Map<String, String> attributes = resource.getAttributes();
                        if (!left.isMissingNode()) {
                            // A failed update may have changed any of them, so none is known to be as it was.
                            changes = changes.rewritingUnchanged();
                            StackResource owing = copyResource(resource);
                            dispatcher.oweUndo(owing);
                            attributes = owing.getAttributes();
                        }
                        if (goesBack(stack)) {
                            changes = changes.goingBack();
                        }
                        String lookupValues = CfnResolvedChanges.lookupValues(provisionProps, engine, resource);
                        String refused = notUndone != null ? notUndone
                                : updating && replaces && refusesReplacement ? CfnExceptions.REPLACEMENT_REFUSED : null;
                        resource = refused != null
                                ? creating ? refusedCreate(resource, refused) : unappliedUpdate(previousResource, refused)
                                : dispatcher.provision(logicalId, type, provisionProps,
                                engine, region, accountId, stack.getStackName(),
                                resource.getPhysicalId(), attributes,
                                event -> {
                                    if ("DELETE_FAILED".equals(event.getResourceStatus())) {
                                        failedDeletes.add(event);
                                    } else if (signals == null || !"CREATE_COMPLETE".equals(event.getResourceStatus())
                                            && !"UPDATE_COMPLETE".equals(event.getResourceStatus())) {
                                        addEvent(stack, logicalId, event.getPhysicalResourceId(), type,
                                                event.getResourceStatus(), event.getResourceStatusReason());
                                    }
                                },
                                priorProps, changes, stack.getDelegatedRoleBoundaryArn(), previousEngine,
                                resDef.get("UpdatePolicy"), previousDefinition.get("UpdatePolicy"),
                                JsonNodes.asText(resDef.path("UpdateReplacePolicy"), null), refusesReplacement);
                        if (resource.getStatus() != null && resource.getStatus().endsWith("_COMPLETE")) {
                            CfnResolvedChanges.remember(resource, lookupValues);
                            CfnStackTags.remember(resource, stackTags);
                        } else if (refused == null) {
                            CfnStackTags.tried(resource, stackTags);
                        }
                    }
                    resource.setMetadata(metadata);
                    resource.setUpdateReplacePolicy(
                            JsonNodes.asText(resDef.path("UpdateReplacePolicy"), null));
                    if (!creating) {
                        if ("CREATE_COMPLETE".equals(resource.getStatus())) {
                            resource.setStatus("UPDATE_COMPLETE");
                        } else if ("CREATE_FAILED".equals(resource.getStatus())) {
                            resource.setStatus("UPDATE_FAILED");
                        }
                    }
                    // Both branches return a fresh StackResource, so the policy is carried over here
                    // rather than on the instance the loop started with. A template that sets none gets the policy
                    // AWS gives the type, which is the one the stack's delete, and an update dropping it, then apply.
                    resource.setDeletionPolicy(deletionPolicy != null ? deletionPolicy
                            : dispatcher.defaultDeletionPolicy(type, props));
                    resource.setDeletionPolicyByDefault(deletionPolicy == null);
                    // A fresh StackResource carries the model's wall-clock default; date it on the
                    // service clock like every other time of the stack.
                    resource.setTimestamp(now());
                    if (STACK_TYPE.equals(type) || dispatcher.isCustomResourceType(type)) {
                        synchronized (physicalIds) {
                            recordTemplateUses(resource, collectResourceDependencies(resDef, templateIds, conditions),
                                    physicalIds);
                        }
                    }
                    stack.getResources().put(logicalId, resource);

                    boolean creationSignalFailed = false;
                    if (signals != null && ("CREATE_COMPLETE".equals(resource.getStatus())
                            || "UPDATE_COMPLETE".equals(resource.getStatus()))
                            && (creating || !Objects.equals(priorId, resource.getPhysicalId())
                            || dispatcher.hasReplacementUpdate(resource))) {
                        resource.setStatus(inProgressStatus);
                        persistStack(stack);
                        String failure = waitConditionSignals.duringExternalWait(stack.getStackId(),
                                signals::await, signals::cancel);
                        String operation = creating ? "CREATE" : "UPDATE";
                        resource.setStatus(operation + (failure == null ? "_COMPLETE" : "_FAILED"));
                        resource.setStatusReason(failure);
                        creationSignalFailed = failure != null;
                        if (creationSignalFailed && creating) {
                            resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
                        }
                    }
                    resourceSignals.finish(stack.getStackId(), logicalId, signals);
                    if (creation.anyFailed() && !stack.isDisableRollback()
                            && "CREATE_COMPLETE".equals(resource.getStatus())) {
                        // AWS cancels what it is still creating when another resource fails, and rolls it back too.
                        resource.setStatus("CREATE_FAILED");
                        resource.setStatusReason(CREATION_CANCELLED);
                        resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
                    }

                    String formerId;
                    synchronized (physicalIds) {
                        formerId = physicalIds.put(logicalId, resource.getPhysicalId());
                        resourceAttrs.put(logicalId, resource.getAttributes());
                    }

                    if (!isCreate) {
                        // Before this resource counts as done, so whatever depends on it sees that it has changed, too.
                        synchronized (physicalIds) {
                            addChangedDependents(resource, formerId, priorAttrs, sortedLogicalIds, resources,
                                    templateIds, conditions, engine, changedResourceIds);
                        }
                    }

                    addEvent(stack, logicalId, resource.getPhysicalId(), type,
                            resource.getStatus(), resource.getStatusReason());
                    for (StackEvent failed : failedDeletes) {
                        addEvent(stack, logicalId, failed.getPhysicalResourceId(), type,
                                failed.getResourceStatus(), failed.getResourceStatusReason());
                    }
                    persistProgress(stack);

                    if ("CREATE_FAILED".equals(resource.getStatus())
                            || "UPDATE_FAILED".equals(resource.getStatus())) {
                        // A provisioner that keeps the failed attempt's identity and tracking for
                        // its own rollback is not restored here; the rollback walker owns it.
                        if (!isCreate && previousResource != null
                                && !creationSignalFailed
                                && !isLeftToRollback(previousResource, resource, ownRollback)) {
                            // Provisioners work on a copy of the stored resource metadata. Keep the
                            // last known-good identity and status when an update attempt fails so a
                            // later retry or stack deletion still manages the original resource.
                            // Preserve any additional resources that the failed attempt could not
                            // clean up, otherwise restoring this object would orphan them.
                            dispatcher.mergeFailedUpdateResourceTracking(previousResource, resource);
                            String rollbackFailure = resource.getAttributes().get(
                                    CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
                            if (rollbackFailure == null) {
                                // The rollback walker must know this resource is already restored;
                                // otherwise an earlier UPDATE_COMPLETE status looks like an
                                // unhandled mutation and incorrectly becomes ROLLBACK_FAILED.
                                previousResource.getAttributes().put(
                                        CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR,
                                        resource.getAttributes().getOrDefault(
                                                CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR,
                                                CfnRollback.RESTORED_AS_FAR_AS_KNOWN));
                            } else {
                                // Restoration was attempted eagerly by the provisioner but did not
                                // complete. Carry that failure onto the committed resource so the
                                // rollback walker reports UPDATE_ROLLBACK_FAILED rather than claiming
                                // the stale snapshot is live.
                                previousResource.getAttributes().put(
                                        CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                                        rollbackFailure);
                            }
                            if (stack.isDisableRollback()) {
                                previousResource.setStatus(resource.getStatus());
                                previousResource.setStatusReason(resource.getStatusReason());
                            }
                            stack.getResources().put(logicalId, previousResource);
                        }
                        return resource;
                    }
                    return null;
                };
                Map<String, StackResource> before = previousState.resources();
                Object oneChange = new Object();
                AtomicBoolean changeFailed = new AtomicBoolean();
                Function<String, StackResource> provisionChanged = logicalId -> {
                    boolean held;
                    synchronized (physicalIds) {
                        if (!changedResourceIds.contains(logicalId) || skips.resourceIds().contains(logicalId)) {
                            return null;
                        }
                        StackResource skipped = unknown.remove(logicalId);
                        if (skipped != null) {
                            // It reads what this update moved, which the preview could not tell.
                            before.remove(logicalId);
                            leaveUnknown(stack, skipped);
                        }
                        held = stack.getResources().containsKey(logicalId);
                    }
                    // A wait or a custom resource's function holds up no change, as it may wait for one.
                    if (!held || customFunction.apply(logicalId) != null || isWaitCondition(resources, logicalId)) {
                        return changeFailed.get() ? null : provision.apply(logicalId);
                    }
                    // Changes to what the stack holds go one after another: a service may lose one of two at once.
                    synchronized (oneChange) {
                        // One that waited its turn is not begun after a failure: the rollback would have to undo it.
                        if (changeFailed.get() || creation.anyFailed()) {
                            return null;
                        }
                        boolean changed = false;
                        try {
                            StackResource failure = provision.apply(logicalId);
                            changed = failure == null;
                            return failure;
                        } finally {
                            if (!changed && !stack.isDisableRollback()) {
                                changeFailed.set(true);
                            }
                        }
                    }
                };
                try {
                    failedResources = creation.run(logicalId -> {
                        try {
                            return (isCreate ? provision : provisionChanged).apply(logicalId);
                        } catch (RuntimeException e) {
                            markBrokenOff(stack, logicalId, e);
                            throw e;
                        }
                    });
                } finally {
                    // The failure's own; a delete's lasts until this execution ends.
                    if (creation.anyFailed() && !deferredDeletes.containsKey(stack.getStackId())) {
                        waitConditionSignals.clearCancellation(stack.getStackId());
                    }
                }
                if (failedResources.isEmpty() && !creation.startedEvery()) {
                    LOG.infov("The {0} of stack {1} is cancelled, so it stops", isCreate ? "create" : "update",
                            stack.getStackName());
                    // A delete that waits for this create removes what it made. Nothing else does after a parent's
                    // cancellation or a shutdown, which would leave the stack CREATE_IN_PROGRESS for good.
                    if (stack.getParentId() != null || !deferredDeletes.containsKey(stack.getStackId())) {
                        rollbackFailedExecution(stack, region, isCreate, CREATION_CANCELLED, previousState,
                                attemptedResourceIds, rollbackDeployment);
                    }
                    return;
                }
            }

            // A resource failed to provision: stop, and (on create) roll back what we built so a
            // corrected re-deploy starts from a clean slate (acceptance criterion #9).
            if (!failedResources.isEmpty()) {
                rollbackFailedExecution(
                        stack, region, isCreate, failedResources, previousState,
                        attemptedResourceIds, rollbackDeployment);
                return;
            }

            CloudFormationTemplateEngine finalEngine = new CloudFormationTemplateEngine(
                    accountId, region, stack.getStackName(),
                    stack.getStackId(), resolvedParams, physicalIds, resourceAttrs, conditions, mappings, objectMapper,
                    exportResolver(accountId, region),
                    dynamicReferenceValue,
                    (name, output, outputRegion, roleArn) ->
                            resolveStackOutput(accountId, name, output, outputRegion, roleArn, identity),
                    parameterTypes,
                    resourceValueResolver(resources));

            // Resolve outputs before mutating stack/global export state, so failed updates do not
            // leave stale or partially registered exports behind.
            Map<String, String> oldExports = stack.exportsSnapshot();
            Map<String, String> newOutputs = new LinkedHashMap<>();
            Map<String, String> newExports = new LinkedHashMap<>();
            Map<String, String> newOutputExportNames = new LinkedHashMap<>();
            // An output whose Condition is false is left out unresolved, as on AWS: DescribeStacks
            // does not list it, and what it reads is never read (measured, eu-west-1, 2026-10-16).
            Map<String, JsonNode> outputs = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> output : template.path("Outputs").properties()) {
                String condition = JsonNodes.asText(output.getValue().path("Condition"), null);
                if (condition == null || conditions.getOrDefault(condition, false)) {
                    outputs.put(output.getKey(), output.getValue());
                }
            }
            Map<String, String> outputValues = new LinkedHashMap<>();
            Map<String, String> formerOutputs = stack.outputsSnapshot();
            for (Map.Entry<String, JsonNode> output : outputs.entrySet()) {
                try {
                    // The same blocks in another text are no change to a stack that imports or reads the output.
                    outputValues.put(output.getKey(), CidrCanonicalizer.keepingIpv6Text(
                            formerOutputs.get(output.getKey()), finalEngine.resolveString(
                                    output.getValue().path("Value"),
                                    "Template format error: Every Value member must be a string.")));
                } catch (AwsException e) {
                    LOG.warnv("Stack {0} output {1} failed: {2}", stack.getStackName(), output.getKey(),
                            e.getMessage());
                    rollbackFailedExecution(stack, region, isCreate, e.getMessage(), previousState,
                            attemptedResourceIds, rollbackDeployment);
                    return;
                }
            }
            outputs.forEach((key, outputDef) -> {
                String value = outputValues.get(key);
                newOutputs.put(key, value);

                // Register exports
                JsonNode exportNode = outputDef.path("Export").path("Name");
                if (!exportNode.isMissingNode()) {
                    String exportName = finalEngine.resolve(exportNode);
                    validateExportNameAvailable(region, exportName, oldExports, newExports);
                    newExports.put(exportName, value);
                    newOutputExportNames.put(key, exportName);
                }
            });

            String exportInUse = exportInUseByUpdate(stack, oldExports, newExports);
            if (exportInUse != null) {
                LOG.warnv("Stack {0} update refused: {1}", stack.getStackName(), exportInUse);
                rollbackFailedExecution(stack, region, isCreate, exportInUse, previousState,
                        attemptedResourceIds, rollbackDeployment);
                return;
            }

            stack.replaceOutputs(newOutputs);
            stack.replaceExports(newExports);
            stack.replaceOutputExportNames(newOutputExportNames);
            stack.setImportedExports(CfnImports.importedNames(template, finalEngine, conditions));
            recordDynamicReferenceDigests(stack, template, region);
            newExports.forEach((exportName, value) -> {
                String logicalKey = exportKey(region, exportName);
                exports.put(accountExportKey(accountId, logicalKey), value);
                exportBackend.putForAccount(accountId, logicalKey, value);
                LOG.infov("Registered export {0} = {1} from stack {2}",
                        exportName, value, stack.getStackName());
            });
            removeExports(accountId, region, obsoleteExportNames(oldExports.keySet(), newExports.keySet()));

            if (isCreate) {
                stack.replaceTags(operationTags);
            }

            if (!isCreate) {
                if (stackPolicy != null) {
                    stack.setStackPolicyBody(stackPolicy);
                }
                stack.replaceTags(operationTags);
                Runnable commit = () -> commitUpdate(stack, resources, conditions, physicalIds, removedDependencies,
                        recoveredAttributes, attemptedResourceIds, region, skips.completionReason());
                if (nestedUpdate) {
                    // "CloudFormation doesn't start cleaning up nested stack resources until all nested stacks have
                    // been updated or have rolled back": the root's end commits this update or undoes it.
                    // https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/troubleshooting.html
                    StackUpdateSnapshot updatedFrom = previousState;
                    nestedUpdates.put(stack.getStackId(), new NestedUpdate(previousState, attemptedResourceIds,
                            rollbackDeployment, commit, () -> keepNestedUpdate(stack, resources, conditions,
                                    physicalIds, removedDependencies, recoveredAttributes, updatedFrom,
                                    attemptedResourceIds, region)));
                    reportUpdateCleanup(stack, null);
                    return;
                }
                updateCommitted = true;
                commit.run();
                return;
            }

            if (stack.getParentId() == null) {
                commitCreates(stack, region, false);
            }
            // Recorded before the status, as the failed paths do: once the status is terminal another
            // operation may take the stack and its token, and this event carries this operation's.
            String completed = completedReason(stack);
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "CREATE_COMPLETE", completed);
            stack.setStatusReason(completed);
            stack.setStatus("CREATE_COMPLETE");
            persistStack(stack);
            LOG.infov("Stack {0} execution complete: CREATE_COMPLETE", stack.getStackName());

        } catch (Exception e) {
            if (!isCreate && updateCommitted) {
                updateCleanupDidNotFinish(stack, e);
                return;
            }
            LOG.errorv("Stack {0} execution failed: {1}", stack.getStackName(), e.getMessage());
            if (isCreate) {
                stack.setStatusReason(e.getMessage());
                stack.replaceTags(operationTags);
                if (deletesFailedCreate(stack)) {
                    deleteFailedCreate(stack, region, e.getMessage());
                    return;
                }
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "CREATE_FAILED", e.getMessage());
                stack.setStatus("CREATE_FAILED");
                persistStack(stack);
            } else if (stack.isDisableRollback()) {
                keepFailedUpdate(stack, region, previousState, attemptedResourceIds, e.getMessage(),
                        rollbackDeployment);
            } else {
                stack.replaceTags(previousTags);
                rollbackFailedUpdate(
                        stack, region, previousState, attemptedResourceIds, e.getMessage(), rollbackDeployment);
            }
        } finally {
            resourceSignals.finishStack(stack.getStackId());
        }
    }

    /**
     * Ends an update that nothing undoes any more: deletes what it replaced and removed, and lets the nested stacks it
     * updated do the same.
     */
    private void commitUpdate(Stack stack, JsonNode resources, Map<String, Boolean> conditions,
                              Map<String, String> physicalIds, Map<String, Set<String>> removedDependencies,
                              Map<String, StackResource> recoveredAttributes,
                              Set<String> attemptedResourceIds, String region, String completionReason) {
        putRecovered(stack, recoveredAttributes, attemptedResourceIds);
        stack.setUpdateRollbackSnapshot(null);
        stack.setUpdateRollbackResourceIds(null);
        stack.setDeployedTemplateBody(null);
        stack.setLastStableState(null);
        boolean rollingBack = isRollingBack(stack);
        boolean goesBack = goesBack(stack);
        if (!rollingBack) {
            commitCreates(stack, region, goesBack);
        }
        refreshTemplateUses(stack, resources, conditions, physicalIds);
        keepRemovedUses(stack, removedDependencies, physicalIds);
        // The committed template and new physical IDs must be durable before old
        // resources are deleted during post-update cleanup.
        if ("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS".equals(stack.getStatus())) {
            persistStack(stack);
        } else if (rollingBack || hasReplacementUpdates(stack)
                || hasRemovedOrConditionFalseResources(stack, resources, conditions)
                || !stack.getUndeletedResources().isEmpty()
                || stack.resourcesSnapshot().values().stream().anyMatch(this::isUpdatedNestedStack)) {
            reportUpdateCleanup(stack, null);
        }
        // Both cleanup paths feed the single final status/reason writer. A removed resource
        // whose delete failed is tried once more after the replacement cleanup, as an entity
        // a replacement displaced can still use it: an old load balancer on a subnet the same
        // update removed.
        List<StackResource> undeleted = stack.undeletedResourcesSnapshot();
        List<StackResource> removed = removedOrConditionFalseResources(stack, resources, conditions, region);
        List<StackResource> retried = deleteRemovedOrConditionFalseResources(stack, resources, conditions, region);
        // A resource now gone from the stack can still owe a delete a skipped rollback left,
        // whatever its DeletionPolicy says about its own entity. It shares the rounds of the
        // others, as what it owes can still use what they owe.
        removed.removeAll(stack.getResources().values());
        List<UpdateCleanupFailure> displacedFailures = finishCommittedResourceCleanup(stack, region, removed);
        List<UpdateCleanupFailure> cleanupFailures = new ArrayList<>();
        for (StackResource resource : retried) {
            UpdateCleanupFailure failure = deleteRemovedResource(stack, resource, region, true);
            if (failure != null) {
                cleanupFailures.add(failure);
            }
        }
        cleanupFailures.addAll(displacedFailures);
        cleanupFailures.addAll(deleteUndeleted(stack, undeleted, region));
        if (goesBack) {
            commitCreates(stack, region, false);
        }
        finishCommittedStackUpdate(stack, cleanupFailures, completionReason);
    }

    private static void putRecovered(Stack stack, Map<String, StackResource> recoveredAttributes,
                                     Set<String> attemptedResourceIds) {
        recoveredAttributes.forEach((logicalId, recovered) -> {
            if (!attemptedResourceIds.contains(logicalId)) {
                stack.getResources().put(logicalId, recovered);
            }
        });
    }

    /**
     * Ends the update of a nested stack that got through where that of its root failed and is left as it is. The root
     * may still go back to its last stable state, so nothing is deleted: what the update removed stays in the stack,
     * and what it replaced is owed, until an update of the root gets through or the stack is deleted.
     */
    private void keepNestedUpdate(Stack stack, JsonNode resources, Map<String, Boolean> conditions,
                                  Map<String, String> physicalIds, Map<String, Set<String>> removedDependencies,
                                  Map<String, StackResource> recoveredAttributes,
                                  StackUpdateSnapshot previousState, Set<String> attemptedResourceIds, String region) {
        putRecovered(stack, recoveredAttributes, attemptedResourceIds);
        refreshTemplateUses(stack, resources, conditions, physicalIds);
        keepRemovedUses(stack, removedDependencies, physicalIds);
        List<StackResource> updated = resourcesInCreationOrder(stack, region).stream()
                .filter(resource -> attemptedResourceIds.contains(resource.getLogicalId())
                        && previousState.resources().containsKey(resource.getLogicalId()))
                .collect(Collectors.toCollection(ArrayList::new));
        keepUpdated(stack, updated);
        if (hasRemovedOrConditionFalseResources(stack, resources, conditions)) {
            Set<String> declared = new HashSet<>(resources.propertyNames());
            declared.removeAll(removedOrConditionFalseResources(stack, resources, conditions, region).stream()
                    .map(StackResource::getLogicalId).toList());
            recordDeployed(stack, previousState, declared, Map.of(), region);
        } else {
            stack.setDeployedTemplateBody(null);
        }
        stack.setLastStableState(null);
        stack.setUpdateRollbackSnapshot(null);
        stack.setUpdateRollbackResourceIds(null);
        finishCommittedStackUpdate(stack, List.of(), null);
    }

    /** Ends the part that {@code updated}, which got through, have in an update that is left failed. */
    private void keepUpdated(Stack stack, List<StackResource> updated) {
        putDependentsFirst(updated);
        List<StackResource> settled = new ArrayList<>();
        for (StackResource resource : updated) {
            if (dispatcher.hasReplacementUpdate(resource)) {
                dispatcher.oweReplaced(resource);
            } else if (!endNestedUpdate(resource, stack.getRegion(), ownerAccount(stack), NestedUpdate::keep)) {
                settled.add(resource);
            }
        }
        finishCommittedResourceCleanup(stack, settled, resource -> false);
    }

    /** Whether the update being run goes back to the last stable state, as {@link #rollBackToStableState} has it do. */
    private static boolean isRollingBack(Stack stack) {
        return stack.getStatus() != null && stack.getStatus().startsWith("UPDATE_ROLLBACK_");
    }

    /** As {@link #isRollingBack}, true too for a stack nested in one that is going back now. */
    private boolean goesBack(Stack stack) {
        if (isRollingBack(stack)) {
            return true;
        }
        Stack parent = stack.getParentId() == null ? null
                : resolveStack(stack.getParentId(), stack.getRegion(), ownerAccount(stack));
        // One that went back earlier has that status until its next operation, also while a nested stack is updated.
        return parent != null && parent.getStatus() != null && parent.getStatus().endsWith("_IN_PROGRESS")
                && goesBack(parent);
    }

    /** Whether the delete of a resource that the template does not have undoes its create, by a failed update. */
    private boolean undoesCreate(Stack stack, StackResource resource) {
        return isRollingBack(stack) || dispatcher.keepsStableState(resource) && goesBack(stack);
    }

    /**
     * Forgets how to undo the creates of an operation that is done, those of the nested stacks it made included, and
     * what the resources keep of the last stable state, unless the clean-up still {@code needsStableState}.
     */
    private void commitCreates(Stack stack, String region, boolean needsStableState) {
        boolean forgot = false;
        for (StackResource resource : stack.getResources().values()) {
            forgot |= CfnRollback.commitCreate(resource);
            forgot |= !needsStableState && CfnRollback.forgetStableState(resource);
            Stack nested = STACK_TYPE.equals(resource.getResourceType()) && resource.getPhysicalId() != null
                    ? resolveStack(resource.getPhysicalId(), region, ownerAccount(stack)) : null;
            if (nested != null && "CREATE_COMPLETE".equals(nested.getStatus())) {
                commitCreates(nested, region, needsStableState);
            }
        }
        if (forgot && stack.getParentId() != null) {
            persistStack(stack);
        }
    }

    private boolean isUpdatedNestedStack(StackResource resource) {
        return STACK_TYPE.equals(resource.getResourceType()) && resource.getPhysicalId() != null
                && nestedUpdates.containsKey(resource.getPhysicalId());
    }

    /** Ends the update of the nested stack the resource names with {@code end}, and answers false when it had none. */
    private boolean endNestedUpdate(StackResource resource, String region, String accountId,
                                    Function<NestedUpdate, Runnable> end) {
        if (!isUpdatedNestedStack(resource)) {
            return false;
        }
        NestedUpdate update = nestedUpdates.remove(resource.getPhysicalId());
        try {
            end.apply(update).run();
        } catch (RuntimeException e) {
            Stack nested = resolveStack(resource.getPhysicalId(), region, accountId);
            if (nested != null) {
                updateCleanupDidNotFinish(nested, e);
            }
        }
        return true;
    }

    private void updateCleanupDidNotFinish(Stack stack, Exception cause) {
        LOG.errorv("Stack {0} update cleanup could not finish: {1}", stack.getStackName(), cause.getMessage());
        reportUpdateCleanup(stack, cause.getMessage());
    }

    private void reportUpdateCleanup(Stack stack, String reason) {
        String status = isRollingBack(stack) ? "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS"
                : "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS";
        stack.setStatusReason(reason);
        stack.setStatus(status);
        addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, status, reason);
        persistStack(stack);
    }

    /**
     * Why the stack fails for a resource of a type {@code declared}, the request's {@code ResourceTypes}, leaves out,
     * or null when the request names none or names every type the template creates. The API reference: "If the list
     * of resource types doesn't include a resource that you're creating, the stack creation fails", and for an update
     * "the stack update fails"; the User Guide: "users must specify all the resource types that are in their
     * template". A resource whose condition is false is not created, so its type needs no naming.
     */
    static String undeclaredResourceType(JsonNode resources, Map<String, Boolean> conditions, List<String> declared) {
        if (declared == null || declared.isEmpty() || !resources.isObject()) {
            return null;
        }
        for (Map.Entry<String, JsonNode> resource : resources.properties()) {
            String condition = JsonNodes.asText(resource.getValue().path("Condition"), null);
            String type = JsonNodes.asText(resource.getValue().path("Type"), null);
            if (type != null && (condition == null || conditions.getOrDefault(condition, false))
                    && !declaresResourceType(declared, type)) {
                return "Resource type " + type + " of resource " + resource.getKey()
                        + " is not among the ResourceTypes the request specified.";
            }
        }
        return null;
    }

    /**
     * As {@link #changedTypes(Stack, JsonNode, String, Supplier)}, before the update begins. Empty for a template that
     * does not process: its execution reports why, or looks again.
     */
    private Optional<String> changedTypes(Stack stack, String templateBody, Map<String, String> parameters,
                                          String region, String accountId) {
        try {
            Map<String, String> given = parameters == null ? Map.of() : parameters;
            JsonNode template = expandedUpdateTemplate(stack, templateBody, given, region);
            if (template == null) {
                return Optional.empty();
            }
            return changedTypes(stack, template.path("Resources"), region, () -> resolveConditions(template,
                    resolveSsmParameters(template, resolveDefaultParameters(template, given), region), stack, region,
                    accountId));
        } catch (AwsException e) {
            LOG.debugv("The types of an update of {0} are not compared yet: {1}", stack.getStackName(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Why CloudFormation refuses an update that gives a resource of the stack another type, or empty for any other. The
     * new type would change and delete an entity of its own by the ID of the former resource.
     */
    private Optional<String> changedTypes(Stack stack, JsonNode resources, String region,
                                          Supplier<Map<String, Boolean>> conditions) {
        List<String> changed = new ArrayList<>();
        Map<String, String> declared = declaredTypes(stack, region);
        Map<String, StackResource> held = stack.resourcesSnapshot();
        resources.properties().forEach(entry -> {
            StackResource resource = held.get(entry.getKey());
            if (resource == null || resource.getPhysicalId() == null || isUndoneCreate(resource)
                    || "DELETE_COMPLETE".equals(resource.getStatus())) {
                return;
            }
            String type = ownType(stack, declared, resource);
            // One of the serverless transform is stored for a resource that an earlier image did not expand.
            if (type != null && !type.startsWith("AWS::Serverless::")
                    && !type.equals(JsonNodes.asText(entry.getValue().path("Type")))) {
                changed.add(entry.getKey());
            }
        });
        if (!changed.isEmpty()) {
            Map<String, Boolean> active = conditions.get();
            changed.removeIf(logicalId -> {
                String condition = JsonNodes.asText(resources.path(logicalId).path("Condition"), null);
                return condition != null && !active.getOrDefault(condition, false);
            });
        }
        return changed.isEmpty() ? Optional.empty()
                : Optional.of("Update of resource type is not permitted. The new template modifies resource type of "
                        + "the following resources: " + changed);
    }

    /**
     * The type the resource had when the stack was last stable, whatever an earlier image has stored: that let an
     * update change it, and its rollback did not put it back.
     */
    private static String ownType(Stack stack, Map<String, String> declared, StackResource resource) {
        StackResource settled = beforeFailedUpdate(stack, resource);
        String type = declared.get(resource.getLogicalId());
        return settled == null ? resource.getResourceType()
                : type == null || !Objects.requireNonNullElse(settled.getStatus(), "").endsWith("_COMPLETE")
                ? settled.getResourceType() : type;
    }

    /**
     * The types that the template of the last stable state gives its resources. A definition whose condition is false
     * gives none: it only removes the resource, which the stack still has where that did not end.
     */
    private Map<String, String> declaredTypes(Stack stack, String region) {
        StackUpdateSnapshot stable = beforeFailedUpdate(stack);
        JsonNode template = parsePreviousTemplate(stack, stable != null ? stable.templateBody()
                : deployedTemplateBody(stack, stack.getTemplateBody()));
        Map<String, Boolean> conditions = previousConditions(stack, template,
                stable != null ? stable.deployedParameters() : deployedParameters(stack), region, ownerAccount(stack));
        Map<String, String> types = new HashMap<>();
        template.path("Resources").properties().forEach(entry -> {
            String type = JsonNodes.asText(entry.getValue().path("Type"), null);
            String condition = JsonNodes.asText(entry.getValue().path("Condition"), null);
            if (type != null && !type.startsWith("AWS::Serverless::") && (condition == null
                    || conditions != null && conditions.getOrDefault(condition, false))) {
                types.put(entry.getKey(), type);
            }
        });
        return types;
    }

    /** The state of the stack before its update failed, or null where none did. */
    private static StackUpdateSnapshot beforeFailedUpdate(Stack stack) {
        return stack.getLastStableState() != null ? stack.getLastStableState() : stack.getUpdateRollbackSnapshot();
    }

    /** What the resource was then, or null for one that the failed update added. */
    private static StackResource beforeFailedUpdate(Stack stack, StackResource resource) {
        StackUpdateSnapshot stable = beforeFailedUpdate(stack);
        return stable == null ? resource : stable.resources().get(resource.getLogicalId());
    }

    /**
     * Gives a resource that an update of an earlier image made one of another type its own type back. While that update
     * is left failed, the resource is the former one again, and what was made in its place is deleted as any create
     * that a rollback left.
     *
     * @return those that a rollback skipped, for which nothing tells whether the ID is that of the former resource or
     *         of what the update made
     */
    private List<StackResource> recoverTypes(Stack stack, String region, Predicate<String> which) {
        List<StackResource> unknown = new ArrayList<>();
        Map<String, String> declared = declaredTypes(stack, region);
        for (StackResource resource : List.copyOf(stack.getResources().values())) {
            String logicalId = resource.getLogicalId();
            String type = ownType(stack, declared, resource);
            if (!which.test(logicalId) || type == null || type.equals(resource.getResourceType())
                    || resource.getPhysicalId() == null || isUndoneCreate(resource)) {
                continue;
            }
            StackResource former = beforeFailedUpdate(stack, resource);
            if (SKIPPED_RESOURCE_REASON.equals(former.getStatusReason()) && !type.equals(former.getResourceType())) {
                // It names the former resource, by the other type.
                resource.getAttributes().remove(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
                unknown.add(resource);
                continue;
            }
            LOG.warnv("{0} of stack {1} is of type {2} again, which an update had changed to {3}", logicalId,
                    stack.getStackName(), type, resource.getResourceType());
            if (former == resource || resource.getPhysicalId().equals(former.getPhysicalId())
                    && !resource.getAttributes().containsKey(CfnRollback.REPLACEMENT_CLEANUP_ATTR)) {
                resource.setResourceType(type);
                continue;
            }
            StackResource again = copyResource(former);
            again.setResourceType(type);
            stack.getResources().put(logicalId, again);
            JsonNode deployed = parsePreviousTemplate(stack, stack.getDeployedTemplateBody());
            if (deployed.path("Resources") instanceof ObjectNode resources) {
                StackUpdateSnapshot stable = beforeFailedUpdate(stack);
                resources.set(logicalId, resolvedDefinitions(parsePreviousTemplate(stack, stable.templateBody()),
                        stable.deployedParameters(), stack, region).path(logicalId));
                DeployedTemplate.forgetLeft(deployed, logicalId);
                stack.setDeployedTemplateBody(deployed.toString());
            }
            resource.getAttributes().remove(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
            String reason = "An update made it in place of the " + type + " " + former.getPhysicalId();
            // Some types keep the mark after their create, and then it can be that of the former resource.
            if ("true".equals(resource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR))
                    && !former.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR)) {
                leaveUndeleted(stack, resource, reason, region);
                stack.getUndeletedResources().add(resource);
            } else {
                leftInPlace(stack, resource, Optional.of(reason));
            }
        }
        return unknown;
    }

    /** Has an update make anew those that it would change or delete. The others stay {@code unknown}. */
    private void leaveUnknown(Stack stack, Collection<StackResource> unknown, String templateBody,
                              Map<String, String> params, String region) {
        if (unknown.isEmpty()) {
            return;
        }
        Set<String> changed = computeChangeSetChanges(updateTo(stack, templateBody, params), region, new HashMap<>())
                .stream().map(ResourceChange::logicalResourceId).collect(Collectors.toSet());
        unknown.removeIf(resource -> {
            boolean leaves = changed.contains(resource.getLogicalId()) || dispatcher.requiresUpdateRecovery(resource);
            if (leaves) {
                leaveUnknown(stack, resource);
            }
            return leaves;
        });
    }

    private void leaveUnknown(Stack stack, StackResource resource) {
        stack.getResources().remove(resource.getLogicalId());
        leftInPlace(stack, resource, Optional.of("A rollback skipped it after an update gave it another type, so "
                + "nothing tells which resource " + resource.getPhysicalId() + " is"));
    }

    /**
     * Whether {@code declared}, a request's {@code ResourceTypes}, names {@code type}: the type itself, or a name
     * ending in {@code ::*} for every type under it, as {@code AWS::*}, {@code AWS::EC2::*} and {@code Custom::*} do
     * in the User Guide's three-part naming.
     */
    static boolean declaresResourceType(List<String> declared, String type) {
        return declared.stream().anyMatch(name -> name.equals(type)
                || name.endsWith("::*") && type.startsWith(name.substring(0, name.length() - 1)));
    }

    /**
     * The ids of the resources an update adds or modifies. {@code comparedProperties} receives, for
     * the modified ones the diff compared, the {@code Properties} of the compared forms, previous
     * then current; see the change-set diff it comes from. {@code replacedIds} receives the modified
     * ones whose change says {@code Replacement: True}, as {@link ReplacementDecider} answers the update.
     */
    /** Adds to {@code changedResourceIds} what an update has to provision as {@code resource} is new or has changed. */
    private void addChangedDependents(StackResource resource, String priorId, Map<String, String> priorAttrs,
                                      List<String> sortedLogicalIds, JsonNode resources, Set<String> templateIds,
                                      Map<String, Boolean> conditions, CloudFormationTemplateEngine engine,
                                      Set<String> changedResourceIds) {
        String logicalId = resource.getLogicalId();
        boolean replaced = dispatcher.hasReplacementUpdate(resource)
                || (priorId != null && !priorId.equals(resource.getPhysicalId()));
        if (replaced) {
            for (String candidateId : sortedLogicalIds) {
                if (!changedResourceIds.contains(candidateId)) {
                    Set<String> deps = new LinkedHashSet<>();
                    collectDependencies(resources.path(candidateId).path("Properties"), templateIds, deps, conditions);
                    collectDependencies(resources.path(candidateId).path("Metadata"), templateIds, deps, conditions);
                    if (deps.contains(logicalId)) {
                        changedResourceIds.add(candidateId);
                    }
                }
            }
            return;
        }
        // In-place updates can still change attributes (e.g. LatestVersionNumber of LaunchTemplate)
        Map<String, String> newAttrs = resource.getAttributes();
        Set<String> changedAttrNames = new HashSet<>();
        if (newAttrs != null) {
            for (Map.Entry<String, String> entry : newAttrs.entrySet()) {
                if (!Objects.equals(entry.getValue(), priorAttrs.get(entry.getKey()))) {
                    changedAttrNames.add(entry.getKey());
                }
            }
        }
        for (String priorKey : priorAttrs.keySet()) {
            if (newAttrs == null || !newAttrs.containsKey(priorKey)) {
                changedAttrNames.add(priorKey);
            }
        }
        if (changedAttrNames.isEmpty()) {
            return;
        }
        for (String candidateId : sortedLogicalIds) {
            if (!changedResourceIds.contains(candidateId)
                    && (referencesAnyAttribute(resources.path(candidateId).path("Properties"), logicalId,
                            changedAttrNames, conditions, engine)
                    || referencesAnyAttribute(resources.path(candidateId).path("Metadata"), logicalId,
                            changedAttrNames, conditions, engine))) {
                changedResourceIds.add(candidateId);
            }
        }
    }

    private Set<String> changedResourceIds(Stack stack, String templateBody, Map<String, String> params,
                                           String region, Map<String, JsonNode[]> comparedProperties,
                                           Set<String> replacedIds) {
        Set<String> changedResourceIds = new LinkedHashSet<>();
        for (ResourceChange change : computeChangeSetChanges(updateTo(stack, templateBody, params), region,
                comparedProperties)) {
            if ("Add".equals(change.action()) || "Modify".equals(change.action())) {
                changedResourceIds.add(change.logicalResourceId());
                if (REPLACEMENT_TRUE.equals(change.replacement())) {
                    replacedIds.add(change.logicalResourceId());
                }
            }
        }
        return changedResourceIds;
    }

    private static ChangeSet updateTo(Stack stack, String templateBody, Map<String, String> params) {
        ChangeSet changeSet = new ChangeSet();
        changeSet.setStackName(stack.getStackName());
        changeSet.setStackId(stack.getStackId());
        changeSet.setChangeSetType("UPDATE");
        changeSet.setTemplateBody(templateBody);
        changeSet.setParameters(params);
        changeSet.setSettings(stack.getUpcomingSettings());
        return changeSet;
    }

    /**
     * Handles a resource that failed to provision.
     *
     * <p>On a <b>create</b>, deletes resources created by the failed execution unless rollback is disabled, and the
     * stack with them when {@code OnFailure} was DELETE. On an <b>update</b>, restores the prior resource, template,
     * output, and export state, or, with rollback disabled, only the resources that failed.
     */
    void rollbackFailedExecution(Stack stack, String region, boolean isCreate, StackResource failedResource,
                                 StackUpdateSnapshot previousState, Set<String> attemptedResourceIds) {
        rollbackFailedExecution(stack, region, isCreate, failedResource, previousState, attemptedResourceIds, null);
    }

    void rollbackFailedExecution(
            Stack stack,
            String region,
            boolean isCreate,
            StackResource failedResource,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds, RollbackDeployment deployment) {
        rollbackFailedExecution(stack, region, isCreate, List.of(failedResource), previousState,
                attemptedResourceIds, deployment);
    }

    /** As above, for every resource that failed, those a create cancelled included, the first the cause of the others. */
    private void rollbackFailedExecution(
            Stack stack,
            String region,
            boolean isCreate,
            List<StackResource> collected,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds, RollbackDeployment deployment) {
        List<StackResource> failedResources = inOrderOfTheirEvents(stack, collected);
        for (StackResource failed : failedResources) {
            LOG.warnv("Stack {0} resource {1} failed: {2}", stack.getStackName(),
                    failed.getLogicalId(), failed.getStatusReason());
        }
        rollbackFailedExecution(stack, region, isCreate,
                rollbackReason(stack, isCreate, failedResources),
                previousState,
                attemptedResourceIds, deployment);
    }

    /**
     * Fails a create or an update {@link CfnEarlyValidation} finds something wrong with, before anything is
     * provisioned: the stack is CREATE_FAILED with the count of findings, then rolls back with the reason that points
     * at it, as measured on AWS; an update likewise, UPDATE_FAILED. DescribeEvents gives the findings. An operation
     * that does not roll back, or a nested stack's, fails with the count as its reason, as a failure that is no one
     * resource's does.
     */
    private void failEarlyValidation(Stack stack, String region, boolean isCreate, List<ValidationFinding> findings,
                                     StackUpdateSnapshot previousState, Set<String> attemptedResourceIds) {
        LOG.infov("Stack {0} failed validation before provisioning: {1}", stack.getStackName(), findings);
        stack.getOperations().getLast().setFindings(findings);
        String failed = CfnEarlyValidation.failedReason(findings.size());
        if (stack.isDisableRollback() || stack.getParentId() != null) {
            rollbackFailedExecution(stack, region, isCreate, failed, previousState, attemptedResourceIds, null);
            return;
        }
        addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE,
                isCreate ? "CREATE_FAILED" : "UPDATE_FAILED", failed);
        rollbackFailedExecution(stack, region, isCreate, CfnEarlyValidation.ROLLBACK_REASON, previousState,
                attemptedResourceIds, null);
    }

    /**
     * As above, for a failure that is not one resource's: the reason is the stack's. A shutdown interrupts the
     * operation's thread, which would end each wait and file write of the rollback, so it runs without the interrupt.
     */
    private void rollbackFailedExecution(
            Stack stack,
            String region,
            boolean isCreate,
            String reason,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds, RollbackDeployment deployment) {
        boolean interrupted = Thread.interrupted();
        try {
            rollbackExecution(stack, region, isCreate, reason, previousState, attemptedResourceIds, deployment);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void rollbackExecution(
            Stack stack,
            String region,
            boolean isCreate,
            String reason,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds, RollbackDeployment deployment) {
        stack.setStatusReason(reason);

        if (isCreate && stack.isDisableRollback()) {
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    "AWS::CloudFormation::Stack", "CREATE_FAILED", reason);
            stack.setStatus("CREATE_FAILED");
            persistStack(stack);
            return;
        }

        if (!isCreate && stack.isDisableRollback()) {
            keepFailedUpdate(stack, region, previousState, attemptedResourceIds, reason, deployment);
            return;
        }

        if (isCreate && stack.getParentId() != null) {
            // CloudFormation reports a nested stack's failed create as CREATE_FAILED and its rollback
            // as the delete its parent's rollback gives it; the nested stack has no ROLLBACK_* status.
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "CREATE_FAILED", reason);
            stack.setStatus("CREATE_FAILED");
        } else if (isCreate && deletesFailedCreate(stack)) {
            deleteFailedCreate(stack, region, reason);
            return;
        } else if (isCreate && stack.isDeleteOnCreateFailure()) {
            addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, "CREATE_FAILED", reason);
            stack.setStatus("CREATE_FAILED");
        } else if (isCreate) {
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "ROLLBACK_IN_PROGRESS", reason);
            stack.setStatus("ROLLBACK_IN_PROGRESS");
            List<String> rollbackFailures = rollbackCreatedResources(stack, region);
            if (rollbackFailures.isEmpty()) {
                String completed = completedReason(stack);
                if (completed != null) {
                    stack.setStatusReason(completed);
                }
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "ROLLBACK_COMPLETE", completed);
                stack.setStatus("ROLLBACK_COMPLETE");
                LOG.infov("Stack {0} rolled back to a clean slate (ROLLBACK_COMPLETE)", stack.getStackName());
            } else {
                String rollbackReason = "The following resource(s) failed to roll back: ["
                        + String.join(", ", rollbackFailures) + "].";
                stack.setStatusReason(rollbackReason);
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "ROLLBACK_FAILED", rollbackReason);
                stack.setStatus("ROLLBACK_FAILED");
                LOG.errorv("Stack {0} rollback failed: {1}", stack.getStackName(), rollbackReason);
            }
        } else {
            if (previousState.tags() != null) {
                stack.replaceTags(previousState.tags());
            }
            rollbackFailedUpdate(
                    stack, region, previousState, attemptedResourceIds,
                    reason, deployment);
            return;
        }
        persistStack(stack);
    }

    /**
     * What {@code OnFailure} DELETE asks for: the stack goes with everything its create made, so nothing may store it
     * afterwards. A resource that cannot be deleted leaves it DELETE_FAILED, for DeleteStack to try again.
     */
    private void deleteFailedCreate(Stack stack, String region, String reason) {
        addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, "DELETE_IN_PROGRESS", reason);
        stack.setStatus("DELETE_IN_PROGRESS");
        persistStack(stack);
        deleteAsCreateRollback(stack, region);
    }

    /** Whether {@code OnFailure} DELETE deletes the stack: termination protection keeps it, in CREATE_FAILED. */
    private static boolean deletesFailedCreate(Stack stack) {
        return stack.isDeleteOnCreateFailure() && !stack.isEnableTerminationProtection();
    }

    private void deleteAsCreateRollback(Stack stack, String region) {
        try {
            deleteStackResources(stack, List.of(), region, ownerAccount(stack), true, true);
        } catch (RuntimeException e) {
            LOG.warnv("Stack {0} failed to create and could not be deleted: {1}", stack.getStackName(), e.getMessage());
        }
    }

    private static boolean isExpress(Stack stack) {
        return DeploymentConfig.EXPRESS.equals(stack.getDeploymentMode());
    }

    /** The reason an operation that ran in EXPRESS mode ends with; one in STANDARD mode ends with none. */
    private static String completedReason(Stack stack) {
        return isExpress(stack) ? "Stack operation completed using Express Mode. Resources may continue becoming "
                + "available in the background." : null;
    }

    /**
     * The failed resources in the order of their events. Two that fail at once can end in the other order than they
     * recorded their failure, and {@link #failureCause} reads the events.
     */
    static List<StackResource> inOrderOfTheirEvents(Stack stack, List<StackResource> failedResources) {
        Map<String, Integer> failedAt = new HashMap<>();
        List<StackEvent> events = stack.eventsSnapshot();
        for (int i = 0; i < events.size(); i++) {
            String status = events.get(i).getResourceStatus();
            if ("CREATE_FAILED".equals(status) || "UPDATE_FAILED".equals(status)) {
                failedAt.put(events.get(i).getLogicalResourceId(), i);
            }
        }
        return failedResources.stream()
                .sorted(Comparator.comparingInt(failed -> failedAt.getOrDefault(failed.getLogicalId(), events.size())))
                .toList();
    }

    /**
     * The stack's reason for rolling back: a summary naming the failed resources, whose own messages
     * stay on their own events. A resource an update adds failed to create, and only a create
     * says its rollback, or its delete, was requested, the default OnFailure counting as the request.
     */
    private static String rollbackReason(Stack stack, boolean isCreate, List<StackResource> failedResources) {
        String operation = isRollingBack(stack) ? "roll back"
                : "UPDATE_FAILED".equals(failedResources.getFirst().getStatus()) ? "update" : "create";
        String summary = "The following resource(s) failed to " + operation
                + (isExpress(stack) ? " via Express Mode" : "") + ": ["
                + failedResources.stream().map(StackResource::getLogicalId).collect(Collectors.joining(", ")) + "].";
        if (!isCreate || stack.getParentId() != null || stack.isDisableRollback()
                || stack.isDeleteOnCreateFailure() && !deletesFailedCreate(stack)) {
            return summary;
        }
        return summary + (stack.isDeleteOnCreateFailure() ? " Delete requested by user." : " Rollback requested by user.");
    }

    /**
     * The stack's reason, or, while that is still the summary its rollback or delete began with, the own message of the
     * resource that failed first, which is what a stack set instance reports as the cause, rather than one its failure
     * cancelled.
     */
    static String failureCause(Stack stack) {
        String reason = stack.getStatusReason();
        List<StackEvent> events = stack.eventsSnapshot();
        int rollbackStart = events.size() - 1;
        while (rollbackStart >= 0 && !isStackEvent(stack, events.get(rollbackStart), ROLLBACK_STARTS)) {
            if (isStackEvent(stack, events.get(rollbackStart), OPERATION_STARTS)) {
                return reason;
            }
            rollbackStart--;
        }
        if (rollbackStart < 0 || !Objects.equals(reason, events.get(rollbackStart).getResourceStatusReason())) {
            return reason;
        }
        StackEvent cause = null;
        for (int i = rollbackStart - 1; i >= 0 && !isOwnEvent(stack, events.get(i)); i--) {
            StackEvent event = events.get(i);
            if (("CREATE_FAILED".equals(event.getResourceStatus()) || "UPDATE_FAILED".equals(event.getResourceStatus()))
                    && (cause == null || !CREATION_CANCELLED.equals(event.getResourceStatusReason()))) {
                cause = event;
            }
        }
        return cause == null ? reason : cause.getResourceStatusReason();
    }

    private static boolean isStackEvent(Stack stack, StackEvent event, Set<String> statuses) {
        return isOwnEvent(stack, event) && statuses.contains(event.getResourceStatus());
    }

    /** The stack's own event: a resource may share the stack's name, but never its stack ID. */
    private static boolean isOwnEvent(Stack stack, StackEvent event) {
        return stack.getStackName().equals(event.getLogicalResourceId())
                && Objects.equals(stack.getStackId(), event.getPhysicalResourceId());
    }

    private List<UpdateCleanupFailure> finishCommittedResourceCleanup(Stack stack, String region,
                                                                      List<StackResource> removed) {
        // Dependents go before what they depend on, as when the stack is deleted: a displaced
        // listener has to go before the displaced target group it still forwards to, or that
        // delete fails ResourceInUse three times and leaves the group behind. The template's
        // order, not the map's: a resource a later update added sits after the resources that
        // depend on it, so reversing the map would delete it first.
        List<StackResource> resources = resourcesInCreationOrder(stack, region);
        putDependentsFirst(resources);
        resources.addAll(removed);
        return finishCommittedResourceCleanup(stack, resources, removed::contains);
    }

    /**
     * Walks {@code resources} in the order given, one attempt per resource in each round: a delete that
     * failed is retried only after every other resource has had its attempt, so a displaced target
     * group can go once the listener that forwarded to it is gone. {@code deleting} tells a resource
     * that leaves with its stack or its template from one whose update committed.
     */
    private List<UpdateCleanupFailure> finishCommittedResourceCleanup(Stack stack, List<StackResource> resources,
                                                                      Predicate<StackResource> deleting) {
        Map<StackResource, String> announced = new HashMap<>();
        Map<StackResource, UpdateCleanupFailure> failed = new HashMap<>();
        for (StackResource resource : resources) {
            dispatcher.releaseTakenOver(resource, stack);
            dispatcher.leaveRemade(resource).forEach((physicalId, reason) -> addEvent(stack, resource.getLogicalId(),
                    physicalId, resource.getResourceType(), "DELETE_SKIPPED", reason));
            String cleanupPhysicalId = dispatcher.updateCleanupPhysicalId(resource);
            if (cleanupPhysicalId != null) {
                announced.put(resource, cleanupPhysicalId);
                addEvent(
                        stack,
                        resource.getLogicalId(),
                        cleanupPhysicalId,
                        resource.getResourceType(),
                        "DELETE_IN_PROGRESS",
                        null);
            }
        }
        List<StackResource> pending = new ArrayList<>(resources);
        while (!pending.isEmpty()) {
            for (StackResource resource : List.copyOf(pending)) {
                if (!deleting.test(resource) && endNestedUpdate(resource, stack.getRegion(),
                        ownerAccount(stack), NestedUpdate::commit)) {
                    pending.remove(resource);
                    continue;
                }
                String cleanupPhysicalId = announced.get(resource);
                UpdateCleanupResult result = deleting.test(resource)
                        ? completeDeleteCleanup(stack, resource)
                        : completeUpdate(stack, resource);
                if (!result.applicable()) {
                    pending.remove(resource);
                    continue;
                }
                if (result.complete()) {
                    if (cleanupPhysicalId != null) {
                        addEvent(
                                stack,
                                resource.getLogicalId(),
                                cleanupPhysicalId,
                                resource.getResourceType(),
                                "DELETE_COMPLETE",
                                null);
                    }
                    if (deleting.test(resource)) {
                        dispatcher.clearDeleteCleanup(resource);
                    } else {
                        dispatcher.clearUpdate(resource);
                    }
                    pending.remove(resource);
                    continue;
                }
                if (result.attempts() < UpdateCleanupResult.MAX_ATTEMPTS) {
                    continue;
                }

                String reason = result.failureReason() != null
                        ? result.failureReason()
                        : "Resource deletion failed during update cleanup";
                failed.put(resource, new UpdateCleanupFailure(
                        resource.getLogicalId(), result.previousPhysicalId(), reason));
                addEvent(
                        stack,
                        resource.getLogicalId(),
                        result.previousPhysicalId(),
                        resource.getResourceType(),
                        "DELETE_FAILED",
                        reason);
                dispatcher.leaveOwedDelete(resource, reason);
                takeUndeleted(stack, resource);
                if (deleting.test(resource)) {
                    dispatcher.clearDeleteCleanup(resource);
                } else {
                    dispatcher.clearUpdate(resource);
                }
                pending.remove(resource);
            }
        }
        List<UpdateCleanupFailure> failures = new ArrayList<>();
        for (StackResource resource : resources) {
            UpdateCleanupFailure failure = failed.get(resource);
            if (failure != null) {
                failures.add(failure);
            }
        }
        return failures;
    }

    private UpdateCleanupResult completeDeleteCleanup(Stack stack, StackResource resource) {
        List<StackResource> peers = dispatcher.claimingPeers(resource, stack);
        return peers.isEmpty() ? dispatcher.completeDeleteCleanup(resource, stack.getRegion())
                : dispatcher.completeDeleteCleanup(resource, stack.getRegion(), peers);
    }

    private UpdateCleanupResult completeUpdate(Stack stack, StackResource resource) {
        List<StackResource> peers = dispatcher.claimingPeers(resource, stack);
        return peers.isEmpty() ? dispatcher.completeUpdate(resource, stack.getRegion())
                : dispatcher.completeUpdate(resource, stack.getRegion(), peers);
    }

    private void finishCommittedStackUpdate(
            Stack stack, List<UpdateCleanupFailure> cleanupFailures, String completionReason) {
        String statusReason = completionReason;
        if (!cleanupFailures.isEmpty()) {
            statusReason = "The following resource(s) could not be deleted during update cleanup: ["
                    + cleanupFailures.stream()
                            .map(failure -> failure.logicalId()
                                    + " (" + failure.physicalId() + ")")
                            .collect(java.util.stream.Collectors.joining(", "))
                    + "].";
        }
        String status = isRollingBack(stack) ? "UPDATE_ROLLBACK_COMPLETE" : "UPDATE_COMPLETE";
        if (!isRollingBack(stack)) {
            // Before the event, which already goes by them on AWS.
            stack.adoptUpcomingSettings();
            statusReason = statusReason == null ? completedReason(stack) : statusReason;
        }
        addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, status, statusReason);
        stack.setStatusReason(statusReason);
        stack.setStatus(status);
        persistStack(stack);
        LOG.infov("Stack {0} execution complete: {1}", stack.getStackName(), status);
    }

    private boolean hasReplacementUpdates(Stack stack) {
        return stack.resourcesSnapshot().values().stream()
                .anyMatch(dispatcher::hasReplacementUpdate);
    }

    private boolean hasRemovedOrConditionFalseResources(Stack stack, JsonNode resources, Map<String, Boolean> conditions) {
        if (!resources.isObject()) {
            return false;
        }
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            JsonNode resDef = resources.get(resource.getLogicalId());
            if (resDef == null) {
                return true;
            }
            String condition = JsonNodes.asText(resDef.path("Condition"), null);
            if (condition != null && !conditions.getOrDefault(condition, false)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Deletes the resource, or, as the rollback of its create ({@code undoesCreate}), puts back what that create took
     * over.
     */
    private void deleteResourcePhysically(Stack stack, StackResource resource, String region, String accountId,
                                          boolean undoesCreate) throws Exception {
        if (STACK_TYPE.equals(resource.getResourceType())) {
            Stack child = resolveStack(resource.getPhysicalId(), region, accountId);
            if (child == null) {
                return;
            }
            requireNoTerminationProtection(child);
            // A child in CREATE_FAILED is deleted as the rollback of its create, so what
            // RetainExceptOnCreate marks goes with it, as it does when a root rolls back, unless
            // the parent's OnFailure left the create as it was.
            boolean createRollback = "CREATE_FAILED".equals(child.getStatus())
                    && (undoesCreate || !keepsFailedCreates(stack, region, accountId));
            child.setRetainResources(List.of());
            child.setStatus("DELETE_IN_PROGRESS");
            addEvent(child, child.getStackName(), child.getStackId(),
                    STACK_TYPE, "DELETE_IN_PROGRESS", null);
            deleteStackResources(child, List.of(), region, accountId, createRollback, undoesCreate || createRollback);
        } else if ((!undoesCreate
                || !dispatcher.undoTakeover(resource, region, dispatcher.claimingPeers(resource, stack)))
                && !dispatcher.isDeclaredElsewhere(resource, region, stack)) {
            if (!undoesCreate && (ROUTE_TABLE_ASSOCIATION_TYPE.equals(resource.getResourceType())
                    || LAMBDA_RESOURCE_POLICY_TYPE.equals(resource.getResourceType())
                    && keepsFailedCreates(stack, region, accountId))) {
                // The delete of a create that was kept is no rollback, so the policy goes, as measured on AWS.
                CfnRollback.commitCreate(resource);
            }
            List<StackResource> peers = dispatcher.claimingPeers(resource, stack);
            if (peers.isEmpty()) {
                dispatcher.delete(resource, region);
            } else {
                dispatcher.delete(resource, region, peers);
            }
        }
    }

    /** Whether the stack, or one it is nested in, leaves what it failed to create as it is. */
    private boolean keepsFailedCreates(Stack stack, String region, String accountId) {
        Stack at = stack;
        while (at != null) {
            if (at.isDisableRollback() || at.isDeleteOnCreateFailure() && !deletesFailedCreate(at)) {
                return true;
            }
            at = at.getParentId() == null ? null : resolveStack(at.getParentId(), region, accountId);
        }
        return false;
    }

    /**
     * The body of ContinueUpdateRollback, on a stack already moved to UPDATE_ROLLBACK_IN_PROGRESS:
     * checks {@code resourcesToSkip}, reports each skipped resource UPDATE_COMPLETE, runs the
     * rollback walker again over the resources still owed a rollback, and finishes as the rollback
     * of the failed update does. A bad skip touches no resource: the stack returns to
     * UPDATE_ROLLBACK_FAILED with the reason, keeping what a later retry needs. A forced rollback
     * skips every UPDATE_FAILED resource of the stack instead, and says so when it completes. A nested
     * stack whose own rollback failed is continued in the same way, with the skips that name it.
     */
    void resumeUpdateRollback(Stack stack, List<String> resourcesToSkip, boolean forceRollback, String region) {
        String accountId = ownerAccount(stack);
        String partition = AwsRegions.partitionFor(region);
        ExecutionIdentity identity = stackOutputRoles.executionIdentity(stack.getRoleArn(), accountId,
                stack.getStackId(), partition, stackOutputRoles.captureCaller(accountId, partition));
        resumeUpdateRollback(stack, new Continuation(resourcesToSkip, forceRollback, identity), region);
    }

    /**
     * What a ContinueUpdateRollback asks for. {@code skips} has the logical IDs of the stack's own resources, and
     * {@code NestedStackName.LogicalId} for those of the stacks nested in it, at any depth.
     */
    private record Continuation(List<String> skips, boolean force, ExecutionIdentity identity) {

        List<String> ownSkips() {
            return skips.stream().filter(skip -> skip.indexOf('.') < 0).toList();
        }

        Continuation of(Stack nested) {
            String prefix = nested.getStackName() + ".";
            return new Continuation(skips.stream().filter(skip -> skip.indexOf('.') >= 0)
                    .map(skip -> skip.startsWith(prefix) ? skip.substring(prefix.length()) : skip).toList(),
                    force, identity);
        }
    }

    private void resumeUpdateRollback(Stack stack, Continuation continuation, String region) {
        boolean forceRollback = continuation.force();
        ExecutionIdentity identity = continuation.identity();
        try {
            List<StackResource> failed = stack.resourcesSnapshot().values().stream()
                    .filter(resource -> "UPDATE_FAILED".equals(resource.getStatus())).toList();
            List<String> skips = forceRollback
                    ? failed.stream()
                            .filter(resource -> !isNestedStackToContinue(resource, region, ownerAccount(stack)))
                            .map(StackResource::getLogicalId).toList()
                    : continuation.ownSkips();
            // The skips of the whole tree are checked with its root, before anything is done.
            String invalidSkip = stack.getParentId() == null || forceRollback
                    ? invalidSkipReason(stack, forceRollback ? skips : continuation.skips(), region) : null;
            if (invalidSkip != null) {
                // Reason and event before the status, which is the volatile publishing write.
                stack.setStatusReason(invalidSkip);
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "UPDATE_ROLLBACK_FAILED", invalidSkip);
                stack.setStatus("UPDATE_ROLLBACK_FAILED");
                persistStack(stack);
                LOG.warnv("Stack {0} update rollback not continued: {1}", stack.getStackName(), invalidSkip);
                return;
            }
            String completionReason = forceRollback && !failed.isEmpty() ? FORCED_ROLLBACK_COMPLETE_REASON : null;
            if (stack.getUpdateRollbackSnapshot() == null && stack.getLastStableState() != null) {
                skips.forEach(logicalId -> skipRollback(stack, logicalId));
                rollBackToStableState(stack, new RollbackSkips(Set.copyOf(skips), completionReason), identity, region);
                return;
            }
            StackUpdateSnapshot previousState = stack.getUpdateRollbackSnapshot();
            List<String> owedResourceIds = stack.getUpdateRollbackResourceIds();
            boolean hasStoredSnapshot = previousState != null && owedResourceIds != null;
            if (!hasStoredSnapshot) {
                // A stack stored before the snapshot was kept: every UPDATE_FAILED resource is owed a
                // rollback, and the template the stack holds now is the one it keeps.
                previousState = snapshotForUpdate(stack);
                owedResourceIds = new ArrayList<>();
                for (StackResource previous : previousState.resources().values()) {
                    if ("UPDATE_FAILED".equals(previous.getStatus())) {
                        owedResourceIds.add(previous.getLogicalId());
                        previous.setStatus("UPDATE_COMPLETE");
                        previous.setStatusReason(null);
                    }
                }
            }
            Set<String> owed = new LinkedHashSet<>(owedResourceIds);
            // A skipped resource stays with the stack as what it is, not as what an earlier image made in its place.
            recoverTypes(stack, region, skips::contains);
            for (String logicalId : skips) {
                skipRollback(stack, logicalId);
                owed.remove(logicalId);
            }
            // Recorded before and after the walker, so an unexpected failure never re-runs a skip or a done rollback.
            stack.setUpdateRollbackSnapshot(hasStoredSnapshot ? previousState : null);
            stack.setUpdateRollbackResourceIds(List.copyOf(owed));
            RollbackDeployment deployment = null;
            Function<StackResource, String> failureReason = CloudFormationService::unsupportedRollbackReason;
            try {
                // Older retries could save the failed deployment itself. A legacy snapshot must identify different
                // deployment inputs before it can supply previous properties, while explicit provenance takes priority.
                if (hasStoredSnapshot && canReplayRollbackSnapshot(stack, previousState)) {
                    if (previousState.storedByFailedUpdate() == null) {
                        previousState = previousState.storedByTheFailedUpdate();
                        stack.setUpdateRollbackSnapshot(previousState);
                        persistStack(stack);
                    }
                    PreviousDeployment previous = previousDeployment(stack, previousState, region, ownerAccount(stack), identity);
                    if (previous.engine() != null) {
                        JsonNode attempted = attemptedResources(stack, region);
                        deployment = new RollbackDeployment(previous, attempted, Map.of(),
                                attempted == null ? null : previous.engine(), true);
                    } else {
                        failureReason = replayFailureReason("Could not rebuild the previous deployment: "
                                + "the previous template or its conditions did not resolve");
                    }
                } else if (hasStoredSnapshot) {
                    LOG.infov("Stack {0} skips replay of previous properties because its snapshot lacks the failed update marker",
                            stack.getStackName());
                    failureReason = replayFailureReason("Previous properties were not replayed: "
                            + "the stored snapshot was not saved by the failed update");
                }
            } catch (Exception e) {
                LOG.errorv(e, "Could not build the previous deployment for stack {0}", stack.getStackName());
                String cause = reasonOf(e);
                failureReason = replayFailureReason("Could not rebuild the previous deployment: " + cause);
            }
            List<String> rollbackFailures = rollbackUpdatedResources(
                    stack, previousState.resources(), owed, region, deployment, failureReason, continuation);
            stack.setUpdateRollbackResourceIds(List.copyOf(rollbackFailures));
            finishUpdateRollback(stack, region, previousState, rollbackFailures, completionReason, false);
        } catch (Exception e) {
            // Nobody reads this worker's future: a stack left UPDATE_ROLLBACK_IN_PROGRESS here could
            // never be continued. The snapshot and the resources still owed a rollback are kept.
            LOG.errorv("Stack {0} update rollback could not continue: {1}",
                    stack.getStackName(), e.getMessage());
            stack.setStatusReason(e.getMessage());
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "UPDATE_ROLLBACK_FAILED", e.getMessage());
            stack.setStatus("UPDATE_ROLLBACK_FAILED");
            persistStack(stack);
        }
    }

    private void skipRollback(Stack stack, String logicalId) {
        StackResource resource = stack.getResources().get(logicalId);
        dispatcher.oweAsBefore(resource);
        CfnResolvedChanges.skip(resource);
        resource.setStatus("UPDATE_COMPLETE");
        resource.setStatusReason(SKIPPED_RESOURCE_REASON);
        addEvent(stack, logicalId, resource.getPhysicalId(), resource.getResourceType(),
                "UPDATE_COMPLETE", SKIPPED_RESOURCE_REASON);
    }

    /** The resources a rollback to the last stable state leaves as they are, and what the stack says of that. */
    private record RollbackSkips(Set<String> resourceIds, String completionReason) {

        static final RollbackSkips NONE = new RollbackSkips(Set.of(), null);
    }

    /**
     * Rolls a stack whose updates were left failed back to what it was before the first of them. It runs as an update
     * from the definitions deployed now to those of then, so a resource sees the values of the failed update as its old
     * ones, and what fails leaves the rest rolled back for ContinueUpdateRollback to go on from.
     */
    private void rollBackToStableState(Stack stack, RollbackSkips skips, ExecutionIdentity identity, String region) {
        StackUpdateSnapshot stable = stack.getLastStableState();
        executeTemplate(stack, stable.originalTemplateBody(), stable.templateBody(), stable.parameters(), stable.tags(),
                false, region, ownerAccount(stack), identity, null, List.of(), false, stack.isDisableRollback(), false,
                skips);
    }

    /**
     * The values {@code given} has with those of a parameter store. A rollback goes back to the values of then, not to
     * what the store has by now.
     */
    private Map<String, String> resolvedUpdateParameters(Stack stack, JsonNode template, Map<String, String> given,
                                                         StackSettings settings, String region) {
        StackUpdateSnapshot stable = isRollingBack(stack) ? stack.getLastStableState() : null;
        if (stable != null && !stable.resolvedParameters().isEmpty()) {
            return new LinkedHashMap<>(stable.resolvedParameters());
        }
        return withTopics(resolveSsmParameters(template, given, region),
                stable == null ? settings : stack.getSettings());
    }

    /** What the stack has once the change set ran. */
    private static StackSettings settingsWith(Stack stack, ChangeSet changeSet) {
        StackSettings given = changeSet.getSettings();
        return given == null ? stack.getSettings() : given.over(stack.getSettings());
    }

    /**
     * The values with the topics that {@code AWS::NotificationARNs} stands for. They count among the resolved
     * parameters, so that an update sees what a changed topic changes and a rollback has the former ones.
     */
    private static Map<String, String> withTopics(Map<String, String> resolved, StackSettings settings) {
        if (settings.notificationArns() == null || settings.notificationArns().isEmpty()) {
            return resolved;
        }
        Map<String, String> values = new HashMap<>(resolved);
        values.put(CloudFormationTemplateEngine.NOTIFICATION_ARNS, String.join(",", settings.notificationArns()));
        return values;
    }

    /**
     * What the {@code {{resolve:ssm:...}}} references had in the state a rollback goes back to, which it puts back also
     * where the parameter is gone or has another value by now. Empty for any other operation: a template that is new to
     * the stack needs the parameter.
     */
    private static Map<String, String> stableSsmReferenceValues(Stack stack) {
        StackUpdateSnapshot stable = isRollingBack(stack) ? stack.getLastStableState() : null;
        return stable == null || stable.ssmReferenceValues() == null ? Map.of() : stable.ssmReferenceValues();
    }

    /** The resources of the state a rollback goes back to, by logical ID. Empty for any other operation. */
    private static Map<String, String> stablePhysicalIds(Stack stack) {
        Map<String, String> ids = new HashMap<>();
        StackUpdateSnapshot stable = isRollingBack(stack) ? stack.getLastStableState() : null;
        if (stable != null) {
            collectResourceReferences(stable.resources(), ids, new HashMap<>());
        }
        return ids;
    }

    /** RollbackStack's {@code RetainExceptOnCreate}, for what was created since the last stable state. */
    private static void deleteCreatedResourcesToo(Stack stack) {
        Set<String> stable = stack.getLastStableState() == null ? Set.of()
                : stack.getLastStableState().resources().keySet();
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            if ("Retain".equals(resource.getDeletionPolicy()) && !stable.contains(resource.getLogicalId())) {
                resource.setDeletionPolicy("RetainExceptOnCreate");
            }
        }
    }

    /**
     * Why AWS would fail the rollback over {@code resourcesToSkip}, or {@code null} when every
     * skip is an UPDATE_FAILED resource of this stack, or, named {@code NestedStackName.ResourceLogicalID},
     * of a stack nested in it. The API reference allows the resource of a nested stack itself only
     * "in one of the following states: DELETE_IN_PROGRESS, DELETE_COMPLETE, or DELETE_FAILED"; any other
     * has its own rollback to continue.
     */
    private String invalidSkipReason(Stack stack, List<String> resourcesToSkip, String region) {
        Map<Stack, List<String>> skips = new LinkedHashMap<>();
        for (String skip : resourcesToSkip) {
            int dot = skip.indexOf('.');
            Stack holder = dot < 0 ? stack : nestedStackNamed(stack, skip.substring(0, dot), region);
            if (holder == null) {
                return SKIP_NESTED_STACK_MISSING.formatted(skip.substring(0, dot));
            }
            skips.computeIfAbsent(holder, holding -> new ArrayList<>()).add(skip.substring(dot + 1));
        }
        for (Map.Entry<Stack, List<String>> entry : skips.entrySet()) {
            Stack holder = entry.getKey();
            List<String> notInStack = new ArrayList<>();
            boolean notUpdateFailed = false;
            for (String logicalId : entry.getValue()) {
                StackResource resource = holder.getResources().get(logicalId);
                if (resource == null) {
                    notInStack.add(logicalId);
                } else if (!"UPDATE_FAILED".equals(resource.getStatus())) {
                    notUpdateFailed = true;
                } else if (isNestedStackToContinue(resource, region, ownerAccount(holder))) {
                    return SKIP_NESTED_STACK_KEPT.formatted(logicalId);
                }
            }
            if (!notInStack.isEmpty()) {
                return SKIP_NOT_IN_STACK.formatted(String.join(", ", notInStack), holder.getStackName());
            }
            if (notUpdateFailed) {
                return SKIP_NOT_UPDATE_FAILED;
            }
        }
        return null;
    }

    private Stack nestedStackNamed(Stack root, String name, String region) {
        for (StackResource resource : root.resourcesSnapshot().values()) {
            Stack nested = STACK_TYPE.equals(resource.getResourceType()) && resource.getPhysicalId() != null
                    ? resolveStack(resource.getPhysicalId(), region, ownerAccount(root)) : null;
            Stack named = nested == null || name.equals(nested.getStackName()) ? nested
                    : nestedStackNamed(nested, name, region);
            if (named != null) {
                return named;
            }
        }
        return null;
    }

    private boolean isNestedStackToContinue(StackResource resource, String region, String accountId) {
        if (!STACK_TYPE.equals(resource.getResourceType()) || resource.getPhysicalId() == null) {
            return false;
        }
        Stack nested = resolveStack(resource.getPhysicalId(), region, accountId);
        return nested != null && "UPDATE_ROLLBACK_FAILED".equals(nested.getStatus());
    }

    private void rollbackFailedUpdate(
            Stack stack,
            String region,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds,
            String failureReason, RollbackDeployment deployment) {
        // A retry asks for the values of resources that this rollback deletes.
        noteAttempted(stack, attemptedResources(stack, region));
        stack.setStatusReason(failureReason);
        addEvent(stack, stack.getStackName(), stack.getStackId(),
                STACK_TYPE, "UPDATE_ROLLBACK_IN_PROGRESS", failureReason);
        stack.setStatus("UPDATE_ROLLBACK_IN_PROGRESS");

        List<String> rollbackFailures = rollbackUpdatedResources(
                stack, previousState.resources(), attemptedResourceIds, region, deployment,
                CloudFormationService::unsupportedRollbackReason, null);
        finishUpdateRollback(stack, region, previousState, rollbackFailures, null, true);
    }

    /**
     * Ends an update rollback, the first one and every ContinueUpdateRollback retry alike: restores
     * the parameters, outputs and exports, and the template once every resource rolled back, then
     * settles the stack in UPDATE_ROLLBACK_COMPLETE, with {@code completionReason} as its reason, or
     * UPDATE_ROLLBACK_FAILED. The first rollback reports UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS on
     * the way, as CloudFormation was read to; a retry was not read. A rollback that fails keeps the snapshot and the resources still owed
     * a rollback on the stack for a retry.
     */
    private void finishUpdateRollback(
            Stack stack,
            String region,
            StackUpdateSnapshot previousState,
            List<String> rollbackFailures,
            String completionReason,
            boolean reportsCleanup) {
        List<String> owedResourceIds = List.copyOf(rollbackFailures);
        // Parameters are independent of resource-rollback outcome - always restore them to the last
        // successfully deployed values, even when resource rollback itself fails and the stack lands
        // in UPDATE_ROLLBACK_FAILED, so DescribeStacks and later change-set previews don't keep
        // serving the failed update's attempted values.
        stack.replaceParameters(previousState.parameters());
        stack.replaceResolvedParameters(previousState.resolvedParameters());
        // Older persisted snapshots have no tag state to restore. An explicit empty map still clears tags.
        if (previousState.tags() != null) {
            stack.replaceTags(previousState.tags());
        }
        if (rollbackFailures.isEmpty()) {
            stack.setTemplateBody(previousState.templateBody());
            // GetTemplate reads originalTemplateBody for TemplateStage=Original and templateBody
            // for TemplateStage=Processed: without restoring originalTemplateBody here too, a
            // rolled-back update would keep serving the failed attempt's submitted body under
            // Original even though every other piece of state (resources, parameters, outputs)
            // was restored.
            stack.setOriginalTemplateBody(previousState.originalTemplateBody());
        }
        try {
            restoreOutputAndExportState(stack, region, previousState);
        } catch (Exception e) {
            rollbackFailures.add("Outputs");
            LOG.errorv("Could not restore outputs and exports for stack {0}: {1}",
                    stack.getStackName(), e.getMessage());
        }
        if (rollbackFailures.isEmpty()) {
            if (reportsCleanup) {
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS", null);
                stack.setStatus("UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS");
            }
            // Reason and event before the status, which is the volatile publishing write.
            String settledReason = withEarlierLeft(stack, completionReason);
            stack.setStatusReason(settledReason);
            // The update before the undone one is still left failed, and only its retry or rollback settles that.
            String settled = stack.getDeployedTemplateBody() == null || keepsRemoved(stack)
                    ? "UPDATE_ROLLBACK_COMPLETE" : "UPDATE_FAILED";
            addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, settled, settledReason);
            // Kept until the last event stands: without them a rollback that fails here could not be continued.
            stack.setUpdateRollbackSnapshot(null);
            stack.setUpdateRollbackResourceIds(null);
            stack.setStatus(settled);
            LOG.infov("Stack {0} update rolled back ({1})", stack.getStackName(), settled);
        } else {
            String reason = "The following resource(s) failed to roll back: ["
                    + String.join(", ", rollbackFailures) + "].";
            if (reportsCleanup) {
                StackUpdateSnapshot noted = stack.getUpdateRollbackSnapshot();
                stack.setUpdateRollbackSnapshot(previousState.storedByTheFailedUpdate()
                        .withAttemptedResources(noted == null ? null : noted.attemptedResources()));
            }
            stack.setUpdateRollbackResourceIds(owedResourceIds);
            stack.setStatusReason(reason);
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "UPDATE_ROLLBACK_FAILED", reason);
            stack.setStatus("UPDATE_ROLLBACK_FAILED");
            LOG.errorv("Stack {0} update rollback failed: {1}", stack.getStackName(), reason);
        }
        persistStack(stack);
    }

    /**
     * Keeps what the update declares with the state its rollback goes back to. A resource whose rollback failed may
     * have what only the update gave it, and once the stack has its parameters from before the update, nothing else
     * tells what that is.
     */
    private static void noteAttempted(Stack stack, JsonNode definitions) {
        StackUpdateSnapshot snapshot = stack.getUpdateRollbackSnapshot();
        if (snapshot != null && definitions != null) {
            stack.setUpdateRollbackSnapshot(snapshot.withAttemptedResources(definitions.toString()));
        }
    }

    /** What {@link #noteAttempted} kept, with the values the stack's resources have now; null where it kept nothing. */
    private JsonNode attemptedResources(Stack stack, String region) {
        StackUpdateSnapshot snapshot = stack.getUpdateRollbackSnapshot();
        return snapshot == null || snapshot.attemptedResources() == null ? null
                : DeployedTemplate.withValues(objectMapper.readTree(snapshot.attemptedResources()),
                        resourceValues(stack, stack.resourcesSnapshot(), region));
    }

    /**
     * Ends an update that failed with {@code DisableRollback}, which "preserves the state of successful resources while
     * rolling back failed resources to their last known stable state. Failed resources will be in an UPDATE_FAILED
     * state" (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html). One the
     * update was to create has no such state, and stays CREATE_FAILED until the next operation deletes it.
     * {@link #rollBackToStableState} that fails ends the same way, in UPDATE_ROLLBACK_FAILED.
     */
    private void keepFailedUpdate(Stack stack, String region, StackUpdateSnapshot previousState,
                                  Set<String> attemptedResourceIds, String reason, RollbackDeployment deployment) {
        List<StackResource> updated = new ArrayList<>();
        // The failed ones that may have some of the update still, each with whether that is known.
        Map<String, Boolean> notUndone = new HashMap<>();
        for (StackResource resource : resourcesInCreationOrder(stack, region)) {
            StackResource previous = previousState.resources().get(resource.getLogicalId());
            if (previous == null || !attemptedResourceIds.contains(resource.getLogicalId())) {
                continue;
            }
            if ("UPDATE_FAILED".equals(resource.getStatus())) {
                boolean unknown = CfnRollback.RESTORED_AS_FAR_AS_KNOWN.equals(
                        resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
                if (!putFailedBack(stack, resource, previous, region, deployment)) {
                    notUndone.put(resource.getLogicalId(), true);
                } else if (unknown) {
                    notUndone.put(resource.getLogicalId(), false);
                }
            } else {
                updated.add(resource);
            }
        }
        keepUpdated(stack, updated);
        if (stack.getDeployedTemplateBody() == null) {
            stack.setLastStableState(previousState);
        } else if (keepsRemoved(stack)) {
            stack.setLastStableState(previousState.deployedFrom(stack.getDeployedTemplateBody()));
        }
        Set<String> reached = attemptedResourceIds.stream()
                .filter(id -> !isFailed(stack.getResources().get(id))).collect(Collectors.toSet());
        recordDeployed(stack, previousState, reached, notUndone, region);
        stack.setUpdateRollbackSnapshot(null);
        stack.setUpdateRollbackResourceIds(null);
        String settledReason = withEarlierLeft(stack, reason);
        stack.setStatusReason(settledReason);
        String status = isRollingBack(stack) ? "UPDATE_ROLLBACK_FAILED" : "UPDATE_FAILED";
        addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, status, settledReason);
        stack.setStatus(status);
        persistStack(stack);
    }

    /** Whether {@link #keepNestedUpdate} left a stack that is as its last update made it, with resources it removed. */
    private static boolean keepsRemoved(Stack stack) {
        return stack.getParentId() != null && stack.getDeployedTemplateBody() != null
                && stack.getLastStableState() == null;
    }

    private static boolean isFailed(StackResource resource) {
        return resource == null || "CREATE_FAILED".equals(resource.getStatus())
                || "UPDATE_FAILED".equals(resource.getStatus());
    }

    /** @return whether nothing of the update is known to be left with the resource */
    private boolean putFailedBack(Stack stack, StackResource resource, StackResource previous, String region,
                                  RollbackDeployment deployment) {
        String reason = resource.getStatusReason();
        String failure = resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
        try {
            if (failure == null && !putBack(stack, resource, previous, region, deployment, null)) {
                failure = unsupportedRollbackReason(resource);
            }
        } catch (RuntimeException e) {
            LOG.errorv("Could not roll back resource {0}: {1}", resource.getLogicalId(), e.getMessage());
            failure = reasonOf(e);
        }
        resource.setStatus("UPDATE_FAILED");
        resource.setStatusReason(failure == null ? reason : failure);
        if (failure != null) {
            addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(), resource.getResourceType(),
                    "UPDATE_FAILED", failure);
        }
        return failure == null;
    }

    /**
     * Has a resource whose work ended in an exception count as failed where nothing is undone, as the next update would
     * take it as done.
     */
    private void markBrokenOff(Stack stack, String logicalId, RuntimeException failure) {
        StackResource resource = stack.getResources().get(logicalId);
        if (resource == null || !stack.isDisableRollback()) {
            return;
        }
        resource.setStatus("CREATE_IN_PROGRESS".equals(resource.getStatus()) ? "CREATE_FAILED" : "UPDATE_FAILED");
        resource.setStatusReason(failure.getMessage());
        addEvent(stack, logicalId, resource.getPhysicalId(), resource.getResourceType(), resource.getStatus(),
                resource.getStatusReason());
    }

    /**
     * Keeps the {@link DeployedTemplate} of the stack after an update that got through the resources {@code reached}.
     * For what a dynamic reference in these resolved to there is no record, so they differ from any next update.
     * What it changed of a resource that is {@code notUndone} may be there still, so an update that gets through that
     * one writes all of it, and takes away what only the failed ones gave it. Where the undo is known to have failed,
     * the resource owes it, too.
     */
    private void recordDeployed(Stack stack, StackUpdateSnapshot previousState, Set<String> reached,
                                Map<String, Boolean> notUndone, String region) {
        JsonNode attempted = parsePreviousTemplate(stack, stack.getTemplateBody());
        JsonNode previous = parsePreviousTemplate(stack, deployedTemplateBody(stack, previousState.templateBody()));
        Map<String, Boolean> deployed = new LinkedHashMap<>();
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            if (!isUndoneCreate(resource)) {
                deployed.put(resource.getLogicalId(), reached.contains(resource.getLogicalId()));
            }
        }
        JsonNode updated = resolvedDefinitions(attempted, deployedParameters(stack), stack, region);
        ObjectNode template = DeployedTemplate.of(attempted, updated,
                resolvedDefinitions(previous, previousState.deployedParameters(), stack, region), deployed,
                resourceValues(stack, previousState.resources(), region),
                resourceValues(stack, stack.resourcesSnapshot(), region));
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            String logicalId = resource.getLogicalId();
            JsonNode left = DeployedTemplate.left(previous).path(logicalId);
            if (notUndone.containsKey(logicalId)) {
                JsonNode properties = updated.path(logicalId).path("Properties");
                left = DeployedTemplate.withLeft(left, CfnStackTags.merged(resource.getResourceType(),
                        properties.isMissingNode() ? objectMapper.createObjectNode() : properties,
                        CfnStackTags.attempted(resource), null));
                CfnStackTags.remember(stack.getResources().get(logicalId),
                        CfnStackTags.given(previousState.resources().get(logicalId)));
            }
            if (!left.isMissingNode() && !reached.contains(logicalId)) {
                DeployedTemplate.leave(template, logicalId, left);
                if (notUndone.getOrDefault(logicalId, false)) {
                    dispatcher.oweUndo(stack.getResources().get(logicalId));
                }
            }
        }
        stack.setDeployedTemplateBody(template.toString());
        Map<String, String> digests = stack.dynamicReferenceDigestsSnapshot();
        digests.keySet().removeIf(value -> reached.stream().anyMatch(logicalId ->
                updated.path(logicalId).toString().contains(StringNode.valueOf(value).toString())));
        stack.replaceDynamicReferenceDigests(digests);
        Map<String, String> plainParameters = stack.ssmReferenceValuesSnapshot();
        plainParameters.keySet().removeIf(reference -> reached.stream().anyMatch(logicalId ->
                updated.path(logicalId).toString().contains(reference)));
        stack.replaceSsmReferenceValues(plainParameters);
    }

    private JsonNode resolvedDefinitions(JsonNode template, Map<String, String> params, Stack stack, String region) {
        try {
            Map<String, Boolean> conditions = resolveConditions(template, params, stack, region, ownerAccount(stack));
            return ComparedTemplate.definitions(template, objectMapper,
                    staticValues(template, params, stack, region, conditions), conditions);
        } catch (RuntimeException e) {
            LOG.warnv("Stack {0} keeps the definitions of an update as written; they did not resolve: {1}",
                    stack.getStackName(), e.getMessage());
            return template.path("Resources");
        }
    }

    /** Resolves what a definition reads of other resources, and nothing else. */
    private CloudFormationTemplateEngine resourceValues(Stack stack, Map<String, StackResource> resources,
                                                        String region) {
        Map<String, String> physicalIds = new HashMap<>();
        Map<String, Map<String, String>> attributes = new HashMap<>();
        collectResourceReferences(resources, physicalIds, attributes);
        return new CloudFormationTemplateEngine(ownerAccount(stack), region, stack.getStackName(), stack.getStackId(),
                Map.of(), physicalIds, attributes, Map.of(), Map.of(), objectMapper, name -> null, null,
                null, Map.of(), resourceValueResolver(logicalId -> resources.get(logicalId).getResourceType()));
    }

    /**
     * Deletes what a failed create left: "Resources without a last known stable state will be deleted upon the next
     * stack operation" (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html).
     * So does what a rollback could not delete, which holds up no update when it stays again.
     */
    private void deleteFailedCreates(Stack stack, String region) {
        List<StackResource> failed = resourcesInCreationOrder(stack, region);
        failed.removeIf(resource -> !isUndoneCreate(resource));
        putDependentsFirst(failed);
        for (StackResource resource : failed) {
            if (deleteFailedCreate(stack, resource, region)) {
                stack.getResources().remove(resource.getLogicalId());
            }
        }
        deleteUndeleted(stack, stack.undeletedResourcesSnapshot(), region);
    }

    /** Tries once to delete what a rollback or a cleanup could not, where the stack has no place for that any more. */
    private List<UpdateCleanupFailure> deleteUndeleted(Stack stack, List<StackResource> undeleted, String region) {
        putDependentsFirst(undeleted);
        List<UpdateCleanupFailure> failures = new ArrayList<>();
        for (StackResource resource : undeleted) {
            if (deleteFailedCreate(stack, resource, region)) {
                stack.getUndeletedResources().remove(resource);
            } else {
                failures.add(new UpdateCleanupFailure(resource.getLogicalId(), resource.getPhysicalId(),
                        resource.getStatusReason()));
            }
        }
        return failures;
    }

    /** @return whether nothing of the resource is left, or its {@code DeletionPolicy} keeps that */
    private boolean deleteFailedCreate(Stack stack, StackResource resource, String region) {
        if (resource.getPhysicalId() == null || !isDeletableOnStackDelete(resource)
                || skipHeldResource(stack, resource)) {
            return true;
        }
        // Asked before a takeover is undone, too: the caller need not be the one whose create failed.
        Optional<String> refused = retainsResource(resource, true) ? Optional.empty()
                : dispatcher.deleteRefusal(resource, region);
        String failure = refused.isPresent() ? refused.get() : undoCreate(stack, resource, region);
        if (failure == null) {
            return true;
        }
        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(), resource.getResourceType(),
                "DELETE_FAILED", failure);
        // A rollback leaves behind what it may not delete, like that of an update that was not kept.
        if (!isRollingBack(stack) && !isUndeletedCreate(resource)) {
            throw new IllegalStateException(failure);
        }
        leaveUndeleted(stack, resource, failure, region);
        return false;
    }

    /** What commits the update of a nested stack, or keeps it beside a failed one, and what its rollback needs. */
    private record NestedUpdate(StackUpdateSnapshot previousState, Set<String> attemptedResourceIds,
                                RollbackDeployment deployment, Runnable commit, Runnable keep) {}

    record RollbackDeployment(PreviousDeployment previous, JsonNode attemptedResources, Map<String, JsonNode[]> comparedProperties,
                              CloudFormationTemplateEngine attemptedEngine, boolean retry) {}

    /**
     * Whether the rollback goes over a resource whose own update failed. One that takes its previous properties to be
     * put back is left as its provisioner left it where they cannot be written again: nothing says whether the failed
     * update changed it, and most fail before they do.
     */
    private boolean isLeftToRollback(StackResource previous, StackResource resource, RollbackDeployment deployment) {
        return dispatcher.retainsFailedUpdateState(resource) && (!dispatcher.owesReplay(resource)
                || canRestorePreviousProperties(previous, resource, deployment));
    }

    /**
     * Replay resolves the previous properties again, so anything read live at that point could target another
     * resource or restore a newer value than the one the update replaced: {@code Fn::GetStackOutput} and
     * {@code Fn::ImportValue} in the raw properties or in the Mappings entries a {@code Fn::FindInMap} of the
     * properties reads. A non-literal map name checks all of Mappings, a non-literal later key the level
     * reached so far, and a {@code Fn::FindInMap} inside the arguments or in the entry reached checks all of Mappings.
     * Also a dynamic reference anywhere in the properties once intrinsics are resolved (a parameter, mapping or
     * {@code Fn::Sub} can carry one) that has another value by now, or may have
     * ({@link CfnResolvedChanges#unlikeWritten}). Such a resource, or one whose properties no longer resolve, is
     * not replayed.
     * AWS forbids intrinsic functions in Mappings (CloudFormation User Guide, Mappings syntax). Floci resolves
     * them, so replaying a {@code Fn::FindInMap} against a mapping with an external lookup could read a new value.
     */
    private boolean canRestorePreviousProperties(StackResource previous, StackResource resource, RollbackDeployment deployment) {
        return replays(previous, resource, deployment) && whyNotReplayed(previous, resource, deployment) == null;
    }

    /** Whether the resource is one to be rolled back by its previous properties, if these can be written again. */
    private boolean replays(StackResource previous, StackResource resource, RollbackDeployment deployment) {
        if (deployment == null || deployment.previous().deployedEngine() == null) {
            return false;
        }
        boolean ownUpdateFailed = "UPDATE_FAILED".equals(resource.getStatus())
                && (deployment.retry() || dispatcher.retainsFailedUpdateState(resource));
        return ("UPDATE_COMPLETE".equals(resource.getStatus()) || ownUpdateFailed)
                && resource.getResourceType().equals(previous.getResourceType())
                && dispatcher.rollsBackByPreviousProperties(previous)
                && ProvisionContext.isUpdate(previous.getPhysicalId())
                && previous.getPhysicalId().equals(resource.getPhysicalId());
    }

    /** What keeps the previous properties from being written again, or null where nothing does. Names no value. */
    private static String whyNotReplayed(StackResource previous, StackResource resource,
                                         RollbackDeployment deployment) {
        JsonNode previousProperties = deployment.previous().resources().path(resource.getLogicalId()).path("Properties");
        if (CfnResolvedChanges.containsExternalLookup(previousProperties)
                || findInMapReadsExternalLookup(previousProperties, deployment.previous().mappings())) {
            return "its previous properties read an export or a stack output, which can have another value by now";
        }
        try {
            JsonNode written = previousProperties(previous, deployment);
            return written == null ? null
                    : CfnResolvedChanges.unlikeWritten(written, deployment.previous().deployedEngine(), previous,
                            SKIPPED_RESOURCE_REASON.equals(previous.getStatusReason()));
        } catch (RuntimeException e) {
            LOG.warnv("Could not resolve the previous properties of {0} for rollback: {1}",
                    resource.getLogicalId(), e.getMessage());
            return "its previous properties cannot be resolved now";
        }
    }

    /** The properties {@code previous} was last written with, the tags of its stack among them, or null for none. */
    private static JsonNode previousProperties(StackResource previous, RollbackDeployment deployment) {
        CloudFormationTemplateEngine engine = deployment.previous().deployedEngine();
        JsonNode props = engine.omitNoValue(
                deployment.previous().resources().path(previous.getLogicalId()).path("Properties"));
        return CfnStackTags.merged(previous.getResourceType(), props.isMissingNode() ? null : props,
                CfnStackTags.given(previous), engine);
    }

    private static boolean findInMapReadsExternalLookup(JsonNode properties, JsonNode mappings) {
        for (JsonNode args : properties.findValues("Fn::FindInMap")) {
            JsonNode scope = mappings;
            for (int i = 0; i < 3; i++) {
                JsonNode key = args.isArray() ? args.path(i) : null;
                if (key != null && key.isTextual() && !scope.path(key.asText()).isMissingNode()) {
                    scope = scope.path(key.asText());
                } else if (key != null && key.isTextual()) {
                    scope = null;
                    break;
                } else {
                    break;
                }
            }
            boolean chained = !args.findValues("Fn::FindInMap").isEmpty()
                    || (scope != null && !scope.findValues("Fn::FindInMap").isEmpty());
            if (chained ? CfnResolvedChanges.containsExternalLookup(mappings)
                    : scope != null && CfnResolvedChanges.containsExternalLookup(scope)) {
                return true;
            }
        }
        return false;
    }

    private Function<StackResource, String> replayFailureReason(String message) {
        return resource -> dispatcher.rollsBackByPreviousProperties(resource) ? message : unsupportedRollbackReason(resource);
    }

    /** @return null when the previous properties are written again, otherwise why not */
    private String restoreByPreviousProperties(Stack stack, StackResource resource, StackResource previous,
                                               RollbackDeployment deployment, String region) {
        AtomicReference<String> obstacle = new AtomicReference<>();
        deployment.previous().deployedEngine().readingOnce(() -> {
            obstacle.set(whyNotReplayed(previous, resource, deployment));
            if (obstacle.get() == null) {
                writePreviousProperties(stack, resource, previous, deployment, region);
            }
        });
        return obstacle.get();
    }

    private void writePreviousProperties(Stack stack, StackResource resource, StackResource previous,
                                         RollbackDeployment deployment, String region) {
        String id = resource.getLogicalId();
        String type = resource.getResourceType();
        PreviousDeployment prior = deployment.previous();
        CloudFormationTemplateEngine engine = prior.deployedEngine();
        JsonNode props = previousProperties(previous, deployment);
        JsonNode attempted = deployment.attemptedResources() == null ? null
                : deployment.attemptedEngine().omitNoValue(deployment.attemptedResources().path(id).path("Properties"));
        Map<String, String> stackTags = CfnStackTags.given(previous);
        Map<String, String> attemptedStackTags = CfnStackTags.attempted(resource);
        attempted = attempted == null ? null : CfnStackTags.merged(type, attempted.isMissingNode() ? null : attempted,
                attemptedStackTags, deployment.attemptedEngine());
        JsonNode[] compared = deployment.comparedProperties().get(id);
        PropertyChanges declared = PropertyChanges.between(type, true, attempted, props,
                compared == null ? null : compared[1], compared == null ? null : compared[0], false);
        // The rollback that failed may have put back some of the properties, so for a retry none is known to be right.
        PropertyChanges changes = deployment.retry() ? declared.withMoved(change -> true)
                : CfnStackTags.withMoved(CfnResolvedChanges.withResolvedMoves(declared, id, type,
                        deployment.attemptedEngine(), engine, resource), type, attemptedStackTags, stackTags);
        StackResource result = dispatcher.provisionPreviousProperties(previous, props,
                engine, region, ownerAccount(stack), stack.getStackName(),
                event -> addEvent(stack, id, event.getPhysicalResourceId(), type,
                        event.getResourceStatus(), event.getResourceStatusReason()),
                attempted, changes, stack.getDelegatedRoleBoundaryArn(), deployment.attemptedEngine());
        if ("CREATE_FAILED".equals(result.getStatus())) {
            throw new IllegalStateException(result.getStatusReason());
        }
        String priorId = previous.getPhysicalId();
        if (priorId != null && !priorId.equals(result.getPhysicalId())) {
            // The original is gone, and the provisioner created a new object under a new id that the
            // stack does not know. AWS fails the rollback here, so the new object goes again.
            IllegalStateException failure = new IllegalStateException("Could not roll back to " + priorId
                    + ": it no longer exists, and the replay created " + result.getPhysicalId() + " instead");
            try {
                dispatcher.delete(result, region);
            } catch (RuntimeException e) {
                failure.addSuppressed(e);
                ReplacementCleanup.recordOrphan(resource, result.getPhysicalId(), type, region);
            }
            throw failure;
        }
        resource.setAttributes(result.getAttributes());
    }

    private static String unsupportedRollbackReason(StackResource resource) {
        return "Rollback is not implemented for " + resource.getResourceType();
    }

    private List<String> rollbackUpdatedResources(
            Stack stack,
            Map<String, StackResource> previousResources,
            Set<String> attemptedResourceIds,
            String region, RollbackDeployment deployment, Function<StackResource, String> failureReason,
            Continuation continuation) {
        // The reverse of the order the update provisioned them in, which is also how the owed ids are
        // stored for a retry. Not the template's order: both branches of an Fn::If count there, so it
        // can differ. A resource the update added was provisioned before its dependents, so a load
        // balancer is moved back before the subnet the update moved it onto is deleted.
        List<String> walkOrder = new ArrayList<>(attemptedResourceIds);
        Collections.reverse(walkOrder);
        Set<String> failed = new HashSet<>();
        Map<String, String> undeleted = new LinkedHashMap<>();
        for (String attemptedId : walkOrder) {
            StackResource resource = stack.getResources().get(attemptedId);
            if (resource == null) {
                continue;
            }
            try {
                StackResource previous = previousResources.get(resource.getLogicalId());
                if (previous == null || isUndeletedCreate(previous)) {
                    boolean rollbackOwned = "true".equals(resource.getAttributes().get(
                            CfnRollback.ROLLBACK_OWNED_ATTR));
                    Leftover kept = null;
                    if (resource.getPhysicalId() != null || rollbackOwned) {
                        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                                resource.getResourceType(), "DELETE_IN_PROGRESS",
                                "Resource creation cancelled during update rollback");
                        kept = isDeletedAlready(resource) ? null : deleteAdded(stack, resource, region);
                    }
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), kept == null ? "DELETE_COMPLETE" : "DELETE_FAILED",
                            kept == null ? "Resource creation cancelled during update rollback" : kept.reason());
                    if (kept != null && kept.owed()) {
                        undeleted.put(attemptedId, kept.reason());
                        continue;
                    }
                    removeAdded(stack, attemptedId);
                    rolledBack(stack, attemptedId);
                } else if (resource.getAttributes().containsKey(
                        CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
                    failed.add(attemptedId);
                    leaveUpdateFailed(stack, resource, resource.getAttributes().remove(
                            CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
                } else if (putBack(stack, resource, previous, region, deployment, continuation)) {
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "UPDATE_COMPLETE",
                            "Resource update rolled back");
                    rolledBack(stack, attemptedId);
                } else if (resource.getStatus() != null
                        && resource.getStatus().startsWith("UPDATE_")) {
                    failed.add(attemptedId);
                    leaveUpdateFailed(stack, resource, failureReason.apply(resource));
                }
            } catch (Exception e) {
                failed.add(attemptedId);
                String reason = reasonOf(e);
                leaveUpdateFailed(stack, resource, reason);
                LOG.errorv("Could not roll back resource {0}: {1}", resource.getLogicalId(), reason);
            }
        }
        boolean othersAreBack = failed.isEmpty();
        undeleted.forEach((logicalId, reason) -> {
            StackResource resource = stack.getResources().get(logicalId);
            if (othersAreBack) {
                leaveUndeleted(stack, resource, reason, region);
                rolledBack(stack, logicalId);
            } else {
                // One that is not back can use it, so a continued rollback deletes it after that one.
                failed.add(logicalId);
                leaveUpdateFailed(stack, resource, reason);
            }
        });
        // In update order, as the ids are stored on the stack.
        List<String> failures = new ArrayList<>(attemptedResourceIds);
        failures.retainAll(failed);
        return failures;
    }

    /** Takes a new resource that is gone off the stack. What still is to be deleted has its logical ID again then. */
    private static void removeAdded(Stack stack, String logicalId) {
        stack.getResources().remove(logicalId);
        stack.undeletedResourcesSnapshot().stream().filter(left -> logicalId.equals(left.getLogicalId())).findFirst()
                .ifPresent(left -> {
                    stack.getResources().put(logicalId, left);
                    stack.getUndeletedResources().remove(left);
                });
    }

    /** What {@code failure} says, or what it is, as some services answer an error with its code alone. */
    private static String reasonOf(Exception failure) {
        String code = failure instanceof AwsException error ? error.getErrorCode() : null;
        return Objects.requireNonNullElse(failure.getMessage(),
                Objects.requireNonNullElse(code, failure.getClass().getSimpleName()));
    }

    private void leaveUpdateFailed(Stack stack, StackResource resource, String reason) {
        resource.setStatus("UPDATE_FAILED");
        resource.setStatusReason(reason);
        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(), resource.getResourceType(),
                "UPDATE_FAILED", reason);
    }

    /** Keeps a new resource that a rollback could not delete, for the next update or the delete of the stack to. */
    private void leaveUndeleted(Stack stack, StackResource resource, String reason, String region) {
        resource.setStatus("DELETE_FAILED");
        resource.setStatusReason(reason);
        resource.getAttributes().put(CfnRollback.UNDELETED_CREATE_ATTR, "true");
        dispatcher.recordIdentity(resource, region, ownerAccount(stack));
    }

    /** Whether the stack has the resource only to delete it. */
    private static boolean isUndoneCreate(StackResource resource) {
        return "CREATE_FAILED".equals(resource.getStatus()) || isUndeletedCreate(resource);
    }

    private static boolean isUndeletedCreate(StackResource resource) {
        return resource != null && "DELETE_FAILED".equals(resource.getStatus())
                && resource.getAttributes().containsKey(CfnRollback.UNDELETED_CREATE_ATTR);
    }

    /** Why a new resource stays, and whether the stack still owes its delete. */
    private record Leftover(String reason, boolean owed) {
    }

    /**
     * Deletes a resource that the failed update had added. CloudFormation deletes these in
     * UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS, with the stack already rolled back, so one that is not deleted
     * fails nothing. A custom resource is done with once its handler was told. What the create wrote over is not new,
     * so the rollback fails where that is not back.
     *
     * @return why the resource stays, or null when it is gone
     */
    private Leftover deleteAdded(Stack stack, StackResource resource, String region) throws Exception {
        String accountId = ownerAccount(stack);
        Optional<String> refused = dispatcher.deleteRefusal(resource, region);
        try {
            if (refused.isPresent()) {
                throw new AwsException("AccessDenied", refused.get(), 403);
            }
            deleteResourcePhysically(stack, resource, region, accountId, true);
            return null;
        } catch (RuntimeException failure) {
            if (resource.getPhysicalId() == null || tookOver(resource, region, accountId)) {
                throw failure;
            }
            return new Leftover(reasonOf(failure),
                    refused.isPresent() || !staysByItsHandler(resource, region, accountId));
        }
    }

    private static boolean isDeletedAlready(StackResource resource) {
        return "true".equals(resource.getAttributes().get(CfnRollback.ROLLBACK_DELETED_ATTR));
    }

    /** Whether handlers of custom resources, its own or those of stacks nested in it, are all that kept a resource. */
    private boolean staysByItsHandler(StackResource resource, String region, String accountId) {
        if (!STACK_TYPE.equals(resource.getResourceType())) {
            return dispatcher.isCustomResourceType(resource.getResourceType());
        }
        List<StackResource> kept = undeletedIn(resource, region, accountId);
        return !kept.isEmpty() && kept.stream().allMatch(each -> staysByItsHandler(each, region, accountId));
    }

    /** Whether the create of a resource, or one in a stack nested in it, wrote over something that is not back. */
    private boolean tookOver(StackResource resource, String region, String accountId) {
        return STACK_TYPE.equals(resource.getResourceType())
                ? undeletedIn(resource, region, accountId).stream().anyMatch(each -> tookOver(each, region, accountId))
                : dispatcher.tookOver(resource);
    }

    private List<StackResource> undeletedIn(StackResource nestedStack, String region, String accountId) {
        Stack child = resolveStack(nestedStack.getPhysicalId(), region, accountId);
        return child == null ? List.of() : child.resourcesSnapshot().values().stream()
                .filter(each -> "DELETE_FAILED".equals(each.getStatus())).toList();
    }

    /** Undoes what the update did to the resource, and answers false where nothing can. */
    private boolean putBack(Stack stack, StackResource resource, StackResource previous, String region,
                            RollbackDeployment deployment, Continuation continuation) {
        boolean restoredByPreviousProperties = false;
        boolean undoneEarlier = false;
        boolean undoesMove = dispatcher.undoesMove(resource);
        String restored = resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
        if (CfnRollback.WROTE_NOTHING.equals(restored)) {
            undoneEarlier = undoEarlier(stack, resource, previous, region, deployment);
        } else if (restored == null
                && !rollbackNestedStack(stack, resource, previous, region, continuation)
                && !rollbackUpdate(stack, resource, region, deployment)) {
            boolean replays = replays(previous, resource, deployment);
            String obstacle = replays
                    ? restoreByPreviousProperties(stack, resource, previous, deployment, region) : null;
            restoredByPreviousProperties = replays && obstacle == null;
            // A move leaves in the former place what was there: what the resource had, unless a rollback skipped it.
            if (!restoredByPreviousProperties
                    && !(undoesMove && !isLeft(previous) && dispatcher.holdsWhatItWrote(resource))) {
                if (obstacle != null) {
                    throw new IllegalStateException("Not rolled back: " + obstacle + ".");
                }
                return false;
            }
        }
        if (!undoneEarlier && SKIPPED_RESOURCE_REASON.equals(previous.getStatusReason())
                && (CfnRollback.WROTE_NOTHING.equals(restored)
                        || restored != null && !dispatcher.keepsUndo(resource))) {
            // Its type keeps no record of the update that was skipped, so all the stack can do is say what is left.
            resource.getAttributes().putIfAbsent(CfnRollback.EARLIER_UNDO_FAILURE_ATTR, onlyAnUpdateUndoes(resource));
        }
        if (restoredByPreviousProperties || undoneEarlier) {
            CfnStackTags.remember(resource, CfnStackTags.given(previous));
        } else {
            // What an earlier update left half done, as where a rollback skipped the resource, is so again.
            CfnHandlerAccess.keepAs(resource, previous);
            dispatcher.oweAsBefore(resource);
            CfnStackTags.restore(resource, previous);
        }
        boolean recoveredPendingUpdate = dispatcher.requiresUpdateRecovery(previous);
        resource.setStatus(recoveredPendingUpdate || restoredByPreviousProperties || undoneEarlier
                ? "UPDATE_COMPLETE" : previous.getStatus());
        resource.setStatusReason(recoveredPendingUpdate || undoneEarlier ? null : previous.getStatusReason());
        // An earlier image let an update give it another one.
        resource.setResourceType(previous.getResourceType());
        resource.setDeletionPolicy(previous.getDeletionPolicy());
        resource.setDeletionPolicyByDefault(previous.isDeletionPolicyByDefault());
        resource.setUpdateReplacePolicy(previous.getUpdateReplacePolicy());
        resource.setMetadata(previous.getMetadata());
        restoreTemplateUses(resource, previous);
        CfnResolvedChanges.restore(resource, previous);
        return true;
    }

    /**
     * Undoes what an earlier update left of a resource that the one rolled back did not write, as where a rollback
     * skipped the resource. Only who may undo that update has it done. For anyone else the resource stays as it was,
     * and the stack says so ({@link #withEarlierLeft}). What undoes an update stays with some resources after it is
     * done, so only one that {@code previous} was skipped by or still is to be undone from counts.
     *
     * @return whether an earlier update was undone, and none before that is still to be
     */
    private boolean undoEarlier(Stack stack, StackResource resource, StackResource previous, String region,
                                RollbackDeployment deployment) {
        if (!isLeft(previous) || !dispatcher.keepsUndo(resource)) {
            return false;
        }
        String failure = null;
        try {
            if (rollbackUpdate(stack, resource, region, deployment) && !dispatcher.requiresUpdateRecovery(resource)) {
                return true;
            }
            if (dispatcher.requiresUpdateRecovery(resource)) {
                failure = onlyAnUpdateUndoes(resource);
            }
        } catch (RuntimeException e) {
            failure = reasonOf(e);
        }
        if (failure != null) {
            LOG.warnv("The earlier update of {0} is not undone: {1}", resource.getLogicalId(), failure);
            resource.getAttributes().put(CfnRollback.EARLIER_UNDO_FAILURE_ATTR, failure);
        }
        return false;
    }

    /** Whether a rollback skipped the resource, or its last update is still to be undone. */
    private boolean isLeft(StackResource resource) {
        return SKIPPED_RESOURCE_REASON.equals(resource.getStatusReason()) || dispatcher.requiresUpdateRecovery(resource);
    }

    /** Whether nothing of the last update of the resource is to be undone any more. */
    private boolean isDone(StackResource resource) {
        return resource.getStatus() != null && resource.getStatus().endsWith("_COMPLETE") && !isLeft(resource);
    }

    private static String onlyAnUpdateUndoes(StackResource resource) {
        return "Only an update of " + resource.getLogicalId() + " can undo it.";
    }

    /** {@code reason}, with which resources are still as an earlier update left them, and why. */
    private static String withEarlierLeft(Stack stack, String reason) {
        Map<String, String> left = new LinkedHashMap<>();
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            String failure = resource.getAttributes().remove(CfnRollback.EARLIER_UNDO_FAILURE_ATTR);
            if (failure != null) {
                left.put(resource.getLogicalId(), failure);
            }
        }
        return left.isEmpty() ? reason : (reason == null ? "" : reason + " ")
                + "The following resource(s) are still as an earlier update left them: ["
                + String.join(", ", left.keySet()) + "]. " + String.join(" ", left.values());
    }

    /**
     * Undoes the failed update of a resource that was not undone, before the next one: only what that one recorded
     * says what the resource had, as also a setting given outside the stack.
     *
     * @return false where it recorded nothing, so that the next update takes away what its properties gave
     */
    private boolean finishUndo(Stack stack, StackResource resource, String region, RollbackDeployment deployment) {
        if (!rollbackUpdate(stack, resource, region, deployment)) {
            return false;
        }
        synchronized (stack) {
            JsonNode template = parsePreviousTemplate(stack, stack.getDeployedTemplateBody());
            DeployedTemplate.forgetLeft(template, resource.getLogicalId());
            stack.setDeployedTemplateBody(template.toString());
        }
        persistProgress(stack);
        return true;
    }

    private boolean rollbackUpdate(Stack stack, StackResource resource, String region, RollbackDeployment deployment) {
        Consumer<StackEvent> progress = event -> addEvent(stack, resource.getLogicalId(), event.getPhysicalResourceId(),
                resource.getResourceType(), event.getResourceStatus(), event.getResourceStatusReason());
        if (deployment != null && dispatcher.undoTakesPreviousProperties(resource)) {
            PreviousDeployment prior = deployment.previous();
            CloudFormationTemplateEngine engine = prior.deployedEngine();
            return dispatcher.rollbackUpdate(resource, progress,
                    engine.omitNoValue(prior.resources().path(resource.getLogicalId()).path("Properties")),
                    new ProvisionContext(engine, region, ownerAccount(stack), stack.getStackName(),
                            resource.getPhysicalId()));
        }
        List<StackResource> peers = dispatcher.claimingPeers(resource, stack);
        boolean undone = peers.isEmpty() ? dispatcher.rollbackUpdate(resource, region, progress)
                : dispatcher.rollbackUpdate(resource, region, progress, peers);
        takeUndeleted(stack, resource).ifPresent(replacement -> addEvent(stack, resource.getLogicalId(),
                replacement.getPhysicalId(), resource.getResourceType(), "DELETE_FAILED",
                replacement.getStatusReason()));
        return undone;
    }

    /** Takes over what the resource's provisioner made or replaced and could not delete. */
    private Optional<StackResource> takeUndeleted(Stack stack, StackResource resource) {
        Optional<StackResource> undeleted = UndeletedReplacement.take(resource);
        undeleted.ifPresent(left -> {
            leaveUndeleted(stack, left, left.getStatusReason(), stack.getRegion());
            stack.getUndeletedResources().add(left);
        });
        return undeleted;
    }

    /** Stores that the resource is owed no rollback any more, so one that a restart cuts off does not repeat it. */
    private void rolledBack(Stack stack, String logicalId) {
        List<String> owed = stack.getUpdateRollbackResourceIds();
        if (owed != null) {
            stack.setUpdateRollbackResourceIds(owed.stream().filter(id -> !id.equals(logicalId)).toList());
        }
        persistProgress(stack);
    }

    /**
     * Undoes what the update did to a nested stack: "rolling back the parent stack will attempt to roll back all the
     * child stacks as well"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/using-cfn-updating-stacks-continueupdaterollback.html).
     * With a {@code continuation} it goes on with the rollback that failed.
     *
     * @return false for another resource, and for a nested stack that has no record of what it was before
     */
    private boolean rollbackNestedStack(Stack parent, StackResource resource, StackResource previous, String region,
                                        Continuation continuation) {
        Stack nested = STACK_TYPE.equals(resource.getResourceType()) && resource.getPhysicalId() != null
                ? resolveStack(resource.getPhysicalId(), region, ownerAccount(parent)) : null;
        if (nested == null) {
            return false;
        }
        capRoles(nested, parent.getDelegatedRoleBoundaryArn(), null);
        NestedUpdate update = nestedUpdates.remove(nested.getStackId());
        if (update != null) {
            rollbackFailedUpdate(nested, region, update.previousState(), update.attemptedResourceIds(), null,
                    update.deployment());
        } else if (continuation != null && "UPDATE_ROLLBACK_FAILED".equals(nested.getStatus())) {
            addEvent(nested, nested.getStackName(), nested.getStackId(), STACK_TYPE,
                    "UPDATE_ROLLBACK_IN_PROGRESS", null);
            nested.setStatus("UPDATE_ROLLBACK_IN_PROGRESS");
            resumeUpdateRollback(nested, continuation.of(nested), region);
        }
        if ("UPDATE_ROLLBACK_FAILED".equals(nested.getStatus())) {
            throw new IllegalStateException(nestedRollbackFailure(nested));
        }
        if (!"UPDATE_ROLLBACK_COMPLETE".equals(nested.getStatus())) {
            return false;
        }
        resource.setAttributes(new HashMap<>(previous.getAttributes()));
        return true;
    }

    private static String nestedRollbackFailure(Stack nested) {
        return "Nested stack " + nested.getStackName() + " failed to roll back"
                + (nested.getStatusReason() == null ? "." : ": " + nested.getStatusReason());
    }

    private void restoreOutputAndExportState(
            Stack stack, String region, StackUpdateSnapshot previousState) {
        RuntimeException storageFailure = null;
        String accountId = ownerAccount(stack);
        Set<String> attemptedExports = stack.exportsSnapshot().keySet();
        stack.replaceOutputs(previousState.outputs());
        stack.replaceExports(previousState.exports());
        stack.replaceOutputExportNames(previousState.outputExportNames());
        if (previousState.importedExports() != null) {
            stack.setImportedExports(previousState.importedExports());
        }

        for (Map.Entry<String, String> entry : previousState.exports().entrySet()) {
            String logicalKey = exportKey(region, entry.getKey());
            String key = accountExportKey(accountId, logicalKey);
            exports.put(key, entry.getValue());
            try {
                exportBackend.putForAccount(accountId, logicalKey, entry.getValue());
            } catch (RuntimeException e) {
                storageFailure = appendFailure(storageFailure, e);
            }
        }
        // Last, so that the exports of before are never missing for a stack that imports them.
        for (String exportName : obsoleteExportNames(attemptedExports, previousState.exports().keySet())) {
            try {
                removeExport(accountId, region, exportName);
            } catch (RuntimeException e) {
                storageFailure = appendFailure(storageFailure, e);
            }
        }
        if (storageFailure != null) {
            throw storageFailure;
        }
    }

    private static RuntimeException appendFailure(
            RuntimeException existing, RuntimeException additional) {
        if (existing == null) {
            return additional;
        }
        existing.addSuppressed(additional);
        return existing;
    }

    /**
     * @param engine reads a parameter as it is now
     * @param left   what {@link DeployedTemplate#left} has of the resources
     */
    private record PreviousDeployment(JsonNode resources, CloudFormationTemplateEngine engine, JsonNode mappings,
                                      JsonNode left) {

        /** What an update changes from, and a rollback puts back: {@link CloudFormationTemplateEngine#deployed}. */
        CloudFormationTemplateEngine deployedEngine() {
            return engine == null || engine.deployed() == null ? engine : engine.deployed();
        }
    }

    private PreviousDeployment previousDeployment(Stack stack, StackUpdateSnapshot previousState,
                                                  String region, String accountId, ExecutionIdentity identity) {
        // The previous deployment: its template, parameters (as the change-set preview takes
        // them: raw ones for a stack persisted before resolvedParameters existed) and conditions.
        JsonNode template = parsePreviousTemplate(stack, deployedTemplateBody(stack, previousState.templateBody()));
        Map<String, String> params = previousState.deployedParameters();
        Map<String, Boolean> conditions = template.isMissingNode() ? null
                : previousConditions(stack, template, params, region, accountId);
        if (conditions == null) {
            return new PreviousDeployment(objectMapper.missingNode(), null, objectMapper.missingNode(),
                    objectMapper.missingNode());
        }
        Map<String, String> physicalIds = new LinkedHashMap<>();
        Map<String, Map<String, String>> attributes = new LinkedHashMap<>();
        collectResourceReferences(previousState.resources(), physicalIds, attributes);
        attributes.replaceAll((logicalId, resourceAttributes) -> new HashMap<>(resourceAttributes));
        Map<String, String> plainParameters = Objects.requireNonNullElse(previousState.ssmReferenceValues(), Map.of());
        CloudFormationTemplateEngine engine = deploymentEngine(stack, region, accountId, params, physicalIds, attributes,
                conditions, templateMappings(template), parameterTypes(template), template.path("Resources"), identity,
                false, value -> dynamicReferences.resolveDeployed(value, region, plainParameters));
        if (!plainParameters.isEmpty()) {
            engine.withDeployed(engine.resolving(plainParameters,
                    value -> dynamicReferences.resolveAsDeployed(value, region, false, plainParameters)));
        }
        return new PreviousDeployment(previousResources(template, conditions, engine), engine,
                template.path("Mappings"), DeployedTemplate.left(template));
    }

    private static void collectResourceReferences(Map<String, StackResource> resources, Map<String, String> physicalIds,
                                                  Map<String, Map<String, String>> attributes) {
        for (StackResource resource : resources.values()) {
            if (resource.getPhysicalId() != null) {
                physicalIds.put(resource.getLogicalId(), resource.getPhysicalId());
                attributes.put(resource.getLogicalId(), resource.getAttributes());
            }
        }
    }

    /**
     * The resources of the processed template an update replaces, so a provisioner can tell a
     * property the update removes from one the stack never declared. All of them, since an update
     * can provision a resource whose own definition did not change. Evaluated under the previous
     * deployment's conditions: a top-level property whose {@code Fn::If} chose {@code AWS::NoValue}
     * was never applied and is left out. Missing when there is no previous template, and when it no
     * longer parses: the update then proceeds as if nothing had been declared.
     */
    private JsonNode previousResources(JsonNode previousTemplate, Map<String, Boolean> conditions) {
        return previousResources(previousTemplate, conditions, null);
    }

    private JsonNode previousResources(JsonNode previousTemplate, Map<String, Boolean> conditions,
                                       CloudFormationTemplateEngine previousEngine) {
        if (previousTemplate.isMissingNode()) {
            return previousTemplate;
        }
        ObjectNode resources = objectMapper.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : previousTemplate.path("Resources").properties()) {
            JsonNode definition = entry.getValue();
            ObjectNode applied = resources.putObject(entry.getKey());
            applied.set("Type", definition.path("Type"));
            if (definition.path("Properties").isObject()) {
                applied.set("Properties", appliedProperties(definition.path("Properties"), conditions));
            }
            if (previousEngine != null && definition.has("UpdatePolicy")) {
                applied.set("UpdatePolicy",
                        previousEngine.resolveNodeOmittingNoValue(definition.get("UpdatePolicy")));
            }
        }
        return resources;
    }

    /** The previous template, or a missing node when the stack has none or it no longer parses. */
    private JsonNode parsePreviousTemplate(Stack stack, String body) {
        if (body == null) {
            return objectMapper.missingNode();
        }
        try {
            return parseTemplate(body);
        } catch (Exception e) {
            LOG.warnv("Previous template of stack {0} could not be evaluated ({1}); its updated resources see no prior properties",
                    stack.getStackName(), e.getMessage());
            return objectMapper.missingNode();
        }
    }

    /** The previous template's conditions under its own parameters; null when they do not evaluate. */
    private Map<String, Boolean> previousConditions(Stack stack, JsonNode previousTemplate,
                                                    Map<String, String> previousParams, String region,
                                                    String accountId) {
        try {
            return resolveConditions(previousTemplate, previousParams, stack, region, accountId);
        } catch (Exception e) {
            LOG.warnv("Conditions of the previous template of stack {0} could not be resolved ({1}); its updated "
                    + "resources see no prior properties", stack.getStackName(), e.getMessage());
            return null;
        }
    }

    static Map<String, JsonNode> templateMappings(JsonNode template) {
        Map<String, JsonNode> mappings = new HashMap<>();
        if (template != null) {
            template.path("Mappings").properties().iterator().forEachRemaining(e -> mappings.put(e.getKey(), e.getValue()));
        }
        return mappings;
    }

    private Function<String, String> exportResolver(String accountId, String region) {
        return name -> exports.get(accountExportKey(accountId, exportKey(region, name)));
    }

    /** An engine for one deployment's template: its parameters, conditions, mappings and resource types. */
    private CloudFormationTemplateEngine deploymentEngine(Stack stack, String region, String accountId,
                                                          Map<String, String> params, Map<String, String> ids,
                                                          Map<String, Map<String, String>> attributes,
                                                          Map<String, Boolean> conditions,
                                                          Map<String, JsonNode> mappings,
                                                          Map<String, String> parameterTypes, JsonNode resources,
                                                          ExecutionIdentity identity, boolean retainFailedResources) {
        return deploymentEngine(stack, region, accountId, params, ids, attributes, conditions, mappings, parameterTypes,
                resources, identity, retainFailedResources,
                value -> dynamicReferences.resolveDynamicReferences(value, region, false));
    }

    private CloudFormationTemplateEngine deploymentEngine(Stack stack, String region, String accountId,
                                                          Map<String, String> params, Map<String, String> ids,
                                                          Map<String, Map<String, String>> attributes,
                                                          Map<String, Boolean> conditions,
                                                          Map<String, JsonNode> mappings,
                                                          Map<String, String> parameterTypes, JsonNode resources,
                                                          ExecutionIdentity identity, boolean retainFailedResources,
                                                          UnaryOperator<String> dynamicReferenceValue) {
        return new CloudFormationTemplateEngine(
                accountId, region, stack.getStackName(),
                stack.getStackId(), params, ids, attributes, conditions, mappings, objectMapper,
                exportResolver(accountId, region),
                dynamicReferenceValue,
                (name, output, outputRegion, roleArn) ->
                        resolveStackOutput(accountId, name, output, outputRegion, roleArn, identity),
                parameterTypes,
                resourceValueResolver(resources), retainFailedResources).withTemplateResources(resources)
                .withUndeletedResources(stack::undeletedResourcesSnapshot);
    }

    /**
     * The top-level properties left after each one's {@code Fn::If} is decided, without those that
     * chose {@code AWS::NoValue}. Decided as the template engine decides it: a condition the
     * template does not define is false.
     */
    private ObjectNode appliedProperties(JsonNode properties, Map<String, Boolean> conditions) {
        ObjectNode applied = objectMapper.createObjectNode();
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            JsonNode value = decideIf(property.getValue(), conditions);
            boolean noValue = value.isObject() && value.size() == 1 && "AWS::NoValue".equals(JsonNodes.asText(value.path("Ref")));
            if (!noValue) {
                applied.set(property.getKey(), property.getValue());
            }
        }
        return applied;
    }

    /** The branch an {@code Fn::If} chose, following nested ones; any other value as it is. */
    private static JsonNode decideIf(JsonNode value, Map<String, Boolean> conditions) {
        while (value.isObject() && value.size() == 1 && value.path("Fn::If").isArray()
                && value.path("Fn::If").size() >= 3) {
            JsonNode branches = value.path("Fn::If");
            value = conditions.getOrDefault(JsonNodes.asText(branches.get(0)), false) ? branches.get(1) : branches.get(2);
        }
        return value;
    }

    private Map<String, StackResource> recoverUnchangedResourceAttributes(
            Stack stack, JsonNode definitions, Set<String> changedResourceIds,
            Map<String, Boolean> conditions, String region, String accountId) {
        Map<String, StackResource> recovered = new LinkedHashMap<>();
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            JsonNode definition = definitions.path(resource.getLogicalId());
            String condition = definition.path("Condition").asText(null);
            if (resource.getPhysicalId() == null || changedResourceIds.contains(resource.getLogicalId())
                    || !resource.getResourceType().equals(definition.path("Type").asText())
                    || condition != null && !conditions.getOrDefault(condition, false)) {
                continue;
            }
            StackResource copy = copyResource(resource);
            Map<String, String> attributes = dispatcher.recoverMissingAttributes(copy, region, accountId);
            if (!attributes.isEmpty()) {
                attributes.forEach(copy.getAttributes()::putIfAbsent);
                recovered.put(copy.getLogicalId(), copy);
            }
        }
        return recovered;
    }

    private void recoverResourceOwnership(Stack stack, String region, String accountId, boolean deleting,
                                          Set<String> retainedLogicalIds)
            throws CloudFormationTemplateParser.TemplateFormatException {
        Map<String, StackResource> previous = stack.resourcesSnapshot();
        List<StackResource> requiringRecovery = previous.values().stream()
                .filter(dispatcher::requiresOwnershipRecovery)
                .filter(resource -> !deleting || !retainsResource(resource, false))
                .filter(resource -> !retainedLogicalIds.contains(resource.getLogicalId()))
                .toList();
        if (requiringRecovery.isEmpty()) {
            return;
        }
        JsonNode template = parseTemplate(stack.getTemplateBody());
        Map<String, String> parameters = stack.resolvedParametersSnapshot().isEmpty()
                ? resolveDefaultParameters(template, stack.parametersSnapshot()) : stack.resolvedParametersSnapshot();
        if (stack.resolvedParametersSnapshot().isEmpty()
                && template.path("Parameters").properties().stream()
                    .anyMatch(entry -> entry.getValue().path("Type").asText().startsWith("AWS::SSM::Parameter::Value<"))) {
            throw new AwsException("ValidationError",
                    "Cannot recover previous ownership without the stored resolved SSM parameters", 400);
        }
        Map<String, Boolean> conditions = resolveConditions(template, parameters, stack, region, accountId);
        CloudFormationTemplateEngine engine = storedEngine(objectMapper, stack, template, parameters, conditions,
                region, accountId, name -> {
                    throw new AwsException("ValidationError",
                            "Cannot recover previous ownership from a live export: " + name, 400);
                });
        Map<String, StackResource> recovered = new LinkedHashMap<>();
        for (StackResource resource : requiringRecovery) {
            JsonNode definition = template.path("Resources").path(resource.getLogicalId());
            String condition = definition.path("Condition").asText(null);
            if (!resource.getResourceType().equals(definition.path("Type").asText())
                    || (condition != null && !conditions.getOrDefault(condition, false))) {
                throw new AwsException("ValidationError", "Cannot recover previous ownership for "
                        + resource.getLogicalId() + " from its stack definition", 400);
            }
            StackResource copy = copyResource(resource);
            dispatcher.recoverOwnership(copy, engine.omitNoValue(definition.path("Properties")),
                    new ProvisionContext(engine, region, accountId, stack.getStackName(), resource.getPhysicalId()));
            recovered.put(copy.getLogicalId(), copy);
        }
        // Resolve every required owner before publishing any recovered metadata or touching a child.
        recovered.forEach(stack.getResources()::put);
        try {
            persistStack(stack);
        } catch (RuntimeException failure) {
            recovered.keySet().forEach(id -> stack.getResources().put(id, previous.get(id)));
            throw failure;
        }
    }

    /** An engine that reads the template of a stored stack with what is stored of the stack, and {@code imports}. */
    static CloudFormationTemplateEngine storedEngine(ObjectMapper objectMapper, Stack stack, JsonNode template,
                                                     Map<String, String> parameters, Map<String, Boolean> conditions,
                                                     String region, String accountId,
                                                     Function<String, String> imports) {
        Map<String, String> physicalIds = new LinkedHashMap<>();
        Map<String, Map<String, String>> attributes = new LinkedHashMap<>();
        stack.resourcesSnapshot().forEach((id, resource) -> {
            if (resource.getPhysicalId() != null) {
                physicalIds.put(id, resource.getPhysicalId());
                attributes.put(id, new HashMap<>(resource.getAttributes()));
            }
        });
        Map<String, JsonNode> mappings = new LinkedHashMap<>();
        template.path("Mappings").properties().forEach(entry -> mappings.put(entry.getKey(), entry.getValue()));
        return new CloudFormationTemplateEngine(accountId, region, stack.getStackName(), stack.getStackId(), parameters,
                physicalIds, attributes, conditions, mappings, objectMapper, imports);
    }

    private static boolean canReplayRollbackSnapshot(Stack stack, StackUpdateSnapshot snapshot) {
        if (snapshot.storedByFailedUpdate() != null) {
            return Boolean.TRUE.equals(snapshot.storedByFailedUpdate());
        }
        // Before the provenance marker, a retry could persist a copy of the failed deployment. Its inputs match the
        // current stack, unlike identifiable previous template, parameter or stack tag inputs.
        Map<String, String> deployedParameters = stack.resolvedParametersSnapshot().isEmpty()
                ? stack.parametersSnapshot() : stack.resolvedParametersSnapshot();
        return !Objects.equals(snapshot.templateBody(), stack.getTemplateBody())
                || !Objects.equals(snapshot.deployedParameters(), deployedParameters)
                || snapshot.tags() != null && !Objects.equals(snapshot.tags(), stack.tagsSnapshot());
    }

    private StackUpdateSnapshot snapshotForUpdate(Stack stack) {
        return new StackUpdateSnapshot(
                stack.getTemplateBody(),
                stack.getOriginalTemplateBody(),
                stack.parametersSnapshot(),
                stack.resolvedParametersSnapshot(),
                stack.outputsSnapshot(),
                stack.exportsSnapshot(),
                stack.outputExportNamesSnapshot(),
                copyResources(stack.resourcesSnapshot()),
                stack.tagsSnapshot(),
                false,
                stack.getImportedExports(),
                null,
                stack.ssmReferenceValuesSnapshot());
    }

    private Map<String, StackResource> copyResources(
            Map<String, StackResource> resources) {
        Map<String, StackResource> copies = new LinkedHashMap<>();
        resources.forEach((logicalId, resource) ->
                copies.put(logicalId, copyResource(resource)));
        return copies;
    }

    /** The resource's {@code Metadata} as DescribeStackResource answers it. A dynamic reference in it stays as written. */
    private static String resolvedMetadata(JsonNode definition, CloudFormationTemplateEngine engine) {
        JsonNode metadata = engine.omitNoValue(definition.path("Metadata"));
        return metadata.isMissingNode() || metadata.isNull() ? null
                : engine.resolveNodeWithoutDynamicReferences(metadata).toString();
    }

    private StackResource copyResource(StackResource source) {
        StackResource copy = new StackResource();
        copy.setLogicalId(source.getLogicalId());
        copy.setPhysicalId(source.getPhysicalId());
        copy.setResourceType(source.getResourceType());
        copy.setStatus(source.getStatus());
        copy.setStatusReason(source.getStatusReason());
        copy.setDeletionPolicy(source.getDeletionPolicy());
        copy.setDeletionPolicyByDefault(source.isDeletionPolicyByDefault());
        copy.setUpdateReplacePolicy(source.getUpdateReplacePolicy());
        copy.setMetadata(source.getMetadata());
        copy.setTimestamp(source.getTimestamp());
        copy.setAttributes(new HashMap<>(source.getAttributes()));
        return copy;
    }

    private record UpdateCleanupFailure(
            String logicalId, String physicalId, String failureReason) {
    }

    /**
     * Turns the order of creation into the one to delete in: dependents before what they depend on. A delivery channel
     * stays behind the configuration recorder, as AWS Config keeps the last channel of a recorder that runs.
     */
    private static void putDependentsFirst(List<StackResource> resources) {
        Collections.reverse(resources);
        List<StackResource> channels = resources.stream()
                .filter(resource -> DELIVERY_CHANNEL_TYPE.equals(resource.getResourceType())).toList();
        for (int i = resources.size() - 1; i >= 0 && !channels.isEmpty(); i--) {
            if (CONFIGURATION_RECORDER_TYPE.equals(resources.get(i).getResourceType())) {
                resources.addAll(i + 1, channels);
                channels.forEach(resources::remove);
                return;
            }
        }
    }

    /** Deletes every resource created in this execution, in reverse order. */
    private List<String> rollbackCreatedResources(Stack stack, String region) {
        List<StackResource> resources = new ArrayList<>(stack.resourcesSnapshot().values());
        putDependentsFirst(resources);
        List<String> failedResources = new ArrayList<>();
        for (StackResource resource : resources) {
            // DELETE_FAILED is what a rollback that a restart cut off had left of the resource.
            boolean completed = "CREATE_COMPLETE".equals(resource.getStatus())
                    || "DELETE_FAILED".equals(resource.getStatus());
            boolean ownedFailedResource = "CREATE_FAILED".equals(resource.getStatus())
                    && "true".equals(resource.getAttributes().get(
                            CfnRollback.ROLLBACK_OWNED_ATTR));
            if ("CREATE_FAILED".equals(resource.getStatus()) && isDeletedAlready(resource)) {
                addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                        resource.getResourceType(), "DELETE_IN_PROGRESS", null);
                completeResourceDeletion(stack, resource);
                continue;
            }
            if (resource.getPhysicalId() == null || (!completed && !ownedFailedResource)) {
                continue;
            }
            String failure = undoCreate(stack, resource, region);
            if (failure != null) {
                failedResources.add(resource.getLogicalId());
                resource.setStatus("DELETE_FAILED");
                resource.setStatusReason(failure);
                dispatcher.recordIdentity(resource, region, ownerAccount(stack));
                addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                        resource.getResourceType(), "DELETE_FAILED", failure);
                LOG.warnv("Failed to roll back {0} ({1}) in stack {2}: {3}",
                        resource.getResourceType(), resource.getPhysicalId(),
                        stack.getStackName(), failure);
            }
        }
        return failedResources;
    }

    /** Deletes what the create of a resource made, unless its policy keeps that, and answers why it could not. */
    private String undoCreate(Stack stack, StackResource resource, String region) {
        if (skipRetainedResource(stack, resource, true)) {
            return null;
        }
        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                resource.getResourceType(), "DELETE_IN_PROGRESS", null);
        try {
            if (!skipReplacedResource(stack, resource, region, ownerAccount(stack))) {
                deleteResourcePhysically(stack, resource, region, ownerAccount(stack), true);
                completeResourceDeletion(stack, resource);
            }
            return null;
        } catch (Exception e) {
            if (isAlreadyDeleted(e)) {
                completeResourceDeletion(stack, resource);
                LOG.debugv("Resource {0} ({1}) was already deleted while rolling back stack {2}",
                        resource.getResourceType(), resource.getPhysicalId(), stack.getStackName());
                return null;
            }
            return reasonOf(e);
        }
    }

    /**
     * Removes resources that were provisioned by an earlier execution but whose resource-level
     * {@code Condition} is false in the current template, or that were removed from the template entirely.
     * Physical deletion honors the resource's retention policy ({@code Retain}, {@code RetainExceptOnCreate}).
     * A failed physical deletion leaves the resource in the underlying service and keeps it under stack management
     * as {@code DELETE_FAILED}, so a later {@code DeleteStack} or {@code UpdateStack} can retry the cleanup
     * instead of orphaning the backing resource.
     *
     * <p>Dependents go first, in the order {@link #resourcesInCreationOrder} gives rather than the map's:
     * a subnet an earlier update added sits after the load balancer it moved onto it, and the template
     * that named what a removed resource uses is gone. A failed delete is not reported here, since the
     * caller tries it again after the replacement cleanup.
     *
     * @return the resources whose physical deletion failed, for {@link #deleteRemovedResource} to try again
     */
    private List<StackResource> deleteRemovedOrConditionFalseResources(Stack stack, JsonNode resources,
                                                           Map<String, Boolean> conditions, String region) {
        if (!resources.isObject()) {
            return List.of();
        }

        List<StackResource> failed = new ArrayList<>();
        for (StackResource resource : removedOrConditionFalseResources(stack, resources, conditions, region)) {
            if (resource.getPhysicalId() == null || skipRetainedResource(stack, resource, undoesCreate(stack, resource))
                    || skipTakenOverResource(stack, resource)) {
                stack.getResources().remove(resource.getLogicalId());
                continue;
            }

            addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                    resource.getResourceType(), "DELETE_IN_PROGRESS", null);
            if (deleteRemovedResource(stack, resource, region, false) != null) {
                failed.add(resource);
            }
        }

        return failed;
    }

    /** The resources the template no longer names or whose condition is now false, dependents first. */
    private List<StackResource> removedOrConditionFalseResources(Stack stack, JsonNode resources,
                                                                 Map<String, Boolean> conditions, String region) {
        if (!resources.isObject()) {
            return new ArrayList<>();
        }
        List<StackResource> ordered = resourcesInCreationOrder(stack, region);
        putDependentsFirst(ordered);
        ordered.removeIf(resource -> {
            JsonNode resDef = resources.get(resource.getLogicalId());
            if (resDef == null) {
                return false;
            }
            String condition = JsonNodes.asText(resDef.path("Condition"), null);
            return condition == null || conditions.getOrDefault(condition, false);
        });
        return ordered;
    }

    /**
     * Deletes one removed or condition-disabled resource, and reports a failure only on the last
     * attempt.
     *
     * @return the failure, or null once the resource is deleted
     */
    private UpdateCleanupFailure deleteRemovedResource(Stack stack, StackResource resource, String region,
                                                       boolean lastAttempt) {
        try {
            if (skipReplacedResource(stack, resource, region, ownerAccount(stack))) {
                stack.getResources().remove(resource.getLogicalId());
                return null;
            }
            boolean undoesCreate = undoesCreate(stack, resource);
            if (undoesCreate) {
                dispatcher.requireDelete(resource, region);
            }
            if (!undoesCreate
                    || !dispatcher.putBackStableState(resource, region, dispatcher.claimingPeers(resource, stack))) {
                deleteResourcePhysically(stack, resource, region, ownerAccount(stack), undoesCreate);
            }
            addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                    resource.getResourceType(), "DELETE_COMPLETE", null);
            stack.getResources().remove(resource.getLogicalId());
            return null;
        } catch (Exception e) {
            String reason = e.getMessage() != null
                    ? e.getMessage()
                    : "Resource deletion failed during update cleanup";
            UpdateCleanupFailure failure = new UpdateCleanupFailure(
                    resource.getLogicalId(), resource.getPhysicalId(), reason);
            if (!lastAttempt) {
                return failure;
            }
            // Keep the resource under stack management as DELETE_FAILED. Removing it here would
            // drop it from DescribeStackResources while the backing resource still exists,
            // orphaning it and preventing a later DeleteStack/UpdateStack from retrying cleanup.
            resource.setStatus("DELETE_FAILED");
            resource.setStatusReason(reason);
            dispatcher.recordIdentity(resource, region, ownerAccount(stack));
            addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                    resource.getResourceType(), "DELETE_FAILED", reason);
            LOG.warnv("Failed to delete removed or condition-disabled {0} ({1}) in stack {2}: {3}",
                    resource.getResourceType(), resource.getPhysicalId(),
                    stack.getStackName(), reason);
            return failure;
        }
    }

    /**
     * The stack's resources in the order the current template creates them, for a delete, an update
     * cleanup or an update rollback that walks them backwards. The resource map keeps insertion
     * order, and a resource added by a later update sits after the resources that depend on it, so
     * reversing the map would delete it first: a certificate still used by a user pool domain, for
     * one. Resources the template no longer names, left behind by a failed cleanup or skipped by
     * ContinueUpdateRollback, are deleted as late as possible, after anything that might still use
     * them, but before any held resource they use: one whose physical id their record names, such
     * as a subnet's {@code VpcId}, one whose id theirs extends, or for a type that takes its
     * parent's id, the parent (see {@link #leftoverPosition}). With their template entry gone, that
     * is the only record of what they depend on, so a leftover that uses nothing held is still
     * deleted last.
     * Conditions are ignored, both on resources and in {@code Fn::If}: a resource depends on what
     * every branch names. The conditions read now need not be the ones a held resource was
     * provisioned under, since a failed rollback restores the parameters but can leave a resource
     * on the branch the failed update chose. When counting every branch closes a cycle, the walk
     * starts from the branches chosen now, evaluated with the SSM-resolved parameter values when
     * there are any, and adds each other-branch dependency that closes no cycle. Insertion order
     * is the fallback when the template cannot be read.
     */
    private List<StackResource> resourcesInCreationOrder(Stack stack, String region) {
        List<StackResource> ordered = new ArrayList<>(stack.resourcesSnapshot().values());
        try {
            JsonNode template = parseTemplate(stack.getTemplateBody());
            JsonNode resources = template.path("Resources");
            if (!resources.isObject()) {
                return ordered;
            }
            List<String> creationOrder = cleanupOrder(stack, template, region).sorted();
            Map<String, Integer> rank = new HashMap<>();
            for (int i = 0; i < creationOrder.size(); i++) {
                rank.put(creationOrder.get(i), i);
            }
            Map<String, List<StackResource>> holdersByPhysicalId = new HashMap<>();
            Map<String, StackResource> held = new HashMap<>();
            int leftovers = 0;
            for (StackResource resource : ordered) {
                if (!rank.containsKey(resource.getLogicalId())) {
                    leftovers++;
                }
                if (resource.getPhysicalId() != null) {
                    holdersByPhysicalId.computeIfAbsent(resource.getPhysicalId(), id -> new ArrayList<>())
                            .add(resource);
                }
                held.put(resource.getLogicalId(), resource);
            }
            double step = 1.0 / (leftovers + 1);
            Map<String, Double> position = new HashMap<>();
            Map<String, LeftoverReferences> read = new HashMap<>();
            Function<StackResource, LeftoverReferences> references = resource -> read.computeIfAbsent(
                    resource.getLogicalId(), id -> leftoverReferences(resource, held));
            for (StackResource resource : ordered) {
                position.put(resource.getLogicalId(),
                        leftoverPosition(resource, rank, holdersByPhysicalId, step, position, new HashSet<>(),
                                references));
            }
            ordered.sort(Comparator.comparingDouble(r -> position.get(r.getLogicalId())));
        } catch (Exception e) {
            LOG.debugv("Walking stack {0} in insertion order, its template could not be ordered: {1}",
                    stack.getStackName(), e.getMessage());
        }
        return ordered;
    }

    /** Reads dependencies before the new template replaces the definitions needed to order cleanup. */
    private Map<String, Set<String>> removedResourceDependencies(Stack stack, JsonNode newResources, String region) {
        Set<String> held = stack.resourcesSnapshot().keySet();
        Set<String> removed = new LinkedHashSet<>(held);
        removed.removeIf(newResources::has);
        if (removed.isEmpty()) {
            return Map.of();
        }
        JsonNode priorTemplate = parsePreviousTemplate(stack, deployedTemplateBody(stack, stack.getTemplateBody()));
        removed.retainAll(priorTemplate.path("Resources").propertyNames());
        if (removed.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> dependencies = cleanupOrder(stack, priorTemplate, region).dependencies();
        Map<String, Set<String>> uses = new LinkedHashMap<>();
        for (String id : removed) {
            Set<String> targets = new LinkedHashSet<>(dependencies.get(id));
            targets.retainAll(held);
            if (!targets.isEmpty()) {
                uses.put(id, targets);
            }
        }
        return uses;
    }

    private CreationOrder cleanupOrder(Stack stack, JsonNode template, String region) {
        ObjectNode unconditional = (ObjectNode) template.path("Resources").deepCopy();
        for (JsonNode resource : unconditional) {
            if (resource instanceof ObjectNode definition) {
                definition.remove("Condition");
            }
        }
        JsonNode everyBranch = everyIfBranch(unconditional);
        CreationOrder order = creationOrder(everyBranch, Map.of());
        if (order.circular().isEmpty()) {
            return order;
        }
        return cleanupOrderDespiteCycles(order, stack, template, unconditional, everyBranch, region);
    }

    /**
     * A saved stack may contain a metadata cycle, or two mutually exclusive branches may depend
     * on each other. Preserve the chosen property and explicit dependencies first, then accept
     * chosen metadata reads and finally other-branch reads wherever they do not close a cycle.
     */
    private CreationOrder cleanupOrderDespiteCycles(CreationOrder everyBranch, Stack stack, JsonNode template,
                                                   JsonNode unconditional, JsonNode everyBranchResources,
                                                   String region) {
        JsonNode chosenResources = unconditional;
        Map<String, Boolean> conditions;
        try {
            Map<String, String> resolvedParameters = stack.resolvedParametersSnapshot();
            conditions = resolveConditions(template,
                    resolvedParameters.isEmpty() ? stack.parametersSnapshot() : resolvedParameters,
                    stack, region, regionResolver.getAccountId());
        } catch (RuntimeException e) {
            LOG.debugv("Ordering stack {0} by every Fn::If branch, its conditions could not be read: {1}",
                    stack.getStackName(), e.getMessage());
            chosenResources = everyBranchResources;
            conditions = Map.of();
        }

        Set<String> ids = new LinkedHashSet<>(unconditional.propertyNames());
        Map<String, Set<String>> dependencies = new HashMap<>();
        for (String id : ids) {
            Set<String> chosen = collectNeededDependencies(chosenResources.get(id), ids, conditions);
            chosen.retainAll(ids);
            dependencies.put(id, chosen);
        }
        for (String id : ids) {
            Set<String> metadata = new LinkedHashSet<>();
            collectDependencies(chosenResources.get(id).path("Metadata"), ids, metadata, conditions);
            addAcyclicDependencies(dependencies, id, metadata);
        }
        for (String id : ids) {
            addAcyclicDependencies(dependencies, id, everyBranch.dependencies().get(id));
        }
        return orderByDependencies(unconditional, ids, dependencies);
    }

    private static void addAcyclicDependencies(Map<String, Set<String>> dependencies, String id,
                                              Set<String> candidates) {
        Set<String> existing = dependencies.get(id);
        for (String candidate : candidates) {
            if (dependencies.containsKey(candidate) && !existing.contains(candidate)
                    && !dependsOn(dependencies, candidate, id)) {
                existing.add(candidate);
            }
        }
    }

    /** Whether {@code from} depends on {@code to}, directly or through other resources. */
    private static boolean dependsOn(Map<String, Set<String>> dependencies, String from, String to) {
        Deque<String> pending = new ArrayDeque<>(List.of(from));
        Set<String> seen = new HashSet<>();
        while (!pending.isEmpty()) {
            String current = pending.pop();
            if (current.equals(to)) {
                return true;
            }
            if (seen.add(current)) {
                pending.addAll(dependencies.getOrDefault(current, Set.of()));
            }
        }
        return false;
    }

    /**
     * A copy of a template value with each {@code Fn::If} replaced by a list of both its branches,
     * so the dependencies collected from it are what either branch names.
     */
    private static JsonNode everyIfBranch(JsonNode node) {
        return replacingIfs(node, fnIf -> {
            ArrayNode branches = JsonNodeFactory.instance.arrayNode();
            branches.add(everyIfBranch(fnIf.get(1)));
            branches.add(everyIfBranch(fnIf.get(2)));
            return branches;
        });
    }

    /**
     * A copy of a template value with each {@code Fn::If} replaced by an empty list, so the
     * dependencies collected from it are those it names whatever the conditions hold.
     */
    private static JsonNode withoutIfBranches(JsonNode node) {
        return replacingIfs(node, fnIf -> JsonNodeFactory.instance.arrayNode());
    }

    /**
     * A copy of a template value with each {@code Fn::If} replaced by what {@code replacement}
     * makes of its operands: the condition name and the two branches.
     */
    private static JsonNode replacingIfs(JsonNode node, Function<JsonNode, JsonNode> replacement) {
        if (node.isObject()) {
            JsonNode fnIf = node.path("Fn::If");
            if (fnIf.isArray() && fnIf.size() == 3) {
                return replacement.apply(fnIf);
            }
            ObjectNode copy = JsonNodeFactory.instance.objectNode();
            node.properties().forEach(e -> copy.set(e.getKey(), replacingIfs(e.getValue(), replacement)));
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> copy.add(replacingIfs(item, replacement)));
            return copy;
        }
        return node;
    }

    /**
     * A resource's place in {@link #resourcesInCreationOrder}: its template rank, or for a leftover
     * one step after the latest held resource it uses, leftovers included, or else -1. A chain of
     * leftovers stays below the next template rank, and a cycle among them is cut where it closes.
     * A leftover uses what its definition named, and a held resource whose physical id one of its
     * values names (both per {@link #leftoverReferences}), unless that resource's id extends the
     * leftover's. A value equal to the leftover's own id names the leftover itself, so it does not
     * make the leftover use a dependent that takes the same id, such as its bucket policy. It still
     * names any other resource that shares the id, such as the event bus of a rule with the bus's
     * name. A leftover also uses the resource whose id its own extends, {@code parent-1} for
     * {@code parent-1/child-1}, unless its provisioner says its id names no parent, and a type whose
     * provisioner says it takes its parent's id, such as a bucket policy, uses whatever else holds
     * that id. None of these three counts a resource whose own definition named the leftover: that
     * one depends on it.
     */
    private static double leftoverPosition(StackResource resource, Map<String, Integer> rank,
                                           Map<String, List<StackResource>> holdersByPhysicalId,
                                           double step, Map<String, Double> position, Set<String> visiting,
                                           Function<StackResource, LeftoverReferences> references) {
        Integer resourceRank = rank.get(resource.getLogicalId());
        if (resourceRank != null) {
            return resourceRank;
        }
        Double known = position.get(resource.getLogicalId());
        if (known != null) {
            return known;
        }
        // A depth-first walk on an explicit stack rather than recursion, so a long chain of
        // leftovers, each naming the next, cannot overflow the thread's stack.
        Deque<LeftoverVisit> path = new ArrayDeque<>();
        path.push(new LeftoverVisit(resource, leftoverUses(resource, holdersByPhysicalId, references)));
        visiting.add(resource.getLogicalId());
        while (true) {
            LeftoverVisit current = path.peek();
            if (current.next < current.uses.size()) {
                StackResource holder = current.uses.get(current.next++);
                Integer holderRank = rank.get(holder.getLogicalId());
                Double holderPosition = holderRank != null
                        ? Double.valueOf(holderRank) : position.get(holder.getLogicalId());
                if (holderPosition != null) {
                    current.placed = Math.max(current.placed, holderPosition + step);
                } else if (!visiting.contains(holder.getLogicalId())) {
                    // A holder already on the path closes a cycle, which is cut here.
                    visiting.add(holder.getLogicalId());
                    path.push(new LeftoverVisit(holder, leftoverUses(holder, holdersByPhysicalId, references)));
                }
                continue;
            }
            path.pop();
            visiting.remove(current.resource.getLogicalId());
            position.put(current.resource.getLogicalId(), current.placed);
            LeftoverVisit parent = path.peek();
            if (parent == null) {
                return current.placed;
            }
            parent.placed = Math.max(parent.placed, current.placed + step);
        }
    }

    /** One leftover on the walk's path: the held resources it uses, how many are done, its place so far. */
    private static final class LeftoverVisit {
        private final StackResource resource;
        private final List<StackResource> uses;
        private int next;
        private double placed = -1;

        private LeftoverVisit(StackResource resource, List<StackResource> uses) {
            this.resource = resource;
            this.uses = uses;
        }
    }

    /** The held resources a leftover uses, per {@link #leftoverPosition}. */
    private static List<StackResource> leftoverUses(StackResource resource,
                                                    Map<String, List<StackResource>> holdersByPhysicalId,
                                                    Function<StackResource, LeftoverReferences> references) {
        LeftoverReferences named = references.apply(resource);
        String own = resource.getPhysicalId();
        List<StackResource> uses = new ArrayList<>(named.declared());
        for (String value : named.values()) {
            if (value == null) {
                continue;
            }
            boolean ownId = value.equals(own);
            for (StackResource holder : holdersByPhysicalId.getOrDefault(value, List.of())) {
                // Its own id names the leftover, not a dependent that takes the same id.
                if (holder != resource && !extendsId(holder.getPhysicalId(), own)
                        && !(ownId && takesParentId(holder, references))
                        && !declares(holder, resource, references)) {
                    uses.add(holder);
                }
            }
        }
        for (String prefix : named.idPrefixNamesParent() ? idPrefixes(own) : List.<String>of()) {
            for (StackResource holder : holdersByPhysicalId.getOrDefault(prefix, List.of())) {
                if (!declares(holder, resource, references)) {
                    uses.add(holder);
                }
            }
        }
        if (named.takesParentId()) {
            // A type that takes its parent's id as its own uses whatever else holds that id.
            for (StackResource holder : holdersByPhysicalId.getOrDefault(own, List.of())) {
                if (holder != resource && !takesParentId(holder, references)
                        && !declares(holder, resource, references)) {
                    uses.add(holder);
                }
            }
        }
        return uses;
    }

    /** Whether {@code holder}'s definition named {@code resource}: then it depends on it, not the reverse. */
    private static boolean declares(StackResource holder, StackResource resource,
                                    Function<StackResource, LeftoverReferences> references) {
        return references.apply(holder).declared().contains(resource);
    }

    /**
     * What a resource's record says it uses; see {@link #leftoverReferences}. {@code takesParentId}
     * and {@code idPrefixNamesParent} are what its type's provisioner says of its physical id, per
     * {@link CfnResourceDispatcher#takesParentPhysicalId} and
     * {@link CfnResourceDispatcher#idPrefixCanNameParent}.
     */
    private record LeftoverReferences(List<String> values, List<StackResource> declared,
                                      boolean takesParentId, boolean idPrefixNamesParent) {
    }

    /** Whether a resource's type takes the physical id of the resource it depends on as its own. */
    private static boolean takesParentId(StackResource resource,
                                         Function<StackResource, LeftoverReferences> references) {
        return references.apply(resource).takesParentId();
    }

    /** The characters after which a physical id may continue as a child's: {@code /}, {@code :} and {@code |}. */
    private static final String ID_SEPARATORS = "/:|";

    /**
     * Whether {@code id} extends {@code parent} past a separator, as {@code parent-1/child-1} does
     * {@code parent-1}: a resource named under another's id belongs to it.
     */
    private static boolean extendsId(String id, String parent) {
        return id != null && parent != null && id.length() > parent.length() && id.startsWith(parent)
                && ID_SEPARATORS.indexOf(id.charAt(parent.length())) >= 0;
    }

    /** Every proper prefix of {@code id} that ends just before a separator, which {@code id} extends. */
    private static List<String> idPrefixes(String id) {
        List<String> prefixes = new ArrayList<>();
        if (id != null) {
            for (int i = 1; i < id.length(); i++) {
                if (ID_SEPARATORS.indexOf(id.charAt(i)) >= 0) {
                    prefixes.add(id.substring(0, i));
                }
            }
        }
        return prefixes;
    }

    /**
     * What a resource's record says it uses, for leftover ordering. Its {@code values} may name a
     * held resource by physical id: for most resources that is every attribute value, as some, such
     * as a subnet's {@code VpcId}, say what the resource was given and the rest describe the
     * resource itself. Two kinds of resource hold attributes that can as easily name a resource
     * depending on them: a custom resource's are its handler's response Data, and a nested stack's
     * {@code Outputs.*} are its child's outputs. Those do not count. A custom resource gives only
     * Floci's own {@code __Floci} values, such as its ServiceToken, with the name of any Lambda
     * function one gives by ARN, a function's physical id being its name.
     *
     * <p>Any removed resource can retain dependencies from its previous template. Its
     * {@code declared} references resolve those logical ids against the resources currently
     * {@code held}, since a later update may have replaced a dependency without changing the
     * resource that declared it. A nested stack falls back to its outputs when its definition
     * names no resources or when it was saved before Floci recorded these references.
     */
    private LeftoverReferences leftoverReferences(StackResource resource, Map<String, StackResource> held) {
        List<String> values = new ArrayList<>();
        List<StackResource> declared = new ArrayList<>();
        boolean recorded = false;
        for (String key : resource.getAttributes().keySet()) {
            if (key.startsWith(TEMPLATE_USES_PREFIX)) {
                recorded = true;
                StackResource named = held.get(key.substring(TEMPLATE_USES_PREFIX.length()));
                if (named != null && named != resource) {
                    declared.add(named);
                }
            }
        }
        boolean custom = dispatcher.isCustomResourceType(resource.getResourceType());
        boolean skipOutputs = recorded && STACK_TYPE.equals(resource.getResourceType());
        for (Map.Entry<String, String> attribute : resource.getAttributes().entrySet()) {
            String key = attribute.getKey();
            if (key.startsWith(TEMPLATE_USES_PREFIX)
                    || (custom ? !key.startsWith("__Floci") : skipOutputs && key.startsWith("Outputs."))) {
                continue;
            }
            values.add(attribute.getValue());
            if (custom) {
                String function = lambdaFunctionName(attribute.getValue());
                if (function != null) {
                    values.add(function);
                }
            }
        }
        String type = resource.getResourceType();
        return new LeftoverReferences(values, declared, dispatcher.takesParentPhysicalId(type),
                dispatcher.idPrefixCanNameParent(type));
    }

    /** The name of the Lambda function {@code value} gives by ARN, qualified or not, or else null. */
    private static String lambdaFunctionName(String value) {
        return AwsArnUtils.resourceIfArnFor(value, "lambda")
                .filter(resource -> resource.startsWith(LambdaResourceType.FUNCTION.prefix()))
                .map(resource -> resource.substring(LambdaResourceType.FUNCTION.prefix().length()).split(":", 2)[0])
                .orElse(null);
    }

    void deleteStackResources(Stack stack, String region, String accountId) {
        deleteStackResources(stack, List.of(), region, accountId);
    }

    /** Deletes the stack's resources, except those {@code retainResources} names or a policy retains. */
    void deleteStackResources(Stack stack, List<String> retainResources, String region, String accountId) {
        deleteStackResources(stack, retainResources, region, accountId, false, false);
    }

    /**
     * As {@link #deleteStackResources(Stack, List, String, String)}; {@code createRollback} says the
     * delete rolls back the stack's create, which {@code RetainExceptOnCreate} does not survive, and
     * {@code undoesCreates} that it rolls back an operation that created the stack.
     */
    private void deleteStackResources(Stack stack, List<String> retainResources, String region, String accountId,
                                      boolean createRollback, boolean undoesCreates) {
        nestedUpdates.remove(stack.getStackId());
        try {
            recoverTypes(stack, region, logicalId -> true).forEach(resource -> leaveUnknown(stack, resource));
            recoverResourceOwnership(stack, region, accountId, true, Set.copyOf(retainResources));
            List<StackResource> resources = resourcesInCreationOrder(stack, region);
            resources.addAll(stack.undeletedResourcesSnapshot());
            putDependentsFirst(resources);

            List<String> failedResources = new ArrayList<>();
            // The walk below addresses each resource by its physical id, which names the entity the
            // last update left in place. An entity displaced by a replacement whose cleanup phase
            // never ended is named only by the cleanup the resource still carries, so the stack
            // deletes that one too: nothing else ever will.
            for (UpdateCleanupFailure displacedFailure : finishCommittedResourceCleanup(stack, resources, resource -> true)) {
                failedResources.add(displacedFailure.logicalId());
            }
            for (StackResource resource : resources) {
                if (retainResources.contains(resource.getLogicalId())) {
                    resource.setStatus("DELETE_SKIPPED");
                    resource.setStatusReason(null);
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "DELETE_SKIPPED", null);
                    continue;
                }
                if (resource.getPhysicalId() == null || !isDeletableOnStackDelete(resource)) {
                    continue;
                }
                if (skipRetainedResource(stack, resource, createRollback)) {
                    continue;
                }
                addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                        resource.getResourceType(), "DELETE_IN_PROGRESS", null);
                try {
                    if (skipHeldResource(stack, resource)
                            || skipReplacedResource(stack, resource, region, accountId)) {
                        continue;
                    }
                    if (undoesCreates) {
                        // Asked before a takeover is undone, too: RollbackStack is not always the creator's.
                        dispatcher.requireDelete(resource, region);
                    }
                    deleteResourcePhysically(stack, resource, region, accountId, undoesCreates);
                    completeResourceDeletion(stack, resource);
                } catch (Exception e) {
                    if (isAlreadyDeleted(e)) {
                        completeResourceDeletion(stack, resource);
                        LOG.debugv("Resource {0} ({1}) was already deleted while deleting stack {2}",
                                resource.getResourceType(), resource.getPhysicalId(), stack.getStackName());
                        continue;
                    }
                    if (CfnExceptions.isLastAppliedPolicy(e)
                            && isSharedWithLaterDelete(stack, resource, retainResources, createRollback)) {
                        // The policy goes with the last of the resources that have one for its target.
                        completeResourceDeletion(stack, resource);
                        continue;
                    }
                    // AWS leaves the stack in DELETE_FAILED when a managed resource cannot be
                    // deleted (e.g. a non-empty S3 bucket raises BucketNotEmpty). The stack must
                    // not be reported as a successful deletion while the resource still exists.
                    // Remaining resources are still attempted, matching AWS.
                    failedResources.add(resource.getLogicalId());
                    resource.setStatus("DELETE_FAILED");
                    resource.setStatusReason(e.getMessage());
                    dispatcher.recordIdentity(resource, region, accountId);
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "DELETE_FAILED", e.getMessage());
                    LOG.warnv("Failed to delete {0} ({1}) in stack {2}: {3}",
                            resource.getResourceType(), resource.getPhysicalId(),
                            stack.getStackName(), e.getMessage());
                }
            }

            if (!failedResources.isEmpty()) {
                String reason = "The following resource(s) failed to delete: ["
                        + String.join(", ", failedResources) + "].";
                // Keep retry admission closed until this operation has captured and published its token.
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "DELETE_FAILED", reason);
                throw new IllegalStateException(reason);
            }

            stack.setUpdateRollbackSnapshot(null);
            stack.setUpdateRollbackResourceIds(null);
            stack.setDeployedTemplateBody(null);
            stack.setLastStableState(null);
            // Before the status, never after. Status is the volatile publishing write, so a reader
            // that observes DELETE_COMPLETE is guaranteed to observe every write that preceded it.
            // Assigned afterwards, a concurrent DescribeStacks can report the terminal status with
            // no DeletionTime at all.
            stack.setDeletionTime(now());
            stack.setStatus("DELETE_COMPLETE");
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "DELETE_COMPLETE", null);
            removeExports(ownerAccount(stack), region, stack.exportsSnapshot().keySet());
            // Retained before it leaves the live map, never after: the other order leaves a window
            // in which the stack is in neither, and a ListStacks landing there loses it entirely.
            // Overlapping instead is harmless, since both maps hold this same Stack and listStacks
            // reduces by stack id.
            deletedStacks.put(stack.getStackId(), new DeletedStackEntry(
                    stack,
                    now().plus(deletedStackRetention())));
            stacks.remove(stackKey(ownerAccount(stack), stack.getStackName(), region));
            unpersistStack(ownerAccount(stack), stack.getStackName(), region);
            LOG.infov("Stack {0} deleted", stack.getStackName());

        } catch (Exception | Error e) {
            // An Error too: a stack left DELETE_IN_PROGRESS with nothing deleting it would take no further delete.
            LOG.errorv("Stack {0} delete failed: {1}", stack.getStackName(), e.getMessage());
            stacks.compute(stackKey(ownerAccount(stack), stack.getStackName(), region), (key, existing) -> {
                stack.setStatusReason(e.getMessage());
                stack.setStatus("DELETE_FAILED");
                persistStack(stack);
                return existing;
            });
            throw (e instanceof RuntimeException re ? re : new RuntimeException(e));
        }
    }

    /** Whether other resources have a policy for the targets of {@code resource} and are still to go with the stack. */
    private boolean isSharedWithLaterDelete(Stack stack, StackResource resource, List<String> retainResources,
                                            boolean createRollback) {
        return dispatcher.goesWithPeers(resource, stack, peer -> !retainResources.contains(peer.getLogicalId())
                && isDeletableOnStackDelete(peer) && !retainsResource(peer, createRollback));
    }

    /**
     * Whether {@code DeleteStack} owes a delete to a resource that has a physical id. AWS deletes
     * everything the stack manages, whatever status the last operation left it in.
     *
     * <p>{@code UPDATE_FAILED} is what a failed update rollback leaves on a resource it could not
     * restore; its physical id names the committed entity, or an entity a cancelled create made
     * and the rollback already tried to delete. {@code DELETE_FAILED} is a delete to retry.
     * {@code CREATE_FAILED} is deleted only when the provisioner marked the entity as created by
     * this stack, as the create rollback does: a failed create can carry the physical id of an
     * entity that already existed, which the stack must not delete.
     */
    private static boolean isDeletableOnStackDelete(StackResource resource) {
        return switch (resource.getStatus() == null ? "" : resource.getStatus()) {
            case "CREATE_COMPLETE", "IMPORT_COMPLETE", "UPDATE_COMPLETE", "UPDATE_FAILED", "DELETE_FAILED" -> true;
            case "CREATE_FAILED" -> "true".equals(resource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
            default -> false;
        };
    }

    /**
     * Applies a resource's {@code DeletionPolicy}. {@code Retain} keeps the resource on every stack
     * operation; {@code RetainExceptOnCreate} keeps it too, except when the create that made it is
     * rolled back, or was and its delete is still owed. Every other value falls through to the delete, which under
     * {@code Snapshot} takes a snapshot first where the type's provisioner does so, and is a plain delete otherwise.
     *
     * @return {@code true} when the resource was kept and reported as {@code DELETE_SKIPPED}
     */
    private boolean skipRetainedResource(Stack stack, StackResource resource, boolean createRollback) {
        String policy = resource.getDeletionPolicy();
        if (!retainsResource(resource, createRollback)) {
            return false;
        }
        resource.setStatus("DELETE_SKIPPED");
        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                resource.getResourceType(), "DELETE_SKIPPED", null);
        LOG.infov("Retained {0} ({1}) in stack {2}: DeletionPolicy {3}",
                resource.getResourceType(), resource.getPhysicalId(), stack.getStackName(), policy);
        return true;
    }

    /**
     * Leaves alone an entity that a delete retried after it failed finds is not the one the stack made: it was
     * removed and made again under the same name since, and the name is all the stack's record holds. The resource
     * is reported {@code DELETE_SKIPPED} with the reason, and the entity stays as it is. An entity that cannot be
     * read to tell fails the delete instead, which the caller treats as any delete that failed.
     *
     * @return {@code true} when the entity was left in place
     */
    private boolean skipReplacedResource(Stack stack, StackResource resource, String region, String accountId) {
        return leftInPlace(stack, resource, dispatcher.replacedSinceDeleteFailed(resource, region, accountId));
    }

    /**
     * Leaves alone what another resource of the stack holds by now: the update removed the resource and added one of
     * its name, whose create wrote over it. Reported as {@link #skipReplacedResource} does.
     *
     * @return {@code true} when the entity was left in place
     */
    private boolean skipTakenOverResource(Stack stack, StackResource resource) {
        return leftInPlace(stack, resource, dispatcher.takenOverBy(resource, stack)
                .map(logicalId -> "The resource " + logicalId + " of this stack holds it now."));
    }

    /**
     * Leaves alone what a rollback could not delete and another resource of the stack holds since: one that was made
     * under the same name after that, by a create that takes what is there.
     *
     * @return {@code true} when the entity was left in place
     */
    private boolean skipHeldResource(Stack stack, StackResource resource) {
        return isUndeletedCreate(resource) && leftInPlace(stack, resource, stack.resourcesSnapshot().values().stream()
                .filter(peer -> peer != resource && !isUndoneCreate(peer) && !"DELETE_COMPLETE".equals(peer.getStatus())
                        && dispatcher.isSameEntity(peer, resource)).findFirst()
                .map(peer -> "The resource " + peer.getLogicalId() + " of this stack holds it now."));
    }

    /** Reports {@code resource} as {@code DELETE_SKIPPED} for {@code reason}, or does nothing without one. */
    private boolean leftInPlace(Stack stack, StackResource resource, Optional<String> reason) {
        if (reason.isEmpty()) {
            return false;
        }
        resource.setStatus("DELETE_SKIPPED");
        resource.setStatusReason(reason.get());
        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                resource.getResourceType(), "DELETE_SKIPPED", reason.get());
        LOG.warnv("Left {0} ({1}) in place in stack {2}: {3}",
                resource.getResourceType(), resource.getPhysicalId(), stack.getStackName(), reason.get());
        return true;
    }

    private static boolean retainsResource(StackResource resource, boolean createRollback) {
        String policy = resource.getDeletionPolicy();
        return "Retain".equals(policy) || ("RetainExceptOnCreate".equals(policy) && !createRollback
                && !isUndeletedCreate(resource));
    }

    private void completeResourceDeletion(Stack stack, StackResource resource) {
        resource.setStatus("DELETE_COMPLETE");
        resource.setStatusReason(null);
        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                resource.getResourceType(), "DELETE_COMPLETE", null);
        persistProgress(stack);
    }

    /** Returns whether a resource deletion failed solely because the resource is already gone. */
    private static boolean isAlreadyDeleted(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof AwsException awsException
                    && (awsException.getHttpStatus() == 404
                    || (awsException.getErrorCode() != null
                    && awsException.getErrorCode().endsWith("NotFoundException")))) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Boolean> resolveConditions(JsonNode template, Map<String, String> params,
                                                   Stack stack, String region, String accountId) {
        return resolveConditions(objectMapper, template, params, stack.getStackName(), stack.getStackId(), region,
                accountId);
    }

    /**
     * Evaluates the template's {@code Conditions} through the template engine, so an operand of
     * {@code Fn::Equals} can be any intrinsic the engine resolves, {@code Fn::FindInMap} and the
     * pseudo parameters included. {@code AWS::StackName} and {@code AWS::StackId} resolve to the
     * name and id given, so every evaluation of one stack's template passes the stack's own; a
     * create's preflight passes the id createChangeSet allocates for the stack it then creates.
     */
    static Map<String, Boolean> resolveConditions(ObjectMapper objectMapper, JsonNode template,
                                                  Map<String, String> params, String stackName, String stackId,
                                                  String region, String accountId) {
        Map<String, Boolean> conditions = new HashMap<>();
        JsonNode condNode = template.path("Conditions");
        if (!condNode.isObject()) {
            return conditions;
        }
        Map<String, JsonNode> mappings = new HashMap<>();
        template.path("Mappings").properties().iterator().forEachRemaining(e -> mappings.put(e.getKey(), e.getValue()));
        // Every declared parameter has a value or a Default once a template is deployed, but a stack
        // stored by an older Floci may lack one. It compares as "", as it did when that stack was
        // deployed, rather than as its own name, which is how the engine answers a Ref it cannot resolve.
        Map<String, String> conditionParams = new HashMap<>(params);
        template.path("Parameters").propertyNames().iterator().forEachRemaining(name -> conditionParams.putIfAbsent(name, ""));
        // A template being deployed with an import in a condition is refused up front
        // (requireStringConditionReferences); one here is a stored template's, which reads it as "".
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(
                accountId, region, stackName, stackId, conditionParams, Map.of(), Map.of(),
                conditions, mappings, objectMapper, name -> "");
        // Keep defaults for legacy stored templates with invalid references or cycles, but evaluate
        // declared dependencies first. A name appearing later in the file must not read as false.
        condNode.properties().iterator().forEachRemaining(e -> conditions.put(e.getKey(), false));
        Map<String, Set<String>> dependencies = conditionDependencies(condNode);
        for (List<String> component : componentsDependenciesFirst(dependencies.keySet(), Set.of(), dependencies)) {
            for (String name : component) {
                conditions.put(name, evaluateCondition(condNode.get(name), conditions, engine));
            }
        }
        return conditions;
    }

    private static final String NON_STRING_CONDITION_REFERENCE =
            "Template error: every Condition object must have a single String value.";
    private static final String IMPORT_VALUE_IN_CONDITION =
            "Template error: Cannot use Fn::ImportValue in Conditions.";

    /**
     * Rejects a template whose conditions name another one with anything but a string, as
     * CloudFormation does before evaluating any of them: {@code Fn::And}, {@code Fn::Or} and
     * {@code Fn::Not} stop early, so evaluation alone would read such an operand as false or never
     * reach it. SAM's translator emits this shape when a conditional function's event invoke
     * destination is itself conditional. Also rejects {@code Fn::ImportValue} anywhere in a
     * condition, which CloudFormation does not allow there. Named references must exist and form
     * an acyclic graph, including references in branches evaluation would skip. Checked on the template being deployed
     * only, so a stored template read as the old side of a diff, a rollback or a delete ordering is
     * never a reason an update cannot proceed.
     */
    private static void requireValidConditionsIn(JsonNode template) {
        JsonNode conditions = template.path("Conditions");
        conditions.forEach(CloudFormationService::requireStringConditionReferences);
        Map<String, Set<String>> dependencies = conditionDependencies(conditions);
        Set<String> missing = new LinkedHashSet<>();
        dependencies.values().forEach(names -> names.stream()
                .filter(name -> !dependencies.containsKey(name)).forEach(missing::add));
        if (!missing.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Template format error: Unresolved condition dependencies [" + String.join(", ", missing)
                            + "] in the Conditions block of the template", 400);
        }
        CloudFormationTemplateRules.requireNoConditionCycle(template);
    }

    private static Map<String, Set<String>> conditionDependencies(JsonNode conditions) {
        Map<String, Set<String>> dependencies = new LinkedHashMap<>();
        conditions.properties().iterator().forEachRemaining(condition -> {
            Set<String> names = new LinkedHashSet<>();
            Deque<JsonNode> pending = new ArrayDeque<>();
            pending.add(condition.getValue());
            while (!pending.isEmpty()) {
                JsonNode expression = pending.removeFirst();
                if (expression.path("Condition").isTextual()) {
                    names.add(expression.get("Condition").textValue());
                }
                JsonNode ifArguments = expression.path("Fn::If");
                if (ifArguments.isArray() && !ifArguments.isEmpty() && ifArguments.get(0).isTextual()) {
                    names.add(ifArguments.get(0).textValue());
                }
                expression.forEach(pending::addLast);
            }
            dependencies.put(condition.getKey(), names);
        });
        return dependencies;
    }

    private static void requireStringConditionReferences(JsonNode expression) {
        if (expression.isArray()) {
            expression.forEach(CloudFormationService::requireStringConditionReferences);
            return;
        }
        if (!expression.isObject()) {
            return;
        }
        if (expression.has("Condition") && !expression.get("Condition").isString()) {
            throw new AwsException("ValidationError", NON_STRING_CONDITION_REFERENCE, 400);
        }
        if (expression.has("Fn::ImportValue")) {
            throw new AwsException("ValidationError", IMPORT_VALUE_IN_CONDITION, 400);
        }
        expression.forEach(CloudFormationService::requireStringConditionReferences);
    }

    /**
     * Refuses a template that declares a parameter the request gives no value and the template no
     * {@code Default}, as CloudFormation refuses CreateStack, UpdateStack and CreateChangeSet,
     * naming every such parameter in the order the template declares them. An empty value is a
     * value. {@code UsePreviousValue} is one too: the request handler has already replaced it with
     * the deployed value, or left the parameter without one when nothing was deployed. A template
     * that does not parse is left for the paths that report that, and so is what an
     * {@code AWS::Include} supplies, which only execution merges: a parameter whose definition uses
     * one, or every parameter when the section itself is one.
     */
    void requireParameterValues(String templateBody, Map<String, String> params) {
        readableTemplate(templateBody).flatMap(template -> missingParameters(declaredParameters(template),
                resolveDefaultParameters(template, params))).ifPresent(refusal -> {
                    throw refusal;
                });
    }

    /** Refuses a nested stack's parameters as CreateStack does those of its request ({@link #parameterRefusal}). */
    private void requireParameters(String templateBody, Map<String, String> params, Stack stack) {
        readableTemplate(templateBody).flatMap(template -> parameterRefusal(template, params, stack, true))
                .ifPresent(refusal -> {
                    throw refusal;
                });
    }

    /**
     * Why the stack of a StackSet instance doesn't take these values, if so.
     *
     * @param updatedStack the name of the stack, or null for an instance that has none yet
     */
    Optional<String> instanceParameterRefusal(String updatedStack, String templateBody, Map<String, String> params,
                                              String region, String accountId) {
        Stack stack = updatedStack == null ? null : resolveStack(updatedStack, region, accountId);
        return readableTemplate(templateBody).flatMap(template -> parameterRefusal(template, params, stack, false))
                .map(AwsException::getMessage);
    }

    private Optional<JsonNode> readableTemplate(String templateBody) {
        try {
            return Optional.of(parseTemplate(templateBody));
        } catch (Exception e) {
            // No Parameters section to check; executing the change set reports the parse error.
            LOG.debugv("Skipping the check of the parameters; the template did not parse: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Why CreateStack, UpdateStack and CreateChangeSet refuse these values: a parameter without one, a value for a
     * parameter the template does not declare, or one its declaration does not take ({@link ParameterConstraints}).
     *
     * @param stack    the stack that is updated, or null for a new one
     * @param isNested whether the values are those a parent's template gives a nested stack
     */
    private Optional<AwsException> parameterRefusal(JsonNode template, Map<String, String> params, Stack stack,
                                                    boolean isNested) {
        Map<String, JsonNode> declared = declaredParameters(template);
        Map<String, String> given = resolveDefaultParameters(template, params);
        Map<String, String> supplied = params == null || includesParameters(template) ? Map.of() : params;
        ParameterConstraints.Deployed deployed = deployedValues(stack);
        return missingParameters(declared, given)
                .or(() -> ParameterConstraints.undeclared(template.path("Parameters"), supplied, deployed))
                .or(() -> ParameterConstraints.violated(declared, given, deployed, isNested));
    }

    private ParameterConstraints.Deployed deployedValues(Stack stack) {
        return Optional.ofNullable(stack).map(CloudFormationService::previousTemplateOf)
                .flatMap(this::readableTemplate)
                .map(template -> new ParameterConstraints.Deployed(template.path("Parameters"),
                        resolveDefaultParameters(template, stack.parametersSnapshot())))
                .orElse(ParameterConstraints.Deployed.NOTHING);
    }

    private static boolean includesParameters(JsonNode template) {
        return AwsIncludeProcessor.AWS_INCLUDE.equals(
                JsonNodes.asText(template.path("Parameters").path("Fn::Transform").path("Name"), ""));
    }

    /** The parameters whose declaration the template holds as submitted, in its order. */
    private Map<String, JsonNode> declaredParameters(JsonNode template) {
        Map<String, JsonNode> declared = new LinkedHashMap<>();
        if (!includesParameters(template)) {
            template.path("Parameters").properties().stream()
                    .filter(parameter -> !"Fn::Transform".equals(parameter.getKey())
                            && !awsIncludeProcessor.containsAwsInclude(parameter.getValue()))
                    .forEach(parameter -> declared.put(parameter.getKey(), parameter.getValue()));
        }
        return declared;
    }

    private static Optional<AwsException> missingParameters(Map<String, JsonNode> declared, Map<String, String> given) {
        List<String> missing = declared.keySet().stream().filter(name -> !given.containsKey(name)).toList();
        return missing.isEmpty() ? Optional.empty() : Optional.of(new AwsException("ValidationError",
                "Parameters: [" + String.join(", ", missing) + "] must have values", 400));
    }

    /**
     * The values a template deploys with: {@code params} over each parameter's {@code Default}, or
     * {@code params} alone when the template does not parse. UpdateStackSet resolves
     * {@code UsePreviousValue} against these, since a stack set keeps only the values it was given.
     */
    Map<String, String> parametersWithDefaults(String templateBody, Map<String, String> params) {
        try {
            return resolveDefaultParameters(parseTemplate(templateBody), params);
        } catch (Exception ignored) {
            // No Defaults to add from a template that does not parse; the given values stand.
            return params != null ? params : Map.of();
        }
    }

    /**
     * Fails a create/update before any stack state is mutated when a resource that will be created
     * depends on an undefined or condition-disabled resource, when a resource's properties read a
     * logical ID the template does not declare, or when resources depend on each other in a cycle.
     * Real CloudFormation rejects such a template synchronously ("Template format error: Unresolved
     * resource dependencies [...]" or "Circular dependency between resources: [...]") rather than
     * skipping the dependent or picking an arbitrary order, so mirror that.
     * Malformed or SAM templates are left for the execution path, which surfaces their own errors.
     * A template carrying an unexpanded {@code Fn::Transform}/{@code AWS::Include} is left for the
     * same reason: a {@code Conditions} section spliced in from a snippet is invisible here, since
     * the merge has not run yet, and treating it as absent would fail a template whose dependency
     * graph the execution path resolves correctly.
     */
    private void validateResourceDependencies(String templateBody, Map<String, String> params,
                                               String stackName, String stackId, String region,
                                               String accountId) {
        JsonNode template;
        try {
            template = parseTemplate(templateBody);
        } catch (Exception e) {
            LOG.debugv("Skipping condition-dependency validation; template did not parse: {0}",
                    e.getMessage());
            return;
        }
        JsonNode resources = resourcesCheckedAsSubmitted(template);
        if (resources == null) {
            return;
        }

        requireDeclaredReadTargets(template, resources);
        requireValidConditionsIn(template);
        Map<String, String> resolvedParams = resolveDefaultParameters(template, params);
        // Against the stack name and id the execution will use, which createChangeSet decides.
        Map<String, Boolean> conditions =
                resolveConditions(objectMapper, template, resolvedParams, stackName, stackId, region, accountId);

        // Throws the ValidationError for either case; the order itself is computed again on execution.
        topologicalSort(resources, conditions);
    }

    /**
     * The template's resources when their names can be checked as submitted, or {@code null}: a SAM
     * template and one carrying an unexpanded {@code AWS::Include} declare theirs once expanded.
     */
    private JsonNode resourcesCheckedAsSubmitted(JsonNode template) {
        if (samTransformProcessor.hasSamTransform(template) || awsIncludeProcessor.containsAwsInclude(template)) {
            return null;
        }
        JsonNode resources = template.path("Resources");
        return resources.isObject() ? resources : null;
    }

    private static boolean evaluateCondition(JsonNode expr, Map<String, Boolean> conditions,
                                             CloudFormationTemplateEngine engine) {
        if (expr == null || expr.isNull()) {
            return false;
        }
        if (expr.isBoolean()) {
            return expr.booleanValue();
        }
        if (expr.isObject()) {
            if (expr.has("Condition")) {
                return conditions.getOrDefault(JsonNodes.asText(expr.get("Condition")), false);
            }
            if (expr.has("Fn::Equals")) {
                JsonNode args = expr.get("Fn::Equals");
                if (args.isArray() && args.size() == 2) {
                    return conditionOperand(args.get(0), engine).equals(conditionOperand(args.get(1), engine));
                }
            }
            if (expr.has("Fn::Not")) {
                JsonNode args = expr.get("Fn::Not");
                if (args.isArray() && !args.isEmpty()) {
                    return !evaluateCondition(args.get(0), conditions, engine);
                }
            }
            if (expr.has("Fn::And")) {
                for (JsonNode item : expr.get("Fn::And")) {
                    if (!evaluateCondition(item, conditions, engine)) {
                        return false;
                    }
                }
                return true;
            }
            if (expr.has("Fn::Or")) {
                for (JsonNode item : expr.get("Fn::Or")) {
                    if (evaluateCondition(item, conditions, engine)) {
                        return true;
                    }
                }
                return false;
            }
        }
        return false;
    }

    /**
     * An {@code Fn::Equals} operand as the template engine resolves it. One the engine cannot
     * resolve, such as an {@code Fn::Sub} whose template is not a string, compares as an empty
     * string, as every function did before conditions went through the engine, so a template that
     * evaluated then, stored or new, still evaluates and gets its dependency checks.
     */
    private static String conditionOperand(JsonNode operand, CloudFormationTemplateEngine engine) {
        try {
            return engine.resolve(operand);
        } catch (AwsException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.debugv("Condition operand {0} did not resolve and compares as an empty string: {1}",
                    operand, e.getMessage());
            return "";
        }
    }

    private JsonNode parseTemplate(String templateBody) throws CloudFormationTemplateParser.TemplateFormatException {
        return new CloudFormationTemplateParser(objectMapper).parse(templateBody);
    }

    /**
     * {@code templateBody} parsed, refused as CloudFormation refuses a body that is no template
     * (measured, eu-west-1, 2026-10-21, for ValidateTemplate, CreateStack, UpdateStack,
     * CreateChangeSet, GetTemplateSummary, CreateStackSet and UpdateStackSet):
     * one that reads as neither JSON nor YAML, with the parser's position, and one that reads as a
     * scalar or a list. A null template passes, for the checks that answer it.
     */
    private JsonNode readTemplate(String templateBody) {
        JsonNode parsed;
        try {
            parsed = parseTemplate(templateBody);
        } catch (CloudFormationTemplateParser.TemplateFormatException e) {
            throw new AwsException("ValidationError", "Template format error: " + e.getMessage(), 400);
        }
        if (parsed != null && !parsed.isNull() && !parsed.isObject()) {
            throw new AwsException("ValidationError", "Template format error: unsupported structure.", 400);
        }
        return parsed;
    }

    private String resolveTemplate(String templateBody, String templateUrl, String region) {
        if (templateBody != null && !templateBody.isBlank()) {
            return templateBody;
        }
        if (templateUrl != null && !templateUrl.isBlank()) {
            return fetchTemplateFromS3(templateUrl, region);
        }
        return "{}";
    }

    /**
     * Resolves a template body from an inline body or a TemplateURL (fetched from S3), for callers
     * outside this service such as the StackSets handler. Returns {@code null} when neither is given.
     * {@code region} is that of the stack or stack set, or of the request.
     */
    public String resolveTemplateBody(String templateBody, String templateUrl, String region) {
        if ((templateBody == null || templateBody.isBlank())
                && (templateUrl == null || templateUrl.isBlank())) {
            return null;
        }
        return resolveTemplate(templateBody, templateUrl, region);
    }

    /**
     * The template or stack policy at {@code url}, read for who runs the stack operation or, before one runs, for the
     * caller of the request. A presigned URL gives them nothing of its signer's: its query is not read.
     */
    private String fetchTemplateFromS3(String url, String region) {
        // Measured (us-east-1, 2026-12-17), alike for CreateStack and ValidateTemplate; no message echoes the URL, whose
        // query may hold a presigned URL's token and signature.
        if (!url.contains("://")) {
            throw new AwsException("ValidationError", "The location for an Amazon S3 bucket must start with https://",
                    400);
        }
        S3Uri ref;
        try {
            // The raw authority, not the host: Java reads no host from a name with an underscore, such as a
            // docker-compose service, and such a URL is read path-style.
            if (URI.create(url).getRawAuthority() == null) {
                throw new IllegalArgumentException("no host");
            }
            ref = S3HttpUrl.parse(url, config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX));
        } catch (IllegalArgumentException malformed) {
            throw new AwsException("ValidationError", "TemplateURL must be a supported URL.", 400);
        }
        // Only the bucket and key are reported: a TemplateURL is often presigned, and its query carries the signature,
        // the security token and the credential.
        String source = ref.bucket() + "/" + ref.key();
        try {
            return documents.read(new CfnS3Documents.Location(ref.bucket(), ref.key(), null), region);
        } catch (AwsException e) {
            // Measured (eu-west-1, 2026-10-20), alike for ValidateTemplate, CreateStack and GetTemplateSummary.
            if ("NoSuchBucket".equals(e.getErrorCode())) {
                throw new AwsException("ValidationError", "S3 error: The specified bucket does not exist\nFor more"
                        + " information check http://docs.aws.amazon.com/AmazonS3/latest/API/ErrorResponses.html", 400);
            }
            if ("NoSuchKey".equals(e.getErrorCode())) {
                throw new AwsException("ValidationError", "S3 object does not exist. Bucket: " + ref.bucket()
                        + ", Key: " + ref.key() + ". Error: NoSuchKey", 400);
            }
            if ("AccessDenied".equals(e.getErrorCode())) {
                // Measured (us-east-1, 2026-12-17): an object the caller may not read.
                throw new AwsException("ValidationError", "S3 error: Access Denied\nFor more information check"
                        + " http://docs.aws.amazon.com/AmazonS3/latest/API/ErrorResponses.html", 400);
            }
            LOG.errorv("Failed to fetch CloudFormation template from {0}: {1}", source, e.getMessage());
            throw new RuntimeException("Failed to fetch CloudFormation template from " + source + ": "
                    + e.getMessage(), e);
        } catch (Exception e) {
            LOG.errorv("Failed to fetch CloudFormation template from {0}: {1}", source, e.getMessage());
            throw new RuntimeException("Failed to fetch CloudFormation template from " + source + ": "
                    + e.getMessage(), e);
        }
    }

    private static final Set<String> ROLLBACK_STARTS = Set.of("ROLLBACK_IN_PROGRESS", "UPDATE_ROLLBACK_IN_PROGRESS",
            "DELETE_IN_PROGRESS");

    private static final Set<String> OPERATION_STARTS = Set.of("CREATE_IN_PROGRESS", "UPDATE_IN_PROGRESS");

    /**
     * The statuses in which {@link #executeTemplate} leaves a nested stack whose resources and Outputs
     * it committed. {@code UPDATE_COMPLETE_CLEANUP_IN_PROGRESS} is one of them: the update is committed,
     * and only the deletion of what it replaced or removed is unfinished.
     *
     * <p>Any other status means the operation failed. A nested stack whose create failed ends in
     * {@code CREATE_FAILED}, and one whose update failed ends in one of the
     * {@code UPDATE_ROLLBACK_*} statuses. This is deliberately an allow-list rather than a
     * deny-list of failure strings: checking for the FAILED strings here would set the parent's
     * resource to {@code CREATE_COMPLETE} although the nested stack's update rolled back.
     */
    private static final Set<String> NESTED_STACK_SUCCESS_STATUSES = Set.of(
            "CREATE_COMPLETE", "UPDATE_COMPLETE", "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS");

    private StackResource executeNestedStack(Stack parentStack, String logicalId, JsonNode props,
                                             CloudFormationTemplateEngine engine,
                                             Map<String, String> inheritedTags, String region,
                                             String accountId, boolean isCreate, boolean refusesReplacement,
                                             StackResource previousResource, ExecutionIdentity identity) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(STACK_TYPE);

        String templateUrl = props != null ? engine.resolve(props.path("TemplateURL")) : null;
        if (templateUrl == null || templateUrl.isBlank()) {
            resource.setStatus("CREATE_FAILED");
            resource.setStatusReason("Missing TemplateURL");
            return resource;
        }

        Stack childStack = previousResource == null || previousResource.getPhysicalId() == null ? null
                : resolveStack(previousResource.getPhysicalId(), region, accountId);
        boolean childCreate = isCreate || childStack == null;
        String childStackName = parentStack.getStackName() + "-" + logicalId;

        // Resolved as a property value: Parameters may be an Fn::If choosing between whole maps,
        // and a value that is AWS::NoValue passes nothing, so the child's Default applies. A list,
        // such as an Fn::GetAZs resolves to, is passed joined with commas, and a null as an empty
        // string, as before.
        Map<String, String> childParams = new LinkedHashMap<>();
        JsonNode parameters = props == null ? null : engine.resolveNodeOmittingNoValue(props.get("Parameters"));
        if (parameters != null && parameters.isObject()) {
            parameters.properties().iterator().forEachRemaining(e -> {
                JsonNode value = e.getValue();
                if (value.isArray()) {
                    List<String> items = new ArrayList<>();
                    value.forEach(item -> items.add(JsonNodes.asText(item)));
                    childParams.put(e.getKey(), String.join(",", items));
                } else {
                    childParams.put(e.getKey(), value.isNull() ? "" : JsonNodes.asText(value));
                }
            });
        }
        Map<String, String> childTags = new LinkedHashMap<>(inheritedTags);
        Map<String, String> ownTags = ProvisionContext.resolveTags(props, "Tags", engine);
        childTags.putAll(ownTags);
        String childTemplate;
        try {
            childTemplate = fetchTemplateFromS3(templateUrl, region);
        } catch (RuntimeException e) {
            if (!childCreate) {
                return unappliedUpdate(previousResource, e.getMessage());
            }
            // As for the refusals below: the resource fails, so the parent rolls back what it made before.
            resource.setStatus("CREATE_FAILED");
            resource.setStatusReason(e.getMessage());
            return resource;
        }
        // CloudFormation creates or updates the child with these values, so the call fails as a
        // CreateStack or UpdateStack would, before the child is created or changed: a parameter
        // without a value, or a Fn::GetStackOutput where the child's template may not hold one
        // (measured: the Child resource fails with the template error, and the parent rolls back). Tags
        // the parent already has are not refused again.
        String childStackId = childCreate ? newStackId(childStackName, region, accountId) : childStack.getStackId();
        StackSettings childSettings;
        try {
            childSettings = nestedSettings(props, engine);
            if (!ownTags.isEmpty()) {
                CfnStackTags.require(childTags);
            }
            if (goesBack(parentStack)) {
                // Rolled back to what it ran with, also when that was deployed before it was checked.
                requireParameterValues(childTemplate, childParams);
            } else {
                if (childCreate || !childTemplate.equals(previousTemplateOf(childStack))) {
                    CloudFormationTemplateRules.requireDeployable(requireValidTemplate(childTemplate));
                }
                requireParameters(childTemplate, childParams, childCreate ? null : childStack);
                Optional<String> changedTypes = childCreate ? Optional.empty()
                        : changedTypes(childStack, childTemplate, childParams, region, accountId);
                if (changedTypes.isPresent()) {
                    return unappliedUpdate(previousResource, changedTypes.get());
                }
            }
            validateGetStackOutputPlacement(childTemplate, childParams, childStackName,
                    childStackId, region, accountId);
        } catch (AwsException e) {
            resource.setStatus("CREATE_FAILED");
            resource.setStatusReason(e.getMessage());
            return resource;
        }

        if (childCreate) {
            childStack = newStack(childStackName, childStackId, region, accountId);
            childStack.setSettings(childSettings);
            childStack.setParentId(parentStack.getStackId());
            childStack.setStatus("CREATE_IN_PROGRESS");
            childStack.setDeploymentMode(parentStack.getDeploymentMode());
            stacks.put(stackKey(accountId, childStackName, region), childStack);
        } else {
            try {
                claimNestedUpdate(childStack, parentStack.getDeploymentMode(), accountId, region);
            } catch (AwsException e) {
                return unappliedUpdate(previousResource, e.getMessage());
            }
        }
        if (!childCreate) {
            childStack.setClientRequestToken(null);
            childStack.setUpcomingSettings(childSettings);
        }
        addEvent(childStack, childStack.getStackName(), childStack.getStackId(),
                STACK_TYPE, childCreate ? "CREATE_IN_PROGRESS" : "UPDATE_IN_PROGRESS", null);

        childStack.setRoleArn(parentStack.getRoleArn());
        capRoles(childStack, parentStack.getDelegatedRoleBoundaryArn(), identity);
        waitConditionSignals.nestedStackStarted(childStack.getStackId(), parentStack.getStackId());
        try {
            executeTemplate(childStack, childTemplate, childTemplate, childParams, childTags,
                    childCreate, region, accountId, identity, null, List.of(), !childCreate, refusesReplacement, true,
                    RollbackSkips.NONE);
        } finally {
            waitConditionSignals.nestedStackEnded(childStack.getStackId());
        }

        resource.setPhysicalId(childStack.getStackId());
        resource.getAttributes().put("Arn", childStack.getStackId());
        childStack.getOutputs().forEach((k, v) -> resource.getAttributes().put("Outputs." + k, v));

        if (NESTED_STACK_SUCCESS_STATUSES.contains(childStack.getStatus())) {
            resource.setStatus("CREATE_COMPLETE");
        } else {
            resource.setStatus("CREATE_FAILED");
            if (childCreate) {
                // This operation created the child, so rolling back or deleting the parent owes it
                // a delete; a child an update only re-applied stays tracked by the prior resource.
                resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            } else if (!"UPDATE_ROLLBACK_COMPLETE".equals(childStack.getStatus())) {
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                        nestedRollbackFailure(childStack));
            }
            String reason = childStack.getStatusReason();
            if (reason == null || reason.isBlank()) {
                reason = "Nested stack " + childStackName + " rolled back or failed with status " + childStack.getStatus();
            } else {
                reason = "Nested stack " + childStackName + " failed: " + reason;
            }
            resource.setStatusReason(reason);
        }

        return resource;
    }

    /** What a nested stack's resource asks of it beside the template, topics none where it names none. */
    private static StackSettings nestedSettings(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode topics = engine.resolveNodeOmittingNoValue(props.get("NotificationARNs"));
        String timeout = engine.resolve(props.path("TimeoutInMinutes"));
        return new StackSettings(topics == null ? List.of() : JsonNodes.asTexts(topics), null,
                timeout == null || timeout.isBlank() ? null : StackSettingsRequest.integer(timeout));
    }

    private void claimNestedUpdate(Stack child, String deploymentMode, String accountId, String region) {
        stacks.compute(stackKey(accountId, child.getStackName(), region), (key, current) -> {
            if (current != child) {
                throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(child.getStackId()), 400);
            }
            String status = reportedStackStatus(current);
            if (deletionPreventsUpdate(status)) {
                throw cannotBeUpdated(child.getStackId(), status);
            }
            current.setDisableRollback(false);
            current.setDeploymentMode(deploymentMode);
            current.setStatus("UPDATE_IN_PROGRESS");
            current.setLastUpdatedTime(now());
            return current;
        });
    }

    /** The stack still has the resource as it was, so the failed update needs no undo. */
    private StackResource unappliedUpdate(StackResource previousResource, String reason) {
        StackResource resource = copyResource(previousResource);
        resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
        resource.setStatus("CREATE_FAILED");
        resource.setStatusReason(reason);
        return resource;
    }

    /** Nothing was made, so the failed create has no physical ID and owes no delete. */
    private static StackResource refusedCreate(StackResource resource, String reason) {
        resource.setStatus("CREATE_FAILED");
        resource.setStatusReason(reason);
        return resource;
    }

    /** Prefixes the keys {@link #recordTemplateUses} keeps, one per resource a definition names. */
    private static final String TEMPLATE_USES_PREFIX = CfnRollback.USES_ATTR_PREFIX + "Resource.";

    /**
     * Keeps, under {@link CfnRollback#USES_ATTR_PREFIX} keys, one key per resource a definition
     * names through {@code Ref}, {@code Fn::GetAtt}, {@code Fn::Sub} or {@code DependsOn}, in place of
     * what an earlier operation kept. Custom resources and nested stacks record these keys during
     * provisioning. When an update removes a resource of any type, cleanup adds dependencies from
     * its previous definition with {@link #addTemplateUses}. For custom resources and nested stacks,
     * whose attributes can be outputs, the keys order deletion before the resources they use.
     * A literal property matching another resource's name does not establish a dependency. The key's
     * logical id decides, and its value, that resource's physical id then, is kept as a record. One
     * provisioned before these keys were kept has none until it changes or an update of its stack
     * commits ({@link #refreshTemplateUses}), so as a leftover before then a custom resource orders
     * by its ServiceToken alone, and a nested stack by its outputs.
     */
    private static void recordTemplateUses(StackResource resource, Set<String> dependencies,
                                           Map<String, String> physicalIds) {
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(TEMPLATE_USES_PREFIX));
        addTemplateUses(resource, dependencies, physicalIds);
    }

    private static void addTemplateUses(StackResource resource, Set<String> dependencies,
                                        Map<String, String> physicalIds) {
        for (String dependency : dependencies) {
            String physicalId = physicalIds.get(dependency);
            if (physicalId != null && !dependency.equals(resource.getLogicalId())) {
                resource.getAttributes().put(TEMPLATE_USES_PREFIX + dependency, physicalId);
            }
        }
    }

    /**
     * Keeps again, as an update commits, what each custom resource and nested stack the template
     * names now names: one whose only change is its {@code DependsOn} is not re-provisioned, so
     * {@link #recordTemplateUses} did not run for it. An update that rolls back never gets here,
     * so the keys from before stay. One whose condition is now false keeps what it was provisioned
     * with: the cleanup about to delete it may fail and leave it held. The update has committed, so
     * a failure here is logged and costs only these keys, not the cleanup that follows.
     */
    private void refreshTemplateUses(Stack stack, JsonNode resources, Map<String, Boolean> conditions,
                                     Map<String, String> physicalIds) {
        if (!resources.isObject()) {
            return;
        }
        try {
            Set<String> templateIds = new LinkedHashSet<>();
            resources.propertyNames().iterator().forEachRemaining(templateIds::add);
            for (String logicalId : templateIds) {
                JsonNode definition = resources.get(logicalId);
                String type = JsonNodes.asText(definition.path("Type"));
                String condition = JsonNodes.asText(definition.path("Condition"), null);
                StackResource resource = stack.getResources().get(logicalId);
                if (resource == null || (condition != null && !conditions.getOrDefault(condition, false))) {
                    continue;
                }
                if (STACK_TYPE.equals(type) || dispatcher.isCustomResourceType(type)) {
                    recordTemplateUses(resource, collectResourceDependencies(definition, templateIds, conditions),
                            physicalIds);
                } else {
                    // A failed removal may have kept dependencies from an older definition.
                    resource.getAttributes().keySet().removeIf(key -> key.startsWith(TEMPLATE_USES_PREFIX));
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv("Stack {0} keeps the uses its resources recorded before this update: {1}",
                    stack.getStackName(), e.getMessage());
        }
    }

    /** Keeps with each resource an update removes what its former definition used, which orders its deletion. */
    private static void keepRemovedUses(Stack stack, Map<String, Set<String>> removedUses,
                                        Map<String, String> physicalIds) {
        removedUses.forEach((id, uses) -> {
            StackResource removed = stack.getResources().get(id);
            if (removed != null) {
                addTemplateUses(removed, uses, physicalIds);
            }
        });
    }

    /** Puts back the {@link #recordTemplateUses} keys a resource held before an update now rolled back. */
    private static void restoreTemplateUses(StackResource resource, StackResource previous) {
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(TEMPLATE_USES_PREFIX));
        previous.getAttributes().forEach((key, value) -> {
            if (key.startsWith(TEMPLATE_USES_PREFIX)) {
                resource.getAttributes().put(key, value);
            }
        });
    }

    private static String newStackId(String stackName, String region, String accountId) {
        return AwsArnUtils.Arn.of("cloudformation", region, accountId, CloudFormationResourceType.STACK.prefix() + stackName + "/" + UUID.randomUUID()).toString();
    }

    private Stack newStack(String stackName, String stackId, String region, String accountId) {
        Stack stack = new Stack();
        stack.setStackName(stackName);
        stack.setRegion(region);
        stack.setAccountId(accountId);
        stack.setStatus("REVIEW_IN_PROGRESS");
        stack.setStackId(stackId);
        stack.setCreationTime(now());
        return stack;
    }

    private void addEvent(Stack stack, String logicalId, String physicalId,
                          String resourceType, String status, String reason) {
        StackEvent event = recordEvent(stack, logicalId, physicalId, resourceType, status, reason);
        publish(stack, event);
        if (ofTheStackItself(stack, event) && !status.endsWith("_IN_PROGRESS")) {
            // One that completed has taken them over by now, and any other changes none of the stack's.
            stack.setUpcomingSettings(null);
        }
    }

    /** Whether a record is a stack's own: a parent's record of a nested stack has the resource's logical id. */
    private static boolean ofTheStackItself(Stack stack, StackEvent event) {
        return stack.getStackName().equals(event.getLogicalResourceId())
                && stack.getStackId().equals(event.getPhysicalResourceId());
    }

    /**
     * Records the event without sending it to the bus or the stack's topics. The status an operation starts with is
     * recorded under the stack's lock before the operation is submitted, and the executor may refuse
     * it; the operation then sends that status as its first act, so a rule never sees a start that
     * does not run.
     */
    private StackEvent recordEvent(Stack stack, String logicalId, String physicalId,
                                   String resourceType, String status, String reason) {
        StackEvent event = newEvent(stack, logicalId, physicalId, resourceType, status, reason);
        StackOperations.record(stack, event, ofTheStackItself(stack, event));
        return event;
    }

    private StackEvent newEvent(Stack stack, String logicalId, String physicalId,
                                String resourceType, String status, String reason) {
        StackEvent event = new StackEvent();
        event.setTimestamp(now());
        event.setStackId(stack.getStackId());
        event.setStackName(stack.getStackName());
        event.setClientRequestToken(stack.getClientRequestToken());
        event.setLogicalResourceId(logicalId);
        event.setPhysicalResourceId(physicalId);
        event.setResourceType(resourceType);
        event.setResourceStatus(status);
        event.setResourceStatusReason(reason);
        return event;
    }

    /** Sends a recorded event to the topics of the stack, and one of the stack itself to the bus. */
    private void publish(Stack stack, StackEvent event) {
        if (eventPublisher != null && ofTheStackItself(stack, event)) {
            eventPublisher.stackStatusChanged(stack, ownerAccount(stack), event.getResourceStatus(),
                    event.getResourceStatusReason());
        }
        notifyTopics(stack, event, notificationTopics(stack), operationCaller(ownerAccount(stack), stack.getRegion()));
    }

    private void notifyTopics(Stack stack, StackEvent event, Collection<String> topics, ExecutionIdentity identity) {
        if (notifications != null && !topics.isEmpty()) {
            notifications.send(List.copyOf(topics), stack, event, ofTheStackItself(stack, event), ownerAccount(stack),
                    identity);
        }
    }

    /**
     * The topics an event goes to now: the stack's and, while an update runs, those the update gives. Its last event
     * goes to the latter alone, which the stack has by then.
     */
    private static Set<String> notificationTopics(Stack stack) {
        Set<String> topics = new LinkedHashSet<>();
        for (StackSettings settings : Arrays.asList(stack.getSettings(), stack.getUpcomingSettings())) {
            if (settings != null && settings.notificationArns() != null) {
                topics.addAll(settings.notificationArns());
            }
        }
        return topics;
    }

    private Stack getStackOrThrow(String stackNameOrArn, String region) {
        return getStackOrThrow(stackNameOrArn, region, currentAccount());
    }

    private Stack getStackOrThrow(String stackNameOrArn, String region, String accountId) {
        Stack stack = resolveStack(stackNameOrArn, region, accountId);
        if (stack == null) {
            throw new AwsException("ValidationError",
                    "Stack with id " + stackNameOrArn + " does not exist", 400);
        }
        return stack;
    }

    private Stack resolveStackForDescribe(String stackNameOrArn, String region) {
        return resolveStackForDescribe(stackNameOrArn, region, currentAccount());
    }

    private Stack resolveStackForDescribe(String stackNameOrArn, String region, String accountId) {
        Stack stack = resolveStack(stackNameOrArn, region, accountId);
        if (stack != null) {
            return stack;
        }
        return resolveDeletedStack(stackNameOrArn, region, accountId);
    }

    private Stack resolveDeletedStack(String stackNameOrArn, String region, String accountId) {
        if (AwsArnUtils.isArn(stackNameOrArn)) {
            DeletedStackEntry deleted = deletedStacks.get(stackNameOrArn);
            if (deleted != null) {
                if (deleted.isExpired(now())) {
                    deletedStacks.remove(stackNameOrArn, deleted);
                    return null;
                }
                if (accountId.equals(ownerAccount(deleted.stack()))
                        && region.equals(deleted.stack().getRegion())) {
                    return deleted.stack();
                }
            }
        }
        return null;
    }

    private Instant now() {
        return Instant.now(clock);
    }

    private void purgeExpiredDeletedStacks() {
        Instant current = now();
        deletedStacks.entrySet().removeIf(entry -> entry.getValue().isExpired(current));
    }

    /** For how long a deleted stack, or stack set, is still told of. */
    Duration deletedStackRetention() {
        return Duration.ofSeconds(config.services().cloudformation().deletedStackRetentionSeconds());
    }

    private record DeletedStackEntry(Stack stack, Instant expiresAt) {
        private boolean isExpired(Instant now) {
            return now.isAfter(expiresAt);
        }
    }

    /**
     * Resolves a changeset name from either a short name or a full ARN.
     * The AWS CLI passes the full ARN (arn:aws:cloudformation:…:changeSet/<name>/<uuid>)
     * when referencing a changeset by the ID returned from CreateChangeSet.
     */
    private String resolveChangeSetName(String changeSetNameOrArn, String region, String accountId) {
        if (!AwsArnUtils.looksLikeArn(changeSetNameOrArn)) {
            return changeSetNameOrArn;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(changeSetNameOrArn);
            if (!accountId.equals(arn.accountId()) || !region.equals(arn.region())) {
                throw new AwsException("ValidationError",
                        "Change set " + changeSetNameOrArn + " does not belong to this account or region", 400);
            }
            String resource = arn.resource();
            String[] parts = resource.split("/");
            if (parts.length >= 2 && CloudFormationResourceType.CHANGE_SET.stem().equals(parts[0])) {
                return parts[1];
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationError",
                    "Invalid change set ARN: " + changeSetNameOrArn, 400);
        }
        throw new AwsException("ValidationError",
                "Invalid change set ARN: " + changeSetNameOrArn, 400);
    }

    private Stack getStackForChangeSet(String stackNameOrArn, String changeSetNameOrArn,
                                       String region, String accountId) {
        if (stackNameOrArn != null && !stackNameOrArn.isBlank()) {
            return getStackOrThrow(stackNameOrArn, region, accountId);
        }
        if (!AwsArnUtils.looksLikeArn(changeSetNameOrArn)) {
            throw new AwsException("ValidationError", "StackName is required when ChangeSetName is not an ARN", 400);
        }
        Stack stack = findStackForChangeSetArn(changeSetNameOrArn, region, accountId);
        if (stack == null) {
            throw changeSetNotFound(changeSetNameOrArn);
        }
        return stack;
    }

    /** By the code that the SDKs read as a {@code ChangeSetNotFoundException}. */
    private static AwsException changeSetNotFound(String changeSetNameOrArn) {
        return new AwsException("ChangeSetNotFound", "ChangeSet [" + changeSetNameOrArn + "] does not exist", 404);
    }

    /** The stack holding the change set {@code changeSetArn} names, or {@code null}. */
    private Stack findStackForChangeSetArn(String changeSetArn, String region, String accountId) {
        // A change-set ARN contains its name and UUID, but not its stack name. Search only
        // stacks in the caller's account and region, and match the complete ARN so another
        // stack's change set with the same short name cannot be selected accidentally.
        String changeSetName = resolveChangeSetName(changeSetArn, region, accountId);
        for (Stack stack : stacks.values()) {
            if (accountId.equals(ownerAccount(stack)) && region.equals(stack.getRegion())) {
                ChangeSet changeSet = stack.getChangeSets().get(changeSetName);
                if (changeSet != null && changeSetArn.equals(changeSet.getChangeSetId())) {
                    return stack;
                }
            }
        }
        return null;
    }

    private ChangeSet getChangeSetOrThrow(Stack stack, String changeSetNameOrArn,
                                          String region, String accountId) {
        ChangeSet changeSet = findChangeSet(stack, changeSetNameOrArn, region, accountId);
        if (changeSet == null) {
            throw changeSetNotFound(changeSetNameOrArn);
        }
        return changeSet;
    }

    private ChangeSet findChangeSet(Stack stack, String changeSetNameOrArn,
                                    String region, String accountId) {
        ChangeSet changeSet = stack.getChangeSets().get(
                resolveChangeSetName(changeSetNameOrArn, region, accountId));
        if (changeSet == null || (AwsArnUtils.isArn(changeSetNameOrArn)
                && !changeSetNameOrArn.equals(changeSet.getChangeSetId()))) {
            return null;
        }
        return changeSet;
    }

    /**
     * Reads the output a {@code Fn::GetStackOutput} names, as DescribeStacks does in the
     * referenced account and Region: the consuming stack's account, or the account of
     * {@code roleArn}, a role CloudFormation has to be able to assume, which
     * {@link GetStackOutputRoleAuthorizer} decides. The failures carry the messages AWS reports for
     * them: STS's or DescribeStacks' AccessDenied for the role, DescribeStacks' ValidationError for a
     * missing stack, and a template error for a missing output.
     */
    private String resolveStackOutput(String accountId, String stackName, String outputName,
                                      String region, String roleArn, ExecutionIdentity identity) {
        String partition = AwsRegions.partitionFor(region);
        String ownerAccount = roleArn == null ? accountId
                : stackOutputRoles.assume(roleArn, identity, region, partition);
        // CloudFormation hands the stack name to DescribeStacks as written, a dynamic reference
        // included (it resolves none inside Fn::GetStackOutput), and DescribeStacks validates it.
        if (!STACK_NAME.matcher(stackName).matches()) {
            throw new AwsException("ValidationError", CloudFormationTemplateEngine.sdkErrorMessage(
                    "1 validation error detected: Value '" + stackName + "' at 'stackName' failed to satisfy"
                            + " constraint: Member must satisfy regular expression pattern: "
                            + STACK_NAME.pattern(),
                    "AmazonCloudFormation", 400, "ValidationError"), 400);
        }
        Stack referenced = resolveStack(stackName, region, ownerAccount);
        if (referenced == null) {
            throw new AwsException("ValidationError", CloudFormationTemplateEngine.sdkErrorMessage(
                    "Stack with id " + stackName + " does not exist", "AmazonCloudFormation", 400,
                    "ValidationError"), 400);
        }
        if (roleArn != null) {
            stackOutputRoles.requireDescribeStacks(roleArn, referenced.getStackId(), partition);
        } else {
            stackOutputRoles.requireDescribeStacks(identity, referenced.getStackId());
        }
        String value = referenced.outputsSnapshot().get(outputName);
        if (value == null) {
            throw new AwsException("ValidationError", "TemplateError: Fn::GetStackOutput references output "
                    + outputName + " from stack " + stackName
                    + ", but this output was not found. The output may have been deleted.", 400);
        }
        return value;
    }

    /**
     * ValidateTemplate's check of a template: one that is no template, the null values AWS refuses
     * there, a {@code Default} that its own parameter does not take, the logical IDs it reads or its
     * resources depend on without the template declaring them, and a dependency cycle no condition
     * opens. None needs a parameter value, so each is refused as CreateStack refuses it.
     */
    public void validateTemplate(String templateBody, String templateUrl, String region) {
        String resolvedBody = resolveTemplateBody(templateBody, templateUrl, region);
        if (resolvedBody == null) {
            return;
        }
        JsonNode template = requireValidTemplate(resolvedBody);
        ParameterConstraints.violated(declaredParameters(template), resolveDefaultParameters(template, null),
                        ParameterConstraints.Deployed.NOTHING, false)
                .ifPresent(refusal -> {
                    throw refusal;
                });
        JsonNode resources = resourcesCheckedAsSubmitted(template);
        if (resources != null) {
            requireDeclaredReadTargets(template, resources);
            // Reported with the reads above, unless a Transform left those to its macro.
            requireDefinedDependencies(resources);
            requireNoUnconditionalCycle(resources);
        }
    }

    /**
     * The checks ValidateTemplate, CreateStack, UpdateStack, CreateChangeSet, CreateStackSet and
     * UpdateStackSet make of a template before anything is created or kept: a body that is no
     * template ({@link #readTemplate}), then its null values ({@link #requireNoNullValues}), then its
     * shape ({@link CloudFormationTemplateRules}).
     */
    JsonNode requireValidTemplate(String templateBody) {
        JsonNode template = readTemplateWithoutNulls(templateBody);
        CloudFormationTemplateRules.require(template);
        return template;
    }

    /** A template that a stack has already is not held to rules that may not have been checked when it was deployed. */
    private JsonNode readTemplateWithoutNulls(String templateBody) {
        JsonNode template = readTemplate(templateBody);
        requireNoNullValues(template);
        return template;
    }

    /**
     * Refuses a template that holds a null value anywhere, as AWS does when ValidateTemplate,
     * CreateStack, UpdateStack or CreateChangeSet is requested, before anything is created
     * (measured, eu-west-1, 2026-10-20): ValidationError "[path] 'null' values are not allowed in
     * templates", naming the first null in document order. Below a resource's Properties the path
     * says Type where Properties would be, as AWS's does; a null Properties is named as it is.
     */
    private static void requireNoNullValues(JsonNode parsed) {
        if (parsed == null || parsed.isNull()) {
            // Measured: a template that is null as a whole ("null", "~") lacks its resources first.
            throw new AwsException("ValidationError",
                    "Template format error: At least one Resources member must be defined.", 400);
        }
        String path = firstNullPath(parsed, "", false);
        if (path != null) {
            throw new AwsException("ValidationError",
                    "[" + path + "] 'null' values are not allowed in templates", 400);
        }
    }

    private static String firstNullPath(JsonNode node, String path, boolean isResource) {
        if (node.isNull()) {
            return path;
        }
        if (node.isObject()) {
            boolean childIsResource = "/Resources".equals(path);
            for (Map.Entry<String, JsonNode> member : node.properties()) {
                String name = isResource && "Properties".equals(member.getKey()) && !member.getValue().isNull()
                        ? "Type" : member.getKey();
                String found = firstNullPath(member.getValue(), path + "/" + name, childIsResource);
                if (found != null) {
                    return found;
                }
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                String found = firstNullPath(node.get(i), path + "/" + i, false);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * The places AWS refuses {@code Fn::GetStackOutput} when the stack operation is requested,
     * before anything runs (measured, eu-west-1, 2026-10-04 and 2026-10-17): anywhere in the
     * Conditions section, inside an {@code Fn::ImportValue}, and in an output's
     * {@code Export.Name}, neither of which may depend on another stack. A nested stack's template
     * is checked when the child is created, and the child's resource fails with the same message.
     */
    private void validateGetStackOutputPlacement(String templateBody, Map<String, String> params,
                                                 String stackName, String stackId, String region,
                                                 String accountId) {
        JsonNode parsed;
        try {
            parsed = parseTemplate(templateBody);
        } catch (Exception e) {
            // As validateResourceDependencies: a template that does not parse fails where it is
            // processed, with the parser's error.
            LOG.debugv("Skipping Fn::GetStackOutput placement validation; template did not parse: {0}",
                    e.getMessage());
            return;
        }
        JsonNode template;
        try {
            // The rules hold for the template as processed: an AWS::Include fragment can carry it.
            template = mergeAwsIncludes(parsed, params, region, accountId, stackName, stackId);
        } catch (AwsException e) {
            // A fragment that cannot be read fails the operation as the transform does, where the
            // includes are processed; the request itself is not refused for it on AWS.
            LOG.debugv("Skipping Fn::GetStackOutput placement validation; an AWS::Include failed: {0}",
                    e.getMessage());
            return;
        }
        if (CloudFormationTemplateEngine.containsGetStackOutput(template.path("Conditions"))) {
            throw new AwsException("ValidationError",
                    "Template error: Cannot use Fn::GetStackOutput in Conditions.", 400);
        }
        if (template.findValues("Fn::ImportValue").stream()
                .anyMatch(CloudFormationTemplateEngine::containsGetStackOutput)) {
            throw new AwsException("ValidationError", "Template error: the attribute in Fn::ImportValue must not"
                    + " depend on any resources, imported values, or Fn::GetAZs", 400);
        }
        for (Map.Entry<String, JsonNode> output : template.path("Outputs").properties()) {
            if (CloudFormationTemplateEngine.containsGetStackOutput(output.getValue().path("Export").path("Name"))) {
                throw new AwsException("ValidationError", "Template format error: Output " + output.getKey()
                        + " is malformed.  The Name field of Export must not depend on any resources, imported"
                        + " values, or Fn::GetAZs.", 400);
            }
        }
        requireGetStackOutputArguments(template);
    }

    /**
     * Refuses a {@code Fn::GetStackOutput} without the map of parameters it takes, or without its
     * StackName or OutputName, when the stack operation is requested, with the messages AWS gives
     * (measured, eu-west-1, 2026-10-16). A value of the wrong type is DescribeStacks' to refuse.
     */
    private static void requireGetStackOutputArguments(JsonNode template) {
        for (JsonNode arguments : template.findValues("Fn::GetStackOutput")) {
            if (!arguments.isObject()) {
                throw new AwsException("ValidationError",
                        "TemplateError: Fn::GetStackOutput requires a map of named parameters", 400);
            }
            for (String required : List.of("StackName", "OutputName")) {
                if (!arguments.has(required)) {
                    throw new AwsException("ValidationError", "GetStackOutput: " + required + " is required", 400);
                }
            }
            // findValues does not look inside what it found; a parameter may hold another reference.
            requireGetStackOutputArguments(arguments);
        }
    }

    /**
     * Resolves a live stack by name or ARN. An ARN is a stack id and resolves only to the stack
     * carrying that exact id, never to a newer stack that reused the name.
     */
    private Stack resolveStack(String stackNameOrArn, String region) {
        return resolveStack(stackNameOrArn, region, currentAccount());
    }

    private Stack resolveStack(String stackNameOrArn, String region, String accountId) {
        // Try direct name lookup first (fast path)
        Stack stack = stacks.get(stackKey(accountId, stackNameOrArn, region));
        if (stack != null) {
            return stack;
        }

        // If input looks like an ARN, extract the stack name and retry
        if (AwsArnUtils.isArn(stackNameOrArn)) {
            try {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(stackNameOrArn);
                if (!accountId.equals(arn.accountId()) || !region.equals(arn.region())) {
                    return null;
                }
            } catch (IllegalArgumentException e) {
                return null;
            }
            String extractedName = extractStackNameFromArn(stackNameOrArn);
            if (extractedName != null) {
                stack = stacks.get(stackKey(accountId, extractedName, region));
                // A stack id names one stack: a live stack that reused the name is a different
                // stack, so the id resolves to it only when the ids match.
                if (stack != null && stackNameOrArn.equals(stack.getStackId())) {
                    return stack;
                }
            }
            // Fallback: scan by stackId in case the ARN format is unexpected
            for (Stack s : stacks.values()) {
                if (accountId.equals(ownerAccount(s)) && stackNameOrArn.equals(s.getStackId())) {
                    return s;
                }
            }
        }
        return null;
    }

    /**
     * Extracts the stack name from a CloudFormation stack ARN.
     * Expected format: {@code arn:aws:cloudformation:REGION:ACCOUNT:stack/STACK_NAME/UUID}
     */
    private static String extractStackNameFromArn(String arn) {
        try {
            // resource is "stack/<name>/<uuid>"; split on "/" to get the name
            String resource = AwsArnUtils.parse(arn).resource();
            if (!resource.startsWith(CloudFormationResourceType.STACK.prefix())) {
                return null;
            }
            String afterStack = resource.substring(CloudFormationResourceType.STACK.prefix().length());
            int slash = afterStack.indexOf('/');
            return slash > 0 ? afterStack.substring(0, slash) : afterStack;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private List<String> topologicalSort(JsonNode resources, Map<String, Boolean> conditions) {
        requireDefinedDependencies(resources);

        // A resource left unsorted is in a dependency cycle or depends on one, so no creation
        // order exists; AWS rejects such a template instead of creating it in an arbitrary order.
        CreationOrder order = creationOrder(resources, conditions);
        if (!order.circular().isEmpty()) {
            throw circularDependencyError(order.circular());
        }
        return order.sorted();
    }

    /** What each resource of {@code order}, a creation order, waits for before it starts. */
    private Map<String, Set<String>> creationDependencies(JsonNode resources, List<String> order,
                                                          Map<String, Boolean> conditions,
                                                          PreviousDeployment previous) {
        Set<String> ids = new LinkedHashSet<>(order);
        Map<String, Set<String>> dependencies = new HashMap<>();
        Set<String> earlier = new LinkedHashSet<>();
        for (String id : order) {
            Set<String> needs = collectResourceDependencies(resources.get(id), ids, conditions);
            if (isBasePathMapping(resources.get(id))) {
                // The stage it names by a literal, which the order puts first without a dependency.
                earlier.stream().filter(stage -> isMappingsStage(resources.get(id), resources.get(stage)))
                        .forEach(needs::add);
            }
            dependencies.put(id, needs);
            earlier.add(id);
        }
        addImpliedDependencies(resources, dependencies);
        awaitPoliciesOfPreviousTargets(resources, order, previous, dependencies);
        return dependencies;
    }

    /**
     * Has the policies of a type that may be for one target written one after another. Each then knows what the others
     * wrote, and a rollback, which goes the other way, puts back what was there before each.
     */
    private static void awaitPoliciesOfOneTarget(JsonNode resources, Map<String, Set<String>> dependencies) {
        Map<String, List<String>> earlierOfType = new HashMap<>();
        for (String policy : resources.propertyNames()) {
            String type = JsonNodes.asText(resources.path(policy).path("Type"), "");
            if (dependencies.containsKey(policy) && POLICY_TARGETS.containsKey(type)) {
                List<String> earlier = earlierOfType.computeIfAbsent(type, none -> new ArrayList<>());
                JsonNode properties = resources.path(policy).path("Properties");
                earlier.stream()
                        .filter(other -> mayBeForOneTarget(resources, type, resources.path(other).path("Properties"),
                                properties))
                        .filter(other -> !dependsOn(dependencies, other, policy))
                        .forEach(dependencies.get(policy)::add);
                earlier.add(policy);
            }
        }
    }

    /**
     * Has a policy wait for each one before it in {@code order} with which it may share a target by what either had
     * before the update. A policy that leaves a target looks whether another has it, and must not take off what that
     * one is writing.
     */
    private static void awaitPoliciesOfPreviousTargets(JsonNode resources, List<String> order,
                                                       PreviousDeployment previous,
                                                       Map<String, Set<String>> dependencies) {
        Map<String, Map<String, List<JsonNode>>> earlierOfType = new HashMap<>();
        for (String policy : order) {
            String type = JsonNodes.asText(resources.path(policy).path("Type"), "");
            if (!POLICY_TARGETS.containsKey(type)) {
                continue;
            }
            List<JsonNode> properties = new ArrayList<>(List.of(resources.path(policy).path("Properties")));
            JsonNode before = previous.resources().path(policy);
            if (type.equals(JsonNodes.asText(before.path("Type"), ""))) {
                properties.add(before.path("Properties"));
            }
            JsonNode left = previous.left().path(policy);
            if (!left.isMissingNode()) {
                properties.add(left);
            }
            Map<String, List<JsonNode>> earlier = earlierOfType.computeIfAbsent(type, none -> new LinkedHashMap<>());
            earlier.forEach((other, others) -> {
                if (properties.stream().anyMatch(one -> others.stream()
                        .anyMatch(two -> mayBeForOneTarget(resources, type, one, two)))) {
                    dependencies.get(policy).add(other);
                }
            });
            earlier.put(policy, properties);
        }
    }

    /**
     * False when the properties of two policies show that they have no target in common, or policies of two names there.
     */
    private static boolean mayBeForOneTarget(JsonNode resources, String type, JsonNode one, JsonNode two) {
        JsonNode name = one.path("PolicyName");
        JsonNode otherName = two.path("PolicyName");
        if (!name.equals(otherName) && isPlainName(name) && isPlainName(otherName)) {
            return false;
        }
        Map<String, String> targets = POLICY_TARGETS.get(type);
        if (targets.keySet().stream().noneMatch(one::has) || targets.keySet().stream().noneMatch(two::has)) {
            // An intrinsic gives the properties.
            return true;
        }
        return targets.entrySet().stream().anyMatch(target -> values(one.path(target.getKey()))
                .anyMatch(value -> values(two.path(target.getKey()))
                        .anyMatch(another -> mayBeOneTarget(resources, target.getValue(), value, another))));
    }

    /** The entries of a list, or the one value: a target, or what gives the whole list. */
    private static Stream<JsonNode> values(JsonNode value) {
        return value.isArray() ? value.valueStream() : value.isMissingNode() ? Stream.of() : Stream.of(value);
    }

    /** False for two names, and for two resources of the template that are of the target's type. */
    private static boolean mayBeOneTarget(JsonNode resources, String targetType, JsonNode one, JsonNode two) {
        return one.equals(two) || !(isPlainName(one) && isPlainName(two))
                && !(isRefTo(resources, one, targetType) && isRefTo(resources, two, targetType));
    }

    private static boolean isPlainName(JsonNode value) {
        return value.isString() && !value.asString().contains("{{resolve:");
    }

    private static boolean isRefTo(JsonNode resources, JsonNode value, String type) {
        return isType(resources, JsonNodes.asText(value.path("Ref"), ""), type);
    }

    private static void addImpliedDependencies(JsonNode resources, Map<String, Set<String>> dependencies) {
        awaitInternetGateways(resources, dependencies);
        awaitConfigurationRecorders(resources, dependencies);
        awaitPoliciesOfOneTarget(resources, dependencies);
    }

    /**
     * Lets each delivery channel wait for the template's configuration recorder, which it needs. AWS makes both at the
     * same time, as the recorder starts only once there is a delivery channel, so templates name no dependency.
     */
    private static void awaitConfigurationRecorders(JsonNode resources, Map<String, Set<String>> dependencies) {
        for (Map.Entry<String, Set<String>> entry : dependencies.entrySet()) {
            String channel = entry.getKey();
            if (isType(resources, channel, DELIVERY_CHANNEL_TYPE)) {
                dependencies.keySet().stream().filter(id -> isType(resources, id, CONFIGURATION_RECORDER_TYPE))
                        .filter(recorder -> !dependsOn(dependencies, recorder, channel))
                        .forEach(entry.getValue()::add);
            }
        }
    }

    /**
     * Lets each public NAT gateway wait for the internet gateway of its VPC when the template attaches one and does not
     * say that the NAT gateway needs it. AWS creates a NAT gateway in the background and looks for the internet gateway
     * only then, so such a template works there, while Floci refuses a NAT gateway without one at once. An attachment
     * that itself waits for the NAT gateway stays behind it.
     */
    private static void awaitInternetGateways(JsonNode resources, Map<String, Set<String>> dependencies) {
        List<String> attachments = dependencies.keySet().stream()
                .filter(id -> isType(resources, id, "AWS::EC2::VPCGatewayAttachment")
                        && resources.path(id).path("Properties").has("InternetGatewayId"))
                .toList();
        if (attachments.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Set<String>> entry : dependencies.entrySet()) {
            String natGateway = entry.getKey();
            if (!isType(resources, natGateway, "AWS::EC2::NatGateway") || "private".equalsIgnoreCase(JsonNodes.asText(
                    resources.path(natGateway).path("Properties").path("ConnectivityType"), null))) {
                continue;
            }
            Set<String> vpcs = new HashSet<>(entry.getValue());
            entry.getValue().stream().filter(id -> isType(resources, id, "AWS::EC2::Subnet"))
                    .forEach(subnet -> vpcs.addAll(dependencies.getOrDefault(subnet, Set.of())));
            vpcs.removeIf(id -> !isType(resources, id, "AWS::EC2::VPC"));
            for (String attachment : attachments) {
                if (!Collections.disjoint(vpcs, dependencies.get(attachment))
                        && !dependencyClosure(attachment, dependencies).contains(natGateway)) {
                    entry.getValue().add(attachment);
                }
            }
        }
    }

    private static boolean isType(JsonNode resources, String logicalId, String type) {
        return type.equals(JsonNodes.asText(resources.path(logicalId).path("Type"), null));
    }

    private int maxConcurrentResources() {
        return config == null || config.services() == null ? 1 : config.services().cloudformation().maxConcurrentResources();
    }

    /**
     * Refuses a template whose resources depend on each other in a cycle no condition opens: one
     * of resources with no {@code Condition}, closed by {@code DependsOn} targets and by reads
     * outside every {@code Fn::If}. ValidateTemplate is given no parameter values to resolve the
     * conditions with, so any other cycle is left to the stack operations, which are given them.
     */
    private void requireNoUnconditionalCycle(JsonNode resources) {
        ObjectNode unconditional = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> entry : resources.properties()) {
            if (!entry.getValue().has("Condition")) {
                unconditional.set(entry.getKey(), withoutIfBranches(entry.getValue()));
            }
        }
        Set<String> circular = creationOrder(unconditional, Map.of()).circular();
        if (!circular.isEmpty()) {
            throw circularDependencyError(circular);
        }
    }

    private static AwsException circularDependencyError(Set<String> circular) {
        return new AwsException("ValidationError",
                "Circular dependency between resources: [" + String.join(", ", circular) + "]", 400);
    }

    private void requireDefinedDependencies(JsonNode resources) {
        Set<String> undefined = undefinedExplicitDependencies(resources);
        if (!undefined.isEmpty()) {
            throw unresolvedDependenciesError(undefined);
        }
    }

    /** The {@code DependsOn} targets that name no resource of the template, in the order it lists them. */
    private static Set<String> undefinedExplicitDependencies(JsonNode resources) {
        Set<String> undefined = new LinkedHashSet<>();
        for (JsonNode resource : resources) {
            collectExplicitDependencies(resource, undefined);
        }
        undefined.removeAll(resources.propertyNames());
        return undefined;
    }

    /**
     * Refuses a template whose resources read a logical ID it does not declare, whichever branch of
     * an {@code Fn::If} holds the read and whatever the resource's own condition: CloudFormation
     * checks the names before it evaluates anything. A {@code Ref} or a plain {@code Fn::Sub}
     * variable may name a resource, a parameter or a pseudo parameter and is reported with the
     * undefined {@code DependsOn} targets; an {@code Fn::GetAtt} and a {@code Fn::Sub} variable
     * with an attribute must name a resource, and each has its own error. Of {@code Outputs} only
     * the {@code Fn::GetAtt}s are checked, against the same rule. A macro may declare what the
     * submitted template only reads, so a template with a {@code Transform} is not checked.
     */
    private void requireDeclaredReadTargets(JsonNode template, JsonNode resources) {
        if (template.has("Transform")) {
            return;
        }
        Set<String> resourceIds = new HashSet<>(resources.propertyNames());
        Set<String> referable = new HashSet<>(resourceIds);
        JsonNode parameters = template.path("Parameters");
        if (parameters.isObject()) {
            referable.addAll(parameters.propertyNames());
        }
        Set<String> unresolved = undefinedExplicitDependencies(resources);
        Set<String> undefinedGetAtt = new LinkedHashSet<>();
        Set<String> invalidSubAttributes = new LinkedHashSet<>();
        for (JsonNode resource : resources) {
            visitResourceReads(resource.path("Properties"), null, true, (id, getAtt, subAttribute) -> {
                // An operand that is not a name is malformed, which the execution path reports.
                if (id == null || id.isBlank()) {
                    return;
                }
                if (getAtt != null) {
                    if (!resourceIds.contains(id)) {
                        undefinedGetAtt.add(id);
                    }
                } else if (subAttribute != null) {
                    if (!resourceIds.contains(id)) {
                        invalidSubAttributes.add(id + "." + subAttribute);
                    }
                } else if (!CloudFormationTemplateEngine.isPseudoParameter(id) && !referable.contains(id)) {
                    unresolved.add(id);
                }
            });
        }
        for (JsonNode output : template.path("Outputs")) {
            visitResourceReads(output, null, true, (id, getAtt, subAttribute) -> {
                if (getAtt != null && id != null && !id.isBlank() && !resourceIds.contains(id)) {
                    undefinedGetAtt.add(id);
                }
            });
        }
        if (!unresolved.isEmpty()) {
            throw unresolvedDependenciesError(unresolved);
        }
        if (!undefinedGetAtt.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Template error: instance of Fn::GetAtt references undefined resource "
                            + undefinedGetAtt.iterator().next(), 400);
        }
        if (!invalidSubAttributes.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Template error: instance of Fn::Sub references invalid resource attribute "
                            + invalidSubAttributes.iterator().next(), 400);
        }
    }

    /**
     * The template's resources, dependencies first, and those in a dependency cycle. Resources in or
     * depending on a cycle are still placed in {@code sorted}, each cycle after the cycles it depends
     * on, so every dependency outside a cycle keeps its order.
     */
    private record CreationOrder(List<String> sorted, Set<String> circular, Map<String, Set<String>> dependencies) {
    }

    private CreationOrder creationOrder(JsonNode resources, Map<String, Boolean> conditions) {
        Set<String> allIds = new LinkedHashSet<>();
        resources.propertyNames().iterator().forEachRemaining(allIds::add);

        Map<String, Set<String>> dependencies = new HashMap<>();
        Map<String, Set<String>> needed = new HashMap<>();
        Set<String> activeIds = new LinkedHashSet<>();
        for (String logicalId : allIds) {
            JsonNode resDef = resources.get(logicalId);
            String condition = JsonNodes.asText(resDef.path("Condition"), null);
            if (condition == null || conditions.getOrDefault(condition, false)) {
                activeIds.add(logicalId);
            }
            dependencies.put(logicalId, collectResourceDependencies(resDef, allIds, conditions));
            needed.put(logicalId, collectNeededDependencies(resDef, allIds, conditions));
        }

        // AWS rejects a template whose created resources depend on a resource excluded by a false
        // condition rather than silently skipping the dependent (verified against real
        // CloudFormation: CreateStack fails synchronously with "Unresolved resource dependencies").
        // Fn::If-guarded references are safe because collectDependencies only walks the selected
        // branch, so a false-branch reference is never recorded as a dependency. What only Metadata
        // reads is not refused: no source of AWS says that CloudFormation does.
        Set<String> unresolved = unresolvedConditionDependencies(activeIds, allIds, needed);
        if (!unresolved.isEmpty()) {
            throw unresolvedDependenciesError(unresolved);
        }
        dependencies.keySet().retainAll(activeIds);
        addImpliedDependencies(resources, dependencies);
        return orderByDependencies(resources, activeIds, dependencies);
    }

    private static CreationOrder orderByDependencies(JsonNode resources, Set<String> activeIds,
                                                    Map<String, Set<String>> dependencies) {
        Map<String, Integer> inDegree = new HashMap<>();
        for (String id : activeIds) {
            inDegree.put(id, 0);
        }
        for (Map.Entry<String, Set<String>> entry : dependencies.entrySet()) {
            for (String dep : entry.getValue()) {
                if (inDegree.containsKey(dep)) {
                    inDegree.put(entry.getKey(), inDegree.get(entry.getKey()) + 1);
                }
            }
        }

        // A wait condition is placed only once nothing else is ready. AWS starts it alongside the
        // resources that do not depend on it. Placed last, it has all of its Timeout for the
        // resource that signals it, which is created after others here.
        Deque<String> queue = new ArrayDeque<>();
        Deque<String> waitConditions = new ArrayDeque<>();
        Consumer<String> ready = id -> (isWaitCondition(resources.get(id)) ? waitConditions : queue).add(id);
        for (String id : activeIds) {
            if (inDegree.get(id) == 0) {
                ready.accept(id);
            }
        }

        List<String> sorted = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        while (!queue.isEmpty() || !waitConditions.isEmpty()) {
            String current = !queue.isEmpty() ? nextReadyResource(queue, resources) : waitConditions.remove();
            sorted.add(current);
            placed.add(current);
            for (Map.Entry<String, Set<String>> entry : dependencies.entrySet()) {
                if (entry.getValue().contains(current)) {
                    int newDegree = inDegree.get(entry.getKey()) - 1;
                    inDegree.put(entry.getKey(), newDegree);
                    if (newDegree == 0) {
                        ready.accept(entry.getKey());
                    }
                }
            }
        }

        // Every resource left waits on another one left. Ordering their strongly connected
        // components dependencies first still respects every dependency outside a cycle; only the
        // components that are cycles themselves are circular.
        Set<String> circular = new LinkedHashSet<>();
        if (sorted.size() < activeIds.size()) {
            for (List<String> component : componentsDependenciesFirst(activeIds, placed, dependencies)) {
                sorted.addAll(component);
                String first = component.get(0);
                if (component.size() > 1 || dependencies.get(first).contains(first)) {
                    circular.addAll(component);
                }
            }
        }
        return new CreationOrder(sorted, circular, dependencies);
    }

    private static String nextReadyResource(Deque<String> ready, JsonNode resources) {
        // Real CloudFormation can create independent resources concurrently. If both are
        // ready here, create the mapping's named stage first without adding a dependency.
        JsonNode mapping = resources.path(ready.element());
        Iterator<String> candidates = isBasePathMapping(mapping) ? ready.iterator() : Collections.emptyIterator();
        while (candidates.hasNext()) {
            String id = candidates.next();
            if (isMappingsStage(mapping, resources.path(id))) {
                candidates.remove();
                return id;
            }
        }
        return ready.remove();
    }

    private static boolean isBasePathMapping(JsonNode resource) {
        return "AWS::ApiGateway::BasePathMapping".equals(resource.path("Type").asString());
    }

    /** Whether {@code stage} is the stage the base path mapping {@code mapping} names by a literal. */
    private static boolean isMappingsStage(JsonNode mapping, JsonNode stage) {
        if (!"AWS::ApiGateway::Stage".equals(stage.path("Type").asString())) {
            return false;
        }
        JsonNode api = mapping.path("Properties").path("RestApiId");
        JsonNode name = mapping.path("Properties").path("Stage");
        return name.isString() && !api.isMissingNode() && api.equals(stage.path("Properties").path("RestApiId"))
                && name.equals(stage.path("Properties").path("StageName"));
    }

    private static boolean isWaitCondition(JsonNode resources, String logicalId) {
        return isWaitCondition(resources.path(logicalId));
    }

    private static boolean isWaitCondition(JsonNode resourceDefinition) {
        return WaitConditionCfnProvisioner.WAIT_CONDITION_TYPE.equals(
                JsonNodes.asText(resourceDefinition.path("Type"), null));
    }

    // Every resource id depends on, directly or through others.
    private static Set<String> dependencyClosure(String id, Map<String, Set<String>> dependencies) {
        Set<String> reached = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>(dependencies.getOrDefault(id, Set.of()));
        while (!pending.isEmpty()) {
            String dependency = pending.pop();
            if (reached.add(dependency)) {
                pending.addAll(dependencies.getOrDefault(dependency, Set.of()));
            }
        }
        return reached;
    }

    /**
     * The strongly connected components of the resources not yet placed, each after every component
     * it depends on: Tarjan's algorithm completes a component only once those are complete. The
     * search keeps its own stack so a long dependency chain cannot exhaust the thread's.
     */
    private static List<List<String>> componentsDependenciesFirst(Set<String> activeIds, Set<String> placed,
                                                                  Map<String, Set<String>> dependencies) {
        Map<String, Integer> index = new HashMap<>();
        Map<String, Integer> lowLink = new HashMap<>();
        Deque<String> open = new ArrayDeque<>();
        Set<String> onOpen = new HashSet<>();
        List<List<String>> components = new ArrayList<>();
        Deque<Map.Entry<String, Iterator<String>>> path = new ArrayDeque<>();
        for (String root : activeIds) {
            if (placed.contains(root) || index.containsKey(root)) {
                continue;
            }
            String next = root;
            while (next != null || !path.isEmpty()) {
                if (next != null) {
                    index.put(next, index.size());
                    lowLink.put(next, index.get(next));
                    open.push(next);
                    onOpen.add(next);
                    path.push(Map.entry(next, dependencies.get(next).iterator()));
                    next = null;
                }
                String id = path.peek().getKey();
                Iterator<String> deps = path.peek().getValue();
                if (deps.hasNext()) {
                    String dep = deps.next();
                    if (!dependencies.containsKey(dep) || placed.contains(dep)) {
                        continue;
                    }
                    if (!index.containsKey(dep)) {
                        next = dep;
                    } else if (onOpen.contains(dep)) {
                        lowLink.merge(id, index.get(dep), Math::min);
                    }
                    continue;
                }
                path.pop();
                if (!path.isEmpty()) {
                    lowLink.merge(path.peek().getKey(), lowLink.get(id), Math::min);
                }
                if (lowLink.get(id).equals(index.get(id))) {
                    List<String> component = new ArrayList<>();
                    String member;
                    do {
                        member = open.pop();
                        onOpen.remove(member);
                        component.add(member);
                    } while (!member.equals(id));
                    components.add(component);
                }
            }
        }
        return components;
    }

    private static final Pattern SUB_VAR_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    /**
     * Collects the logical IDs this resource depends on, both through its {@code Properties}
     * (Ref/GetAtt/Fn::Sub, and the selected branch of Fn::If) and its explicit {@code DependsOn}.
     */
    private Set<String> collectNeededDependencies(JsonNode resDef, Set<String> allIds,
                                                  Map<String, Boolean> conditions) {
        Set<String> deps = new LinkedHashSet<>();
        collectDependencies(resDef.path("Properties"), allIds, deps, conditions);
        collectDependencies(resDef.path("UpdatePolicy"), allIds, deps, conditions);
        collectExplicitDependencies(resDef, deps);
        return deps;
    }

    /**
     * {@link #collectNeededDependencies}, and what the resource's {@code Metadata} reads, which counts as much: AWS's
     * validator puts it into the graph in which it looks for the cycles CloudFormation rejects (F3004 of
     * https://github.com/aws-cloudformation/cloudformation-validate), and AWS's WordPress_Multi_AZ sample names a
     * database there alone.
     */
    private Set<String> collectResourceDependencies(JsonNode resDef, Set<String> allIds,
                                                    Map<String, Boolean> conditions) {
        Set<String> deps = collectNeededDependencies(resDef, allIds, conditions);
        collectDependencies(resDef.path("Metadata"), allIds, deps, conditions);
        return deps;
    }

    private static void collectExplicitDependencies(JsonNode resDef, Set<String> deps) {
        JsonNode dependsOn = resDef.path("DependsOn");
        if (dependsOn.isString()) {
            deps.add(JsonNodes.asText(dependsOn));
        } else if (dependsOn.isArray()) {
            for (JsonNode d : dependsOn) {
                deps.add(JsonNodes.asText(d));
            }
        }
    }

    /**
     * Returns the logical IDs of resources that are excluded by a false condition yet are still
     * depended upon by a resource that will be created. An empty set means the dependency graph is
     * resolvable for the current condition values.
     */
    private Set<String> unresolvedConditionDependencies(Set<String> activeIds, Set<String> allIds,
                                                        Map<String, Set<String>> dependencies) {
        Set<String> unresolved = new LinkedHashSet<>();
        for (String logicalId : activeIds) {
            for (String dependency : dependencies.get(logicalId)) {
                if (allIds.contains(dependency) && !activeIds.contains(dependency)) {
                    unresolved.add(dependency);
                }
            }
        }
        return unresolved;
    }

    private AwsException unresolvedDependenciesError(Set<String> unresolved) {
        return new AwsException("ValidationError",
                "Template format error: Unresolved resource dependencies ["
                        + String.join(", ", unresolved)
                        + "] in the Resources block of the template", 400);
    }

    private void collectDependencies(JsonNode node, Set<String> allIds, Set<String> deps,
                                     Map<String, Boolean> conditions) {
        visitResourceReads(node, conditions, false, (id, getAtt, subAttribute) -> {
            if (allIds.contains(id)) {
                deps.add(id);
            }
        });
    }

    /**
     * Receives one read of a resource: the raw {@code Fn::GetAtt} node when the template reads an attribute that
     * way, so the engine's one attribute rule and its validation apply; the attribute text of a {@code Fn::Sub}
     * variable {@code Id.Attribute}; neither for a Ref and for a Sub variable without an attribute.
     */
    private interface ResourceReadVisitor {
        void read(String logicalId, JsonNode getAtt, String subAttribute);
    }

    /** Attribute matching also checks both branches of a condition that is not known. */
    private void visitResourceReads(JsonNode node, Map<String, Boolean> conditions, boolean bothIfUnknown,
                                    ResourceReadVisitor read) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return;
        }
        if (node.isObject()) {
            if (node.has("Ref")) {
                read.read(JsonNodes.asText(node.get("Ref")), null, null);
                return;
            }
            if (node.has("Fn::GetAtt")) {
                JsonNode getAtt = node.get("Fn::GetAtt");
                if (getAtt.isArray() && !getAtt.isEmpty()) {
                    read.read(JsonNodes.asText(getAtt.get(0)), getAtt, null);
                    // The attribute operand may itself be a Ref, which is a read of its own.
                    for (int i = 1; i < getAtt.size(); i++) {
                        visitResourceReads(getAtt.get(i), conditions, bothIfUnknown, read);
                    }
                } else {
                    read.read(JsonNodes.asText(getAtt).split("\\.", 2)[0], getAtt, null);
                }
                return;
            }
            if (node.has("Fn::If")) {
                JsonNode fnIf = node.get("Fn::If");
                if (fnIf.isArray() && fnIf.size() == 3) {
                    String name = JsonNodes.asText(fnIf.get(0));
                    if (bothIfUnknown && (conditions == null || !conditions.containsKey(name))) {
                        visitResourceReads(fnIf.get(1), conditions, true, read);
                    }
                    boolean condition = conditions != null && conditions.getOrDefault(name, false);
                    visitResourceReads(fnIf.get(condition ? 1 : 2), conditions, bothIfUnknown, read);
                    return;
                }
            }
            if (node.has("Fn::Sub")) {
                visitSubReads(node.get("Fn::Sub"), conditions, bothIfUnknown, read);
                return;
            }
        }
        node.forEach(child -> visitResourceReads(child, conditions, bothIfUnknown, read));
    }

    private void visitSubReads(JsonNode sub, Map<String, Boolean> conditions, boolean bothIfUnknown,
                              ResourceReadVisitor read) {
        String template;
        Set<String> explicitVars = new HashSet<>();

        if (sub.isString()) {
            template = sub.stringValue(null);
        } else if (sub.isArray() && sub.size() >= 1) {
            template = JsonNodes.asText(sub.get(0));
            if (sub.size() >= 2 && sub.get(1).isObject()) {
                sub.get(1).properties().iterator().forEachRemaining(entry -> {
                    explicitVars.add(entry.getKey());
                    visitResourceReads(entry.getValue(), conditions, bothIfUnknown, read);
                });
            }
        } else {
            return;
        }

        Matcher matcher = SUB_VAR_PATTERN.matcher(template);
        while (matcher.find()) {
            String varName = CloudFormationTemplateEngine.subVariable(matcher.group(1));
            // ${!Name} is Fn::Sub's escape for a literal ${Name}, never a read.
            if (varName.startsWith("!") || CloudFormationTemplateEngine.isPseudoParameter(varName)
                    || explicitVars.contains(varName)) {
                continue;
            }
            int dot = varName.indexOf('.');
            String resourcePart = dot > 0 ? varName.substring(0, dot) : varName;
            read.read(resourcePart, null, dot > 0 ? varName.substring(dot + 1) : null);
        }
    }

    private record ResourceRead(String logicalId, String attribute, String evaluation) {
        String source() {
            return attribute == null ? "ResourceReference" : "ResourceAttribute";
        }

        String entity() {
            return attribute == null ? logicalId : logicalId + "." + attribute;
        }
    }

    private Set<ResourceRead> changedResourceReads(JsonNode node, Map<String, String> replacementStates,
                                                   Map<String, Set<String>> changedAttributes,
                                                   Map<String, Boolean> conditions,
                                                   CloudFormationTemplateEngine engine) {
        Set<ResourceRead> reads = new LinkedHashSet<>();
        if (!replacementStates.isEmpty()) {
            visitResourceReads(node, conditions, false, (id, getAtt, subAttribute) -> {
                String replacement = replacementStates.get(id);
                if (replacement != null) {
                    String name = readAttribute(getAtt, subAttribute, engine);
                    if (name == null || !name.isEmpty()) {
                        String evaluation = REPLACEMENT_TRUE.equals(replacement) ? "Static" : "Dynamic";
                        reads.add(new ResourceRead(id, name, evaluation));
                    }
                }
            });
        }
        if (!changedAttributes.isEmpty()) {
            visitResourceReads(node, conditions, true, (id, getAtt, subAttribute) -> {
                String name = readAttribute(getAtt, subAttribute, engine);
                if (name != null && changedAttributes.getOrDefault(id, Set.of()).contains(name)) {
                    String evaluation = REPLACEMENT_TRUE.equals(replacementStates.get(id)) ? "Static" : "Dynamic";
                    reads.add(new ResourceRead(id, name, evaluation));
                }
            });
        }
        return reads;
    }

    /** The attribute of a read by the engine's rule: null for a Ref, empty when a GetAtt names none. */
    private static String readAttribute(JsonNode getAtt, String subAttribute, CloudFormationTemplateEngine engine) {
        return getAtt != null ? engine.getAttAttributeName(getAtt) : subAttribute;
    }

    private Set<String> expectedChangedAttributes(String resourceType, JsonNode oldDef, JsonNode newDef) {
        Set<String> changedAttrs = new HashSet<>();
        if ("AWS::EC2::LaunchTemplate".equals(resourceType)) {
            changedAttrs.add("LatestVersionNumber");
        }
        JsonNode oldProps = oldDef != null ? oldDef.path("Properties") : null;
        JsonNode newProps = newDef != null ? newDef.path("Properties") : null;
        if (oldProps != null && newProps != null && oldProps.isObject() && newProps.isObject()) {
            newProps.propertyNames().iterator().forEachRemaining(field -> {
                if (!Objects.equals(newProps.get(field), oldProps.get(field))) {
                    changedAttrs.add(field);
                }
            });
        }
        return changedAttrs;
    }

    /**
     * Checks whether a template node references any changed attribute of targetLogicalId
     * (via Fn::GetAtt or Fn::Sub). Used to pull in dependent resources when a resource
     * is updated in-place with modified attributes (e.g. LatestVersionNumber of LaunchTemplate).
     */
    private boolean referencesAnyAttribute(JsonNode node, String targetLogicalId, Set<String> targetAttrNames,
                                           Map<String, Boolean> conditions, CloudFormationTemplateEngine engine) {
        boolean[] found = {false};
        visitResourceReads(node, conditions, true, (id, getAtt, subAttribute) -> {
            // The first match ends the check, as before: a GetAtt after it is not validated.
            if (found[0]) {
                return;
            }
            if (getAtt != null) {
                found[0] = engine.referencesGetAttAttribute(getAtt, targetLogicalId, targetAttrNames);
            } else if (subAttribute != null) {
                found[0] = targetLogicalId.equals(id) && targetAttrNames.contains(subAttribute);
            }
        });
        return found[0];
    }

    /** Captures a detached lifetime without adopting a later stack with the same name. */
    public CloudFormationDriftSnapshot captureDriftStack(String requested, String region, String account) {
        String name = driftStackName(requested, region, account);
        CloudFormationDriftSnapshot[] captured = new CloudFormationDriftSnapshot[1];
        stacks.compute(stackKey(account, name, region), (key, current) -> {
            captured[0] = driftSnapshot(requested, name, region, account, current);
            return current;
        });
        return captured[0];
    }

    /** Root-stack update/delete admissions use this same map key's compute boundary. */
    void withCurrentDriftStack(CloudFormationDriftSnapshot captured, Runnable publish) {
        captured.requirePresent();
        captured.requireDetectionOrigin();
        stacks.compute(stackKey(captured.accountId(), captured.stackName(), captured.region()), (key, current) -> {
            CloudFormationDriftSnapshot now = driftSnapshot(captured.requestedName(), captured.stackName(),
                    captured.region(), captured.accountId(), current);
            now.requireDetectionOrigin();
            if (!captured.equals(now) || now.operationInProgress()) {
                throw driftValidation("Stack changed during drift detection; retry the request");
            }
            publish.run();
            return current;
        });
    }

    private CloudFormationDriftSnapshot driftSnapshot(String requested, String name, String region,
                                                       String account, Stack current) {
        if (current == null) {
            return new CloudFormationDriftSnapshot(requested, account, region, name, null,
                    null, null, null, null, Map.of(), Map.of(), Map.of(), null, null, null, false);
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(current.getStackId());
            String[] identity = arn.resource().split("/", -1);
            if (!account.equals(current.getAccountId()) || !region.equals(current.getRegion())
                    || !name.equals(current.getStackName()) || !account.equals(arn.accountId())
                    || !region.equals(arn.region()) || !"cloudformation".equals(arn.service())
                    || !AwsRegions.partitionFor(region).equals(arn.partition())
                || identity.length != 3 || !CloudFormationResourceType.STACK.stem().equals(identity[0])
                || !name.equals(identity[1])
                    || identity[2].isEmpty() || current.getCreationTime() == null) {
                throw driftValidation("Stored stack identity does not match its account, Region or name");
            }
            // An old ARN must not select the replacement now stored under the same friendly name.
            if (AwsArnUtils.isArn(requested) && !requested.equals(current.getStackId())) {
                return new CloudFormationDriftSnapshot(requested, account, region, name, null,
                        null, null, null, null, Map.of(), Map.of(), Map.of(), null, null, null, false);
            }
            Map<String, CloudFormationDriftSnapshot.Resource> resources = new LinkedHashMap<>();
            current.resourcesSnapshot().forEach((id, resource) -> {
                if (!id.equals(resource.getLogicalId()) || resource.getResourceType() == null) {
                    throw driftValidation("Stored stack resource identity is inconsistent");
                }
                resources.put(id, new CloudFormationDriftSnapshot.Resource(id, resource.getPhysicalId(),
                        resource.getResourceType(), resource.getStatus()));
            });
            CloudFormationDriftOrigin origin = CloudFormationDriftOrigin.capture(current, stacks, account, region);
            return new CloudFormationDriftSnapshot(requested, account, region, name, current.getStackId(),
                    current.getCreationTime(), current.getLastUpdatedTime(), current.getStatus(),
                    (current.getOriginalTemplateBody() == null ? current.getTemplateBody()
                            : current.getOriginalTemplateBody()), current.parametersSnapshot(), current.tagsSnapshot(),
                    resources, current.getRoleArn(), origin.parentId(), origin.failure(),
                    runningExecutions.containsKey(current.getStackId())
                            || deferredDeletes.containsKey(current.getStackId()));
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw driftValidation("Stored stack identity is corrupt");
        }
    }

    private static String driftStackName(String requested, String region, String account) {
        if (requested == null || requested.isEmpty() || requested.length() > 1024) {
            throw driftValidation("StackName is required and must not exceed 1024 characters");
        }
        if (!AwsArnUtils.isArn(requested)) {
            if (!requested.matches("[a-zA-Z][-a-zA-Z0-9]*")) {
                throw driftValidation("Invalid StackName");
            }
            return requested;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(requested);
            String[] identity = arn.resource().split("/", -1);
            if (!account.equals(arn.accountId()) || !region.equals(arn.region())
                    || !"cloudformation".equals(arn.service())
                    || !AwsRegions.partitionFor(region).equals(arn.partition())
                || identity.length != 3 || !CloudFormationResourceType.STACK.stem().equals(identity[0])
                    || !identity[1].matches("[a-zA-Z][-a-zA-Z0-9]*") || identity[2].isEmpty()) {
                throw driftValidation("Stack ARN does not match the request account or Region");
            }
            return identity[1];
        } catch (IllegalArgumentException invalid) {
            throw driftValidation("Invalid StackName ARN");
        }
    }

    private static AwsException driftValidation(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private static String stackStorageKey(String stackName, String region) {
        return region + ":" + stackName;
    }

    private static String stackKey(String accountId, String stackName, String region) {
        return accountId + ":" + region + ":" + stackName;
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Stack stack : stacks.values()) {
            String arn = stack.getStackId();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "cloudformation:stack", "cloudformation",
                    parsed.region(), parsed.accountId(),
                    stack.getCreationTime() != null ? stack.getCreationTime() : now(),
                    stack.tagsSnapshot()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("cloudformation:stack", "cloudformation", true));
    }
}
