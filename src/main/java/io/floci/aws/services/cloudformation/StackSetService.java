package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetAutoDeploymentTarget;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import io.floci.aws.services.cloudformation.model.StackSetOperationResult;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.aws.services.organizations.AccountPlacementListener;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.organizations.model.OrganizationalUnit;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation StackSets — manages stack sets and provisions their instances across target
 * accounts and regions.
 *
 * <p>A StackSet holds a template and configuration; {@code CreateStackInstances} drives the existing
 * single-stack engine ({@link CloudFormationService}) once per target {@code (account, region)},
 * provisioning the resources into each target account's namespace. The StackSet, instance and
 * operation records themselves live in the administration (caller) account's namespace, in the Region the stack
 * set was created in: a stack set is Regional, listed and reached only there, as on AWS, and so are its instances,
 * operations and automatic deployment targets. Trusted access with Organizations is the organization's, in every
 * Region.
 *
 * <p>A service-managed stack set with automatic deployment follows the accounts of the organization: an
 * account created in, invited into or moved under one of its targets gets an instance in every Region
 * that target was given, and one no target covers any more loses its instances. That runs in each stack set's own
 * Region, whatever Region the Organizations call was sent to.
 */
@ApplicationScoped
public class StackSetService implements PassedRoleLookup, AccountPlacementListener {

    private static final Logger LOG = Logger.getLogger(StackSetService.class);
    private static final String STACKSETS_SERVICE_PRINCIPAL = ServicePrincipals.of("stacksets.cloudformation");
    private static final String INSTANCE_CHANGE_SET = "stackset-instance";
    private static final String UPDATE_CHANGE_SET = "stackset-update";
    private static final String UNION = "UNION";
    private static final List<String> ACCOUNT_FILTER_TYPES = List.of("NONE", "INTERSECTION", "DIFFERENCE", UNION);
    private static final String ORGANIZATIONS_ACCESS_KEY = "organizations-access";
    private static final List<String> REGION_CONCURRENCY_TYPES = List.of("SEQUENTIAL", "PARALLEL");
    private static final List<String> CONCURRENCY_MODES =
            List.of("STRICT_FAILURE_TOLERANCE", "SOFT_FAILURE_TOLERANCE");
    private static final List<String> STACK_SET_STATUSES = List.of("ACTIVE", "DELETED");
    private static final String STACK_SET_RESOURCE = CloudFormationResourceType.STACK_SET.prefix();
    private static final int STACK_SET_LIMIT = 1000;
    private static final Pattern STACK_SET_NAME = Pattern.compile("[a-zA-Z][-a-zA-Z0-9]*");
    private static final Pattern EXECUTION_ROLE_NAME = Pattern.compile("[a-zA-Z_0-9+=,.@-]+");
    private static final Pattern OPERATION_ID = Pattern.compile("[A-Za-z0-9][-A-Za-z0-9]{0,127}");
    private static final Pattern OU_OR_ROOT_ID = Pattern.compile("(?:ou-[a-z0-9]{4,32}-[a-z0-9]{8,32}|r-[a-z0-9]{4,32})");
    private static final Pattern REGION_PATTERN = Pattern.compile("[A-Za-z0-9-]{1,128}");

    private final CloudFormationService cfnService;
    private final RegionScopedStorage<StackSet> stackSets;
    private final StorageBackend<String, StackInstance> instances;
    /** The operations of every account and Region, which {@link #operations} is the request's view of. */
    private final AccountAwareStorageBackend<StackSetOperation> storedOperations;
    private final StorageBackend<String, StackSetOperation> operations;
    private final StorageBackend<String, String> organizationsAccess;
    /** The deleted stack sets that ListStackSets still tells of, by ID. */
    private final Map<String, DeletedStackSet> deletedStackSets = new ConcurrentHashMap<>();
    /** The operations that run, by {@link #underWayKey}, and whether each was asked to stop. */
    private final Map<String, Boolean> underWay = new ConcurrentHashMap<>();
    private final StorageBackend<String, StackSetAutoDeploymentTarget> autoDeploymentTargets;
    private final OrganizationsService organizationsService;
    private final RegionResolver regionResolver;
    private final CloudFormationServiceRole administrationRoles;
    private final ExecutorService accountPlacementExecutor = newAccountPlacementExecutor();

    private static ExecutorService newAccountPlacementExecutor() {
        ThreadFactory factory = Thread.ofPlatform().daemon(true).inheritInheritableThreadLocals(false)
                .name("floci-stack-set-auto-deployment-", 0).factory();
        return Executors.newSingleThreadExecutor(task -> {
            Thread worker = factory.newThread(task);
            worker.setContextClassLoader(Thread.currentThread().getContextClassLoader());
            return worker;
        });
    }
    private final Clock clock;

    StackSetService(CloudFormationService cfnService, StorageFactory storageFactory,
                    CloudFormationServiceRole administrationRoles) {
        this(cfnService, storageFactory, null, new RegionResolver("us-east-1", "000000000000"), // partition-literal: test-shaped constructor default
                administrationRoles, Clock.systemUTC());
    }

    /**
     * A stack set is Regional, as on AWS, so the stores of stack sets, instances, operations and automatic deployment
     * targets are the request's Region's view ({@link RegionScopedStorage}); a record stored before, without a
     * Region, is the default Region's. Trusted access with Organizations is the organization's, so its store is not.
     */
    public StackSetService(CloudFormationService cfnService, StorageFactory storageFactory,
                           OrganizationsService organizationsService, RegionResolver regionResolver,
                           CloudFormationServiceRole administrationRoles) {
        this(cfnService, storageFactory, organizationsService, regionResolver, administrationRoles,
                Clock.systemUTC());
    }

    @Inject
    public StackSetService(CloudFormationService cfnService, StorageFactory storageFactory,
                           OrganizationsService organizationsService, RegionResolver regionResolver,
                           CloudFormationServiceRole administrationRoles, Clock clock) {
        this.clock = clock;
        this.administrationRoles = administrationRoles;
        this.cfnService = cfnService;
        this.stackSets = new RegionScopedStorage<>(storageFactory, regionResolver, "cloudformation",
                "cloudformation-stacksets.json", new TypeReference<Map<String, StackSet>>() {});
        this.instances = new RegionScopedStorage<>(storageFactory, regionResolver, "cloudformation",
                "cloudformation-stackset-instances.json", new TypeReference<Map<String, StackInstance>>() {});
        this.storedOperations = storageFactory.createRegional("cloudformation",
                "cloudformation-stackset-operations.json", new TypeReference<Map<String, StackSetOperation>>() {},
                WriteProfile.DEFAULT, regionResolver.getDefaultRegion());
        this.operations = new RegionScopedStorage<>(storageFactory, regionResolver, "cloudformation",
                "cloudformation-stackset-operations.json", new TypeReference<Map<String, StackSetOperation>>() {});
        this.organizationsAccess = storageFactory.create("cloudformation", "cloudformation-organizations-access.json",
                new TypeReference<Map<String, String>>() {});
        this.autoDeploymentTargets = new RegionScopedStorage<>(storageFactory, regionResolver, "cloudformation",
                "cloudformation-stackset-auto-targets.json",
                new TypeReference<Map<String, StackSetAutoDeploymentTarget>>() {});
        this.organizationsService = organizationsService;
        this.regionResolver = regionResolver;
    }

    /**
     * Fails the operations stored as RUNNING. An operation runs while its request, or the automatic deployment that
     * started it, does, so one stored that way before this service was made is one a stopped Floci left, and nothing
     * else would end it: every later operation of its stack set would be refused.
     */
    @PostConstruct
    void endInterruptedOperations() {
        for (AccountEntry<StackSetOperation> entry : storedOperations.scanAllAccountEntries(key -> true)) {
            StackSetOperation operation = entry.value();
            if ("RUNNING".equals(operation.getStatus())) {
                operation.setStatus("FAILED");
                operation.setEndTimestamp(clock.instant());
                storedOperations.putForAccount(entry.accountId(), entry.key(), operation);
                LOG.warnv("Operation {0} of StackSet {1} was running when Floci stopped, so it failed",
                        operation.getOperationId(), operation.getStackSetName());
            }
        }
    }

    // ── StackSet lifecycle ─────────────────────────────────────────────────────

    public StackSet createStackSet(String name, String templateBody, Map<String, String> parameters,
                                   List<String> capabilities, Map<String, String> tags, String description) {
        return createStackSet(name, templateBody, parameters, capabilities, tags, description,
                "SELF_MANAGED", false, false, false);
    }

    public StackSet createStackSet(String name, String templateBody, Map<String, String> parameters,
                                   List<String> capabilities, Map<String, String> tags, String description,
                                   String permissionModel, boolean autoDeploymentEnabled,
                                   boolean retainStacksOnAccountRemoval, boolean managedExecutionActive) {
        return createStackSet(name, templateBody, parameters, capabilities, tags, description, permissionModel,
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, null, null);
    }

    public StackSet createStackSet(String name, String templateBody, Map<String, String> parameters,
                                   List<String> capabilities, Map<String, String> tags, String description,
                                   String permissionModel, boolean autoDeploymentEnabled,
                                   boolean retainStacksOnAccountRemoval, boolean managedExecutionActive,
                                   String administrationRoleArn, String executionRoleName) {
        return createStackSet(name, templateBody, parameters, capabilities, tags, description, permissionModel,
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, administrationRoleArn,
                executionRoleName, IdentifiedRequest.NONE);
    }

    /**
     * Creates a stack set, or gives the one there is where {@code request} is the request that made it, sent again.
     * The administration role ARN and the execution role name are kept and returned as
     * DescribeStackSet gives them; neither is applied, so a stack set deploys as the default execution role of the
     * target account whichever it names. With IAM enforcement on CloudFormation has to be able to assume the
     * administration role, as for an update that names one.
     */
    public synchronized StackSet createStackSet(String name, String templateBody, Map<String, String> parameters,
                                                List<String> capabilities, Map<String, String> tags, String description,
                                                String permissionModel, boolean autoDeploymentEnabled,
                                                boolean retainStacksOnAccountRemoval, boolean managedExecutionActive,
                                                String administrationRoleArn, String executionRoleName,
                                                IdentifiedRequest request) {
        validateStackSetName(name);
        requireValidRoles(administrationRoleArn, executionRoleName);
        StackSet existing = stackSets.get(name).orElse(null);
        if (existing != null) {
            if (request.repeats(existing.getClientRequestToken(), existing.getRequestDigest())) {
                return existing;
            }
            throw new AwsException("NameAlreadyExistsException", "StackSet already exists.", 409);
        }
        if (stackSets.scan(key -> true).size() >= STACK_SET_LIMIT) {
            throw new AwsException("LimitExceededException", "The StackSet quota has been reached.", 400);
        }
        if (templateBody == null || templateBody.isBlank()) {
            throw new AwsException("ValidationError", "Either TemplateBody or TemplateURL must be specified", 400);
        }
        if (templateBody.length() > 51_200) {
            throw new AwsException("ValidationError", "TemplateBody must be no larger than 51200 bytes.", 400);
        }
        if (description != null && (description.isBlank() || description.length() > 1024)) {
            throw new AwsException("ValidationError", "Description must be between 1 and 1024 characters.", 400);
        }
        if (tags != null && tags.size() > 50) {
            throw new AwsException("ValidationError", "A StackSet can have at most 50 tags.", 400);
        }
        String resolvedPermissionModel = permissionModel == null || permissionModel.isBlank()
                ? "SELF_MANAGED" : permissionModel;
        if (!Set.of("SELF_MANAGED", "SERVICE_MANAGED").contains(resolvedPermissionModel)) {
            throw new AwsException("ValidationError", "PermissionModel must be SELF_MANAGED or SERVICE_MANAGED.", 400);
        }
        if ("SERVICE_MANAGED".equals(resolvedPermissionModel) && !isOrganizationsAccessEnabled()) {
            throw new AwsException("ValidationError",
                    "Activate trusted access with AWS Organizations before creating a service-managed StackSet.", 400);
        }
        if ("SELF_MANAGED".equals(resolvedPermissionModel) && (autoDeploymentEnabled || retainStacksOnAccountRemoval)) {
            throw new AwsException("ValidationError", "AutoDeployment is valid only for SERVICE_MANAGED StackSets.", 400);
        }
        requireValidTemplate(templateBody);
        // Every instance is deployed with these parameters, so a template parameter left without a
        // value would fail each one; refuse the stack set instead.
        cfnService.requireParameterValues(templateBody, parameters);

        StackSet ss = new StackSet();
        ss.setStackSetName(name);
        ss.setStackSetId(name + ":" + UUID.randomUUID());
        ss.setDelegatedRoleBoundaryArn(cfnService.delegatedRoleBoundary(regionResolver.getRegion()));
        requireAssumable(administrationRoleArn, ss);
        ss.setTemplateBody(templateBody);
        ss.setDescription(description);
        ss.setPermissionModel(resolvedPermissionModel);
        ss.setAutoDeploymentEnabled(autoDeploymentEnabled);
        ss.setRetainStacksOnAccountRemoval(retainStacksOnAccountRemoval);
        ss.setManagedExecutionActive(managedExecutionActive);
        ss.setAdministrationRoleArn(administrationRoleArn);
        ss.setExecutionRoleName(executionRoleName);
        if (request.id() != null) {
            ss.setClientRequestToken(request.id());
            ss.setRequestDigest(request.digest());
        }
        if (parameters != null) ss.setParameters(new LinkedHashMap<>(parameters));
        if (capabilities != null) ss.getCapabilities().addAll(capabilities);
        if (tags != null) ss.getTags().putAll(tags);
        stackSets.put(name, ss);
        LOG.infov("Created StackSet: {0}", name);
        return ss;
    }

    public boolean isOrganizationsAccessEnabled() {
        return "ENABLED".equals(organizationsAccess.get(ORGANIZATIONS_ACCESS_KEY).orElse("DISABLED"));
    }

    public synchronized void activateOrganizationsAccess() {
        String caller = regionResolver.getAccountId();
        try {
            Organization organization = organizationsService.describeOrganization(caller);
            if (!caller.equals(organization.getMasterAccountId())) {
                throw new AwsException("InvalidOperationException",
                        "Only the organization management account can activate trusted access.", 400);
            }
            if (!"ALL".equals(organization.getFeatureSet())) {
                throw new AwsException("InvalidOperationException",
                        "AWS Organizations must have all features enabled before activating trusted access.", 400);
            }
            organizationsService.enableAWSServiceAccess(caller, STACKSETS_SERVICE_PRINCIPAL);
        } catch (AwsException e) {
            if ("InvalidOperationException".equals(e.getErrorCode())) throw e;
            throw new AwsException("InvalidOperationException",
                    "The calling account must be the management account of an AWS Organization.", 400);
        }
        organizationsAccess.put(ORGANIZATIONS_ACCESS_KEY, "ENABLED");
    }

    public StackSet describeStackSet(String name) {
        return getStackSetOrThrow(name);
    }

    /**
     * The name of the caller's stack set that a request names by its name or by its unique ID, {@code <name>:<id>};
     * {@code nameOrId} itself where no stack set has that ID.
     */
    public String nameOf(String nameOrId) {
        int end = nameOrId == null ? -1 : nameOrId.indexOf(':');
        if (end < 0) {
            return nameOrId;
        }
        return stackSets.get(nameOrId.substring(0, end))
                .filter(stackSet -> nameOrId.equals(stackSet.getStackSetId()))
                .map(StackSet::getStackSetName).orElse(nameOrId);
    }

    /** The stack set's ARN in the Region given, the one the request naming it is in, whatever context runs it. */
    public String stackSetArn(StackSet stackSet, String region) {
        return regionResolver.buildArn("cloudformation", region, STACK_SET_RESOURCE + stackSet.getStackSetId());
    }

    /**
     * The ARN of the caller's stack set of that name or ID in the Region given, which IAM checks a request naming it
     * on; empty for none.
     */
    public Optional<String> stackSetArn(String nameOrId, String region) {
        return nameOrId == null ? Optional.empty()
                : stackSets.get(nameOf(nameOrId)).map(stackSet -> stackSetArn(stackSet, region));
    }

    /**
     * The tags of the stack set stored under {@code arn} in the account and Region the ARN names, a pre-multi-account
     * one of the default account read in place, by key, which IAM gives a resource-tag condition; empty when there is
     * none. Reads only, matching the stack set's id, {@code <name>:<id>}, on the ARN.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cloudformation")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String id = parsed.resource().startsWith(STACK_SET_RESOURCE)
                ? parsed.resource().substring(STACK_SET_RESOURCE.length()) : "";
        if (id.indexOf(':') < 1) {
            return Map.of();
        }
        String name = id.substring(0, id.indexOf(':'));
        return stackSets.readInAccount(parsed.accountId(), parsed.region(), name)
                .filter(stackSet -> id.equals(stackSet.getStackSetId()))
                .<Map<String, String>>map(stackSet -> Map.copyOf(stackSet.getTags()))
                .orElse(Map.of());
    }

    /**
     * The permission model of the StackSet a CloudFormation operation names, the one resource of CloudFormation's
     * holding one, which says whether an update naming no administration role passes the default one.
     */
    @Override
    public Optional<String> held(String operation, String resource, String member, String region) {
        if (!operation.startsWith("cloudformation:") || !"PermissionModel".equals(member)) {
            return Optional.empty();
        }
        return stackSets.get(nameOf(resource)).map(StackSet::getPermissionModel);
    }

    public List<StackSet> listStackSets() {
        return stackSets.scan(k -> true);
    }

    /**
     * The stack sets of that status, or all of them for none, a deleted one among them for as long as a deleted stack
     * is told of.
     */
    public List<StackSet> listStackSets(String status) {
        if (status != null && !STACK_SET_STATUSES.contains(status)) {
            throw SmithyValidationErrors.validationError(
                    SmithyValidationErrors.notInEnum(status, "status", STACK_SET_STATUSES));
        }
        forgetDeletedStackSets();
        String accountId = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        return Stream.concat(listStackSets().stream(), deletedStackSets.values().stream()
                        .filter(deleted -> accountId.equals(deleted.accountId()) && region.equals(deleted.region()))
                        .map(DeletedStackSet::summary))
                .filter(stackSet -> status == null || status.equals(stackSet.getStatus()))
                .sorted(Comparator.comparing(StackSet::getStackSetId))
                .toList();
    }

    private void forgetDeletedStackSets() {
        Instant now = clock.instant();
        deletedStackSets.values().removeIf(deleted -> !now.isBefore(deleted.until()));
    }

    /** Keeps what ListStackSets says of a stack set, without its template, parameters and tags. */
    private void rememberDeletedStackSet(StackSet stackSet) {
        StackSet summary = new StackSet();
        summary.setStackSetId(stackSet.getStackSetId());
        summary.setStackSetName(stackSet.getStackSetName());
        summary.setDescription(stackSet.getDescription());
        summary.setStatus("DELETED");
        summary.setPermissionModel(stackSet.getPermissionModel());
        summary.setAutoDeploymentEnabled(stackSet.isAutoDeploymentEnabled());
        summary.setRetainStacksOnAccountRemoval(stackSet.isRetainStacksOnAccountRemoval());
        summary.setManagedExecutionActive(stackSet.isManagedExecutionActive());
        forgetDeletedStackSets();
        deletedStackSets.put(summary.getStackSetId(), new DeletedStackSet(summary, regionResolver.getAccountId(),
                regionResolver.getRegion(), clock.instant().plus(cfnService.deletedStackRetention())));
    }

    public StackSetOperation updateStackSet(String name, String templateBody, Map<String, String> parameters,
                                            List<String> capabilities, Map<String, String> tags,
                                            String description) {
        return updateStackSet(name, templateBody, parameters, capabilities, tags, description,
                null, null, null, null);
    }

    public StackSetOperation updateStackSet(String name, String templateBody, Map<String, String> parameters,
                                            List<String> capabilities, Map<String, String> tags,
                                            String description, String requestedOperationId,
                                            Boolean autoDeploymentEnabled, Boolean retainStacksOnAccountRemoval,
                                            Boolean managedExecutionActive) {
        return updateStackSet(name, templateBody, parameters, capabilities, tags, description, requestedOperationId,
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, null, null);
    }

    /**
     * Updates a stack set. A role given replaces the one the stack set has; one left out keeps it, as
     * UpdateStackSet's page says a stack set stays with the role it was associated with.
     */
    public synchronized StackSetOperation updateStackSet(String name, String templateBody,
                                                         Map<String, String> parameters,
                                                         List<String> capabilities, Map<String, String> tags,
                                                         String description, String requestedOperationId,
                                                         Boolean autoDeploymentEnabled,
                                                         Boolean retainStacksOnAccountRemoval,
                                                         Boolean managedExecutionActive,
                                                         String administrationRoleArn, String executionRoleName) {
        return updateStackSet(name, templateBody, parameters, capabilities, tags, description,
                new IdentifiedRequest(requestedOperationId, null),
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, administrationRoleArn,
                executionRoleName, false, null, keys -> { }, InstanceTargets.ALL);
    }

    /**
     * As above, recording the {@code OperationPreferences} the request gave on the operation it starts.
     *
     * @param tags     what replaces the tags of the stack set, or null to leave them
     * @param untagged given the keys of those it takes away before anything is changed, to refuse that
     */
    public synchronized StackSetOperation updateStackSet(String name, String templateBody,
                                                         Map<String, String> parameters,
                                                         List<String> capabilities, Map<String, String> tags,
                                                         String description, String requestedOperationId,
                                                         Boolean autoDeploymentEnabled,
                                                         Boolean retainStacksOnAccountRemoval,
                                                         Boolean managedExecutionActive,
                                                         String administrationRoleArn, String executionRoleName,
                                                         StackSetOperationPreferences preferences,
                                                         Consumer<Set<String>> untagged) {
        return updateStackSet(name, templateBody, parameters, capabilities, tags, description,
                new IdentifiedRequest(requestedOperationId, null),
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, administrationRoleArn,
                executionRoleName, preferences, untagged, InstanceTargets.ALL);
    }

    /**
     * As above, updating of the stack instances only those {@code targets} names. A {@code request} sent again gets
     * the operation it started before, and nothing is updated.
     */
    public synchronized StackSetOperation updateStackSet(String name, String templateBody,
                                                         Map<String, String> parameters,
                                                         List<String> capabilities, Map<String, String> tags,
                                                         String description, IdentifiedRequest request,
                                                         Boolean autoDeploymentEnabled,
                                                         Boolean retainStacksOnAccountRemoval,
                                                         Boolean managedExecutionActive,
                                                         String administrationRoleArn, String executionRoleName,
                                                         StackSetOperationPreferences preferences,
                                                         Consumer<Set<String>> untagged, InstanceTargets targets) {
        return updateStackSet(name, templateBody, parameters, capabilities, tags, description, request,
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, administrationRoleArn,
                executionRoleName, false, preferences, untagged, targets);
    }

    public StackSetOperation updateStackSetResource(String name, String templateBody,
                                                    Map<String, String> parameters,
                                                    List<String> capabilities, Map<String, String> tags,
                                                    String description, Boolean autoDeploymentEnabled,
                                                    Boolean retainStacksOnAccountRemoval,
                                                    Boolean managedExecutionActive) {
        return updateStackSetResource(name, templateBody, parameters, capabilities, tags, description,
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, null, null);
    }

    public synchronized StackSetOperation updateStackSetResource(String name, String templateBody,
                                                                 Map<String, String> parameters,
                                                                 List<String> capabilities, Map<String, String> tags,
                                                                 String description, Boolean autoDeploymentEnabled,
                                                                 Boolean retainStacksOnAccountRemoval,
                                                                 Boolean managedExecutionActive,
                                                                 String administrationRoleArn,
                                                                 String executionRoleName) {
        return updateStackSetResource(name, templateBody, parameters, capabilities, tags, description,
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, administrationRoleArn,
                executionRoleName, null);
    }

    /** As above, recording the {@code OperationPreferences} the resource gave on the operation it starts. */
    public synchronized StackSetOperation updateStackSetResource(String name, String templateBody,
                                                                 Map<String, String> parameters,
                                                                 List<String> capabilities, Map<String, String> tags,
                                                                 String description, Boolean autoDeploymentEnabled,
                                                                 Boolean retainStacksOnAccountRemoval,
                                                                 Boolean managedExecutionActive,
                                                                 String administrationRoleArn,
                                                                 String executionRoleName,
                                                                 StackSetOperationPreferences preferences) {
        return updateStackSet(name, templateBody, parameters, capabilities, tags, description, IdentifiedRequest.NONE,
                autoDeploymentEnabled, retainStacksOnAccountRemoval, managedExecutionActive, administrationRoleArn,
                executionRoleName, true, preferences, keys -> { }, InstanceTargets.ALL);
    }

    /**
     * Sets the administration role ARN and the execution role name the stack set had, each as given and none
     * left as it is, which a rolled back update needs to clear a role the failed update added.
     */
    public synchronized void restoreRoles(String name, String administrationRoleArn, String executionRoleName) {
        StackSet ss = getStackSetOrThrow(name);
        ss.setAdministrationRoleArn(administrationRoleArn);
        ss.setExecutionRoleName(executionRoleName);
        stackSets.put(name, ss);
    }

    private static void requireValidRoles(String administrationRoleArn, String executionRoleName) {
        if (administrationRoleArn != null
                && (administrationRoleArn.length() < 20 || administrationRoleArn.length() > 2048)) {
            throw new AwsException("ValidationError",
                    "AdministrationRoleARN must be between 20 and 2048 characters.", 400);
        }
        if (executionRoleName != null
                && (executionRoleName.isEmpty() || executionRoleName.length() > 64
                || !EXECUTION_ROLE_NAME.matcher(executionRoleName).matches())) {
            throw new AwsException("ValidationError",
                    "ExecutionRoleName must be between 1 and 64 characters of [a-zA-Z_0-9+=,.@-].", 400);
        }
    }

    private void requireAssumable(String administrationRoleArn, StackSet stackSet) {
        administrationRoles.requireAssumable(administrationRoleArn, regionResolver.getAccountId(),
                stackSetArn(stackSet, regionResolver.getRegion()));
    }

    private StackSetOperation updateStackSet(String name, String templateBody, Map<String, String> parameters,
                                             List<String> capabilities, Map<String, String> tags, String description,
                                             IdentifiedRequest request, Boolean autoDeploymentEnabled,
                                             Boolean retainStacksOnAccountRemoval, Boolean managedExecutionActive,
                                             String administrationRoleArn, String executionRoleName,
                                             boolean replaceSettings, StackSetOperationPreferences preferences,
                                             Consumer<Set<String>> untagged, InstanceTargets targets) {
        StackSet ss = getStackSetOrThrow(name);
        Optional<StackSetOperation> started = startedBy(name, request);
        if (started.isPresent()) {
            return started.get();
        }
        requireValidRoles(administrationRoleArn, executionRoleName);
        // A stack's update names the role again, which refuses nothing that the stack set has already.
        if (!replaceSettings || !Objects.equals(administrationRoleArn, ss.getAdministrationRoleArn())) {
            requireAssumable(administrationRoleArn, ss);
        }
        requireValidPreferences(preferences);
        if (!targets.all()) {
            requireTargets(ss, targets);
        }
        Set<String> accountsOfUnits = accountsOfUnits(targets, name);
        if (!replaceSettings && tags != null) {
            tags = new LinkedHashMap<>(tags);
            Set<String> dropped = new LinkedHashSet<>(ss.getTags().keySet());
            dropped.removeAll(tags.keySet());
            for (String key : dropped) {
                if (SystemTags.isSystem(key)) {
                    tags.put(key, ss.getTags().get(key));
                }
            }
            dropped.removeIf(SystemTags::isSystem);
            if (!dropped.isEmpty()) {
                untagged.accept(dropped);
            }
        }
        if (replaceSettings) {
            if ("SERVICE_MANAGED".equals(ss.getPermissionModel())) {
                autoDeploymentEnabled = Boolean.TRUE.equals(autoDeploymentEnabled);
            }
            retainStacksOnAccountRemoval = Boolean.TRUE.equals(retainStacksOnAccountRemoval);
            managedExecutionActive = Boolean.TRUE.equals(managedExecutionActive);
        }
        if (autoDeploymentEnabled != null && !"SERVICE_MANAGED".equals(ss.getPermissionModel())) {
            throw new AwsException("InvalidOperationException",
                    "AutoDeployment is valid only for SERVICE_MANAGED StackSets.", 400);
        }
        // Checked against the template and parameters the update leaves the stack set with, before
        // either is changed or an operation is recorded.
        boolean isTemplateGiven = templateBody != null && !templateBody.isBlank();
        String keptTemplate = isTemplateGiven ? templateBody : ss.getTemplateBody();
        if (isTemplateGiven && !templateBody.equals(ss.getTemplateBody())) {
            requireValidTemplate(templateBody);
        }
        Map<String, String> updatedParameters = replaceSettings
                ? (parameters == null ? Map.of() : parameters)
                : (parameters != null && !parameters.isEmpty() ? parameters : ss.getParameters());
        cfnService.requireParameterValues(keptTemplate, updatedParameters);
        String roleBoundary = cfnService.delegatedRoleBoundary(regionResolver.getRegion());
        String operationId = reserveOperation(ss, "UPDATE", request, preferences, null).getOperationId();
        if (roleBoundary != null) {
            ss.setDelegatedRoleBoundaryArn(roleBoundary);
        }
        if (templateBody != null && !templateBody.isBlank()) {
            ss.setTemplateBody(templateBody);
        }
        ss.setParameters(new LinkedHashMap<>(updatedParameters));
        if (replaceSettings || (capabilities != null && !capabilities.isEmpty())) {
            ss.getCapabilities().clear();
            if (capabilities != null) {
                ss.getCapabilities().addAll(capabilities);
            }
        }
        if (replaceSettings || tags != null) {
            ss.setTags(tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags));
        }
        if (replaceSettings || description != null) {
            ss.setDescription(description);
        }
        if (autoDeploymentEnabled != null) {
            ss.setAutoDeploymentEnabled(autoDeploymentEnabled);
        }
        if (retainStacksOnAccountRemoval != null) ss.setRetainStacksOnAccountRemoval(retainStacksOnAccountRemoval);
        if (managedExecutionActive != null) ss.setManagedExecutionActive(managedExecutionActive);
        if (administrationRoleArn != null) {
            ss.setAdministrationRoleArn(administrationRoleArn);
        }
        if (executionRoleName != null) {
            ss.setExecutionRoleName(executionRoleName);
        }
        stackSets.put(name, ss);

        try {
            List<StackInstance> held = listStackInstances(name, null, null);
            // "If the StackSet update includes changes to the template [...], or the Parameters property,
            // CloudFormation marks all stack instances with a status of OUTDATED prior to updating the stack instances
            // in the specified accounts and Amazon Web Services Regions": those not named keep their stacks.
            if (templateBody != null && !templateBody.isBlank() || parameters != null && !parameters.isEmpty()) {
                for (StackInstance inst : held) {
                    markOutdated(inst);
                    instances.put(instanceKey(name, inst.getAccount(), inst.getRegion()), inst);
                }
            }
            List<StackSetRollout.Task> tasks = held.stream()
                    .filter(inst -> targets.all() || targets.names(inst, accountsOfUnits))
                    .map(inst -> deployment(ss, inst.getAccount(), inst.getRegion(), inst, Set.of(),
                            inst.getParameterOverrides(), operationId))
                    .toList();
            completeOperation(name, operationId, rollOut(ss, operationId, StackSetRollout.as(preferences), tasks));
            return describeStackSetOperation(name, operationId);
        } catch (RuntimeException e) {
            completeOperation(name, operationId, "FAILED");
            throw e;
        }
    }

    /**
     * Deletes an empty stack set with the deployment targets and operations stored under its name, so a stack set
     * created again with the same name, which gets a new {@code StackSetId}, starts with neither. One that is gone
     * already, or never was, is deleted as well.
     */
    public synchronized void deleteStackSet(String name) {
        if (name == null) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("stackSetName"));
        }
        StackSet stackSet = stackSets.get(name).orElse(null);
        if (stackSet == null) {
            return;
        }
        if (!listStackInstances(name, null, null).isEmpty()) {
            throw new AwsException("StackSetNotEmptyException", "StackSet is not empty", 409);
        }
        deleteAutoDeploymentTargets(name);
        for (StackSetOperation operation : listStackSetOperations(name)) {
            operations.delete(name + ":" + operation.getOperationId());
        }
        stackSets.delete(name);
        for (String operationKey : new ArrayList<>(operations.keys())) {
            if (operationKey.startsWith(name + ":")) {
                operations.delete(operationKey);
            }
        }
        rememberDeletedStackSet(stackSet);
        LOG.infov("Deleted StackSet: {0}", name);
    }

    public synchronized boolean mutateStackSetResource(String stackSetId, Consumer<StackSet> mutation) {
        if (stackSetId == null || stackSetId.indexOf(':') < 1) {
            return false;
        }
        String name = stackSetId.substring(0, stackSetId.indexOf(':'));
        StackSet stackSet = stackSets.get(name).orElse(null);
        if (stackSet == null || !stackSetId.equals(stackSet.getStackSetId())) {
            return false;
        }
        mutation.accept(stackSet);
        return true;
    }

    /**
     * Deletes every stack instance with its stack, then the stack set, as deleting an
     * {@code AWS::CloudFormation::StackSet} resource does. A stack set already gone is left alone.
     */
    public synchronized void deleteStackSetWithInstances(String name) {
        StackSet stackSet = stackSets.get(name).orElse(null);
        if (stackSet == null) {
            return;
        }
        for (StackInstance instance : listStackInstances(name, null, null)) {
            removeInstance(stackSet, instance, false, null);
        }
        deleteStackSet(name);
    }

    private void deleteAutoDeploymentTargets(String name) {
        for (StackSetAutoDeploymentTarget target : listStackSetAutoDeploymentTargets(name)) {
            autoDeploymentTargets.delete(name + "::" + target.getOrganizationalUnitId());
        }
    }

    // ── Instances ──────────────────────────────────────────────────────────────

    public StackSetOperation createStackInstances(String name, List<String> accounts, List<String> regions) {
        return createStackInstances(name, accounts, regions, List.of(), null);
    }

    public StackSetOperation createStackInstances(String name, List<String> accounts, List<String> regions,
                                                  List<String> organizationalUnits) {
        return createStackInstances(name, accounts, regions, organizationalUnits, null);
    }

    public StackSetOperation createStackInstances(String name, List<String> accounts, List<String> regions,
                                                  List<String> organizationalUnits, String requestedOperationId) {
        return createStackInstances(name, accounts, regions, organizationalUnits, requestedOperationId, null);
    }

    /** As above, recording the {@code OperationPreferences} the request gave on the operation it starts. */
    public synchronized StackSetOperation createStackInstances(String name, List<String> accounts, List<String> regions,
                                                               List<String> organizationalUnits,
                                                               String requestedOperationId,
                                                               StackSetOperationPreferences preferences) {
        return createStackInstances(name, new InstanceTargets(accounts, organizationalUnits, regions),
                new IdentifiedRequest(requestedOperationId, null), preferences, ParameterOverrides.UNCHANGED, false);
    }

    /** For a stack's resource: gives the instances it creates {@code overrides}, and leaves those already there. */
    public synchronized StackSetOperation createStackInstances(String name, InstanceTargets targets,
                                                               StackSetOperationPreferences preferences,
                                                               InstanceOverrides overrides) {
        return createStackInstances(name, targets, IdentifiedRequest.NONE, preferences, overrides, false);
    }

    /**
     * As above. Of the instances already there, one that is {@code OUTDATED} or gets other {@code overrides} is updated
     * where {@code updatesHeld}, and every other is passed over. A {@code request} sent again gets the operation it
     * started before.
     */
    public synchronized StackSetOperation createStackInstances(String name, InstanceTargets requested,
                                                               IdentifiedRequest request,
                                                               StackSetOperationPreferences preferences,
                                                               InstanceOverrides overrides, boolean updatesHeld) {
        StackSet ss = getStackSetOrThrow(name);
        Optional<StackSetOperation> started = startedBy(name, request);
        if (started.isPresent()) {
            return started.get();
        }
        requireValidPreferences(preferences);
        List<String> regions = requested.regions();
        List<String> directAccounts = requested.accounts();
        if (directAccounts.stream().anyMatch(account -> account == null || !account.matches("[0-9]{12}"))) {
            throw SmithyValidationErrors.validationError(
                    "Value '" + directAccounts
                            + "' at 'accounts' failed to satisfy constraint: Member must satisfy constraint: "
                            + "[Member must have length less than or equal to 12, Member must have length "
                            + "greater than or equal to 12, Member must satisfy regular expression pattern: "
                            + "^[0-9]{12}$]");
        }
        requireTargets(ss, requested);
        if (UNION.equals(requested.accountFilterType())
                || requested.accountFilterType() == null && !requested.unitAccounts().isEmpty()) {
            throw new AwsException("ValidationError", "AccountFilterType " + UNION
                    + ", which is the default beside Accounts, is not supported for CreateStackInstances.", 400);
        }

        String operationId = reserveOperation(ss, "CREATE", request, preferences, null).getOperationId();
        try {
            List<TargetAccount> targets = !directAccounts.isEmpty()
                    ? directAccounts.stream().distinct().map(account -> new TargetAccount(account, Set.of())).toList()
                    : resolveOrganizationTargets(requested.organizationalUnits(), regions, name).stream()
                            .filter(target -> requested.takes(target.accountId(), true)).toList();
            List<StackSetRollout.Task> tasks = new ArrayList<>();
            for (String region : new LinkedHashSet<>(regions)) {
                for (TargetAccount target : targets) {
                    String instanceKey = instanceKey(name, target.accountId(), region);
                    StackInstance existing = instances.get(instanceKey).orElse(null);
                    Map<String, String> present = existing == null ? Map.of() : existing.getParameterOverrides();
                    Map<String, String> overridden = overrides.of(target.accountId(), region, present);
                    if (existing != null && !(updatesHeld && ("OUTDATED".equals(existing.getStatus())
                            || "CURRENT".equals(existing.getStatus()) && !overridden.equals(present)))) {
                        if (!target.organizationalUnitIds().isEmpty()) {
                            Set<String> associations = deploymentTargetsFor(existing);
                            if (associations.addAll(target.organizationalUnitIds())) {
                                applyDeploymentTargets(existing, associations);
                                instances.put(instanceKey, existing);
                            }
                        }
                        if ("CURRENT".equals(existing.getStatus())) {
                            tasks.add(nothingToDo(existing, operationId));
                        }
                        continue;
                    }
                    tasks.add(deployment(ss, target.accountId(), region, existing, target.organizationalUnitIds(),
                            overridden, operationId));
                }
            }
            completeOperation(name, operationId, rollOut(ss, operationId, StackSetRollout.as(preferences), tasks));
            return describeStackSetOperation(name, operationId);
        } catch (RuntimeException e) {
            // An organizational unit that cannot be resolved, or an instance whose change set is
            // refused: the operation fails rather than stay RUNNING, which would refuse every later one.
            completeOperation(name, operationId, "FAILED");
            throw e;
        }
    }

    /**
     * Deploys the stack set as it is now to instances it has, with the values {@code overrides} gives some of its
     * parameters there. "If your update targets OUs, the overridden parameter values only apply to the accounts that
     * are currently in the target OUs and their child OUs." An account without an instance in a Region that has one of
     * the others is passed over. A {@code request} sent again gets the operation it started before.
     */
    public synchronized StackSetOperation updateStackInstances(String name, InstanceTargets requested,
                                                               IdentifiedRequest request,
                                                               StackSetOperationPreferences preferences,
                                                               InstanceOverrides overrides) {
        StackSet ss = getStackSetOrThrow(name);
        Optional<StackSetOperation> started = startedBy(name, request);
        if (started.isPresent()) {
            return started.get();
        }
        requireValidPreferences(preferences);
        List<StackInstance> named = instancesNow(ss, requested);
        requested.regions().stream()
                .filter(region -> named.stream().noneMatch(instance -> region.equals(instance.getRegion()))).findFirst()
                .ifPresent(region -> {
                    throw new AwsException("StackInstanceNotFoundException",
                            "No Stack Instance found in region " + region, 404);
                });
        return updateInstances(ss, named, request, preferences, overrides);
    }

    /**
     * As {@link #updateStackInstances(String, InstanceTargets, IdentifiedRequest, StackSetOperationPreferences,
     * InstanceOverrides)}, for a stack's resource, whose units can have no account.
     */
    public synchronized StackSetOperation updateStackInstances(String name, InstanceTargets targets,
                                                               StackSetOperationPreferences preferences,
                                                               InstanceOverrides overrides) {
        StackSet ss = getStackSetOrThrow(name);
        return updateInstances(ss, instancesNow(ss, targets), IdentifiedRequest.NONE, preferences, overrides);
    }

    /** What the instances of the stack set override, for each that overrides something, by its account and Region. */
    public Map<String, Map<String, String>> parameterOverrides(String name) {
        return listStackInstances(name, null, null).stream()
                .filter(instance -> !instance.getParameterOverrides().isEmpty())
                .collect(Collectors.toMap(StackSetService::instanceCursor, StackInstance::getParameterOverrides,
                        (first, second) -> first, LinkedHashMap::new));
    }

    /** The instances of the stack set that have what it describes, by their accounts and Regions. */
    public Set<String> currentInstances(String name) {
        return listStackInstances(name, null, null).stream()
                .filter(instance -> "CURRENT".equals(instance.getStatus())).map(StackSetService::instanceCursor)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /**
     * Has the instances override again what they did when {@code before} was read. An instance's record says what it is
     * to override also where its stack didn't take it, so one that was {@code current} then and isn't any more is
     * among those to update, whatever its record says.
     *
     * @param current the answer of {@link #currentInstances} from then
     * @param deploys whether to update the instances concerned, or leave that to an update of the stack set
     */
    public synchronized Optional<StackSetOperation> restoreParameterOverrides(
            String name, Map<String, Map<String, String>> before, Set<String> current, boolean deploys) {
        List<StackInstance> changed = listStackInstances(name, null, null).stream()
                .filter(instance -> !overridesIn(before, instance).equals(instance.getParameterOverrides())
                        || current.contains(instanceCursor(instance)) && !"CURRENT".equals(instance.getStatus()))
                .toList();
        if (deploys && !changed.isEmpty()) {
            return Optional.of(updateInstances(getStackSetOrThrow(name), changed, IdentifiedRequest.NONE, null,
                    overridesIn(before)));
        }
        for (StackInstance instance : changed) {
            instance.setParameterOverrides(overridesIn(before, instance));
            instances.put(instanceKey(name, instance.getAccount(), instance.getRegion()), instance);
        }
        return Optional.empty();
    }

    /** What {@code read}, an answer of {@link #parameterOverrides}, has each instance override. */
    public static InstanceOverrides overridesIn(Map<String, Map<String, String>> read) {
        return (account, region, present) -> read.getOrDefault(instanceCursor(account, region), Map.of());
    }

    private static Map<String, String> overridesIn(Map<String, Map<String, String>> read, StackInstance instance) {
        return overridesIn(read).of(instance.getAccount(), instance.getRegion(), instance.getParameterOverrides());
    }

    /** The instances there are of {@code requested}, in the order of its Regions. */
    private List<StackInstance> instancesNow(StackSet stackSet, InstanceTargets requested) {
        requireTargets(stackSet, requested);
        Set<String> accountsOfUnits = accountsOfUnits(requested, stackSet.getStackSetName());
        return listStackInstances(stackSet.getStackSetName(), null, null).stream()
                .filter(instance -> requested.names(instance, accountsOfUnits.contains(instance.getAccount())))
                .sorted(Comparator.comparingInt(instance -> requested.regions().indexOf(instance.getRegion())))
                .toList();
    }

    private StackSetOperation updateInstances(StackSet stackSet, List<StackInstance> updated, IdentifiedRequest request,
                                              StackSetOperationPreferences preferences, InstanceOverrides overrides) {
        String name = stackSet.getStackSetName();
        String operationId = reserveOperation(stackSet, "UPDATE", request, preferences, null).getOperationId();
        try {
            List<StackSetRollout.Task> tasks = updated.stream()
                    .map(instance -> deployment(stackSet, instance.getAccount(), instance.getRegion(), instance,
                            Set.of(), overrides.of(instance.getAccount(), instance.getRegion(),
                                    instance.getParameterOverrides()), operationId))
                    .toList();
            completeOperation(name, operationId,
                    rollOut(stackSet, operationId, StackSetRollout.as(preferences), tasks));
            return describeStackSetOperation(name, operationId);
        } catch (RuntimeException e) {
            completeOperation(name, operationId, "FAILED");
            throw e;
        }
    }

    /** As {@link #listStackSetAutoDeploymentTargets}, for a request, which a self-managed stack set refuses. */
    public List<StackSetAutoDeploymentTarget> autoDeploymentTargetsAsked(String name) {
        if (!isServiceManaged(getStackSetOrThrow(name))) {
            throw new AwsException("ValidationError",
                    "Auto-deployment targets are only available for service-managed stack sets", 400);
        }
        return listStackSetAutoDeploymentTargets(name);
    }

    public List<StackSetAutoDeploymentTarget> listStackSetAutoDeploymentTargets(String name) {
        getStackSetOrThrow(name);
        String prefix = name + "::";
        return autoDeploymentTargets.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(StackSetAutoDeploymentTarget::getOrganizationalUnitId))
                .toList();
    }

    /**
     * The organization root and OU ids a service-managed stack set targets, as DescribeStackSet's
     * {@code OrganizationalUnitIds} lists them: every target {@code CreateStackInstances} named that still
     * has a Region.
     */
    public List<String> organizationalUnitIds(String name) {
        return listStackSetAutoDeploymentTargets(name).stream()
                .map(StackSetAutoDeploymentTarget::getOrganizationalUnitId)
                .toList();
    }

    @Override
    public void accountPlacementChanged(String managementAccountId, String accountId) {
        String region = regionResolver.getRegion();
        accountPlacementExecutor.execute(() -> RequestScopes.runAs(managementAccountId, region,
                () -> reconcileAccountPlacement(managementAccountId, accountId)));
    }

    /**
     * Deploys to or removes from {@code accountId} the instances of every automatically deploying stack set of the
     * management account, in every Region, each in its own Region, where its instances and operations are.
     */
    private synchronized void reconcileAccountPlacement(String managementAccountId, String accountId) {
        Set<String> ancestors = ancestorsOf(managementAccountId, accountId);
        for (RegionScopedStorage.RegionEntry<StackSet> entry : stackSets.scanEveryRegion()) {
            StackSet stackSet = entry.value();
            String region = administratorRegion(entry);
            if (region != null
                    && "SERVICE_MANAGED".equals(stackSet.getPermissionModel()) && stackSet.isAutoDeploymentEnabled()) {
                try {
                    RequestScopes.runAs(managementAccountId, region, () -> autoDeploy(stackSet, accountId, ancestors));
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Automatic deployment failed for StackSet {0} in {1}, account {2}",
                            stackSet.getStackSetName(), region, accountId);
                }
            }
        }
    }

    /**
     * The Region a stored stack set is reached in, null for a key that isn't one of its own. A stack set of a Region no
     * partition publishes, kept with {@code allow-unknown-regions}, reads as the default Region's key
     * {@code <Region>/<name>}; a name holds no slash, so that key is the one the store wrote in that Region.
     */
    private static String administratorRegion(RegionScopedStorage.RegionEntry<StackSet> entry) {
        String name = entry.value().getStackSetName();
        if (entry.key().equals(name)) {
            return entry.region();
        }
        String suffix = "/" + name;
        return entry.key().endsWith(suffix) && entry.key().length() > suffix.length()
                ? entry.key().substring(0, entry.key().length() - suffix.length()) : null;
    }

    @PreDestroy
    void stopAccountPlacementExecutor() {
        accountPlacementExecutor.shutdownNow();
    }

    /** The root and OUs above an active member account, empty for the management account or one outside the organization. */
    private Set<String> ancestorsOf(String managementAccountId, String accountId) {
        if (managementAccountId.equals(accountId)) {
            return Set.of();
        }
        try {
            if (!"ACTIVE".equals(organizationsService.describeAccount(managementAccountId, accountId).getStatus())) {
                return Set.of();
            }
            Set<String> ancestors = new LinkedHashSet<>(Arrays.asList(
                    organizationsService.organizationPath(managementAccountId, accountId).split("/")));
            ancestors.remove(accountId);
            return ancestors;
        } catch (AwsException e) {
            if ("AccountNotFoundException".equals(e.getErrorCode())
                    || "AWSOrganizationsNotInUseException".equals(e.getErrorCode())) {
                return Set.of();
            }
            throw e;
        }
    }

    private void autoDeploy(StackSet stackSet, String accountId, Set<String> ancestors) {
        String name = stackSet.getStackSetName();
        awaitRunningOperation(name);
        Map<String, Set<String>> targetsByRegion = new LinkedHashMap<>();
        for (StackSetAutoDeploymentTarget target : listStackSetAutoDeploymentTargets(name)) {
            if (ancestors.contains(target.getOrganizationalUnitId())) {
                for (String region : target.getRegions()) {
                    targetsByRegion.computeIfAbsent(region, ignored -> new LinkedHashSet<>())
                            .add(target.getOrganizationalUnitId());
                }
            }
        }
        List<StackInstance> removed = listStackInstances(name, accountId, null).stream()
                .filter(instance -> !targetsByRegion.containsKey(instance.getRegion()))
                .toList();
        if (!removed.isEmpty()) {
            boolean retained = stackSet.isRetainStacksOnAccountRemoval();
            runAutomaticOperation(stackSet, "DELETE", retained, operationId -> removed.stream()
                    .map(instance -> removal(stackSet, instance, retained, operationId)).toList());
        }
        Map<String, Set<String>> regionsToCreate = new LinkedHashMap<>();
        targetsByRegion.forEach((region, targets) -> {
            String key = instanceKey(name, accountId, region);
            StackInstance existing = instances.get(key).orElse(null);
            if (existing != null) {
                applyDeploymentTargets(existing, targets);
                instances.put(key, existing);
            } else {
                regionsToCreate.put(region, targets);
            }
        });
        if (!regionsToCreate.isEmpty()) {
            runAutomaticOperation(stackSet, "CREATE", null, operationId -> regionsToCreate.entrySet().stream()
                    .map(target -> deployment(stackSet, accountId, target.getKey(), null, target.getValue(), Map.of(),
                            operationId)).toList());
        }
    }

    /**
     * Waits, letting go of the lock, for the operation that runs on a stack set, so that a deployment that no request
     * asks for follows it. Only an instance delete can be running here, as it holds no lock while its stacks go.
     */
    private synchronized void awaitRunningOperation(String name) {
        try {
            while (runningOperation(name).isPresent()) {
                wait();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while an operation of StackSet " + name + " was running", e);
        }
    }

    private void runAutomaticOperation(StackSet stackSet, String action, Boolean retainStacks,
                                       Function<String, List<StackSetRollout.Task>> tasks) {
        String name = stackSet.getStackSetName();
        String operationId = reserveOperation(stackSet, action, IdentifiedRequest.NONE, null, retainStacks)
                .getOperationId();
        try {
            completeOperation(name, operationId,
                    rollOut(stackSet, operationId, StackSetRollout.everywhere(), tasks.apply(operationId)));
        } catch (RuntimeException e) {
            completeOperation(name, operationId, "FAILED");
            throw e;
        }
    }

    /** Runs an operation's tasks, whose results it stores as they come. */
    private String rollOut(StackSet stackSet, String operationId, StackSetRollout rollout,
                           List<StackSetRollout.Task> tasks) {
        return rollout.run(tasks, () -> stopping(underWayKey(stackSet.getStackSetId(), operationId)),
                results -> recordResults(stackSet, operationId, results));
    }

    /** Not where the stack set was deleted meanwhile, which an operation can be running on without the lock. */
    private synchronized void recordResults(StackSet stackSet, String operationId,
                                            List<StackSetOperationResult> results) {
        String key = stackSet.getStackSetName() + ":" + operationId;
        operations.get(key).filter(operation -> stackSet.getStackSetId().equals(operation.getStackSetId()))
                .ifPresent(operation -> {
                    operation.setResults(results);
                    operations.put(key, operation);
                });
    }

    /**
     * Deploys the stack set as it is now to an account and Region. Cancelled, it leaves an instance without a stack,
     * or {@code OUTDATED} with the one it has: "The stack was part of a CreateStackSet or UpdateStackSet operation that
     * failed or was stopped before the stack was created or updated." What it overrides is recorded in either case.
     *
     * @param held       the instance there is already, or null
     * @param targets    the organizational units that cover it beside those it is known for
     * @param overridden the parameters that have a value of its own there, which are passed over where the template
     *                   doesn't declare them
     */
    private StackSetRollout.Task deployment(StackSet stackSet, String account, String region, StackInstance held,
                                            Set<String> targets, Map<String, String> overridden, String operationId) {
        Map<String, String> overrides = ParameterOverrides.declared(overridden, stackSet.getTemplateBody());
        Set<String> covering = held == null ? new LinkedHashSet<>() : deploymentTargetsFor(held);
        covering.addAll(targets);
        return new StackSetRollout.Task(account, region, covering.stream().findFirst().orElse(null),
                held != null && "INOPERABLE".equals(held.getStatus()), () -> {
                    StackInstance deployed = held == null
                            ? deployInstance(stackSet, account, region, overrides, INSTANCE_CHANGE_SET, "CREATE")
                            : updateInstance(stackSet, held, overrides);
                    deployed.setParameterOverrides(overrides);
                    applyDeploymentTargets(deployed, covering);
                    return store(deployed, operationId);
                }, reason -> {
                    StackInstance cancelled = held == null ? newInstance(stackSet, account, region) : held;
                    markOutdated(cancelled);
                    cancelled.setParameterOverrides(overrides);
                    applyDeploymentTargets(cancelled, covering);
                    return cancel(cancelled, reason, operationId);
                });
    }

    /** An instance that has what an operation would deploy. */
    private StackSetRollout.Task nothingToDo(StackInstance instance, String operationId) {
        Supplier<StackInstance> kept = () -> {
            instance.setDetailedStatus("SUCCEEDED");
            instance.setStatusReason(null);
            return store(instance, operationId);
        };
        return new StackSetRollout.Task(instance.getAccount(), instance.getRegion(),
                instance.getOrganizationalUnitId(), false, kept, reason -> kept.get());
    }

    private StackSetRollout.Task removal(StackSet stackSet, StackInstance instance, boolean retainStacks,
                                         String operationId) {
        return new StackSetRollout.Task(instance.getAccount(), instance.getRegion(),
                instance.getOrganizationalUnitId(), false, () -> {
                    removeInstance(stackSet, instance, retainStacks, operationId);
                    return instance;
                }, reason -> cancel(instance, reason, operationId));
    }

    private StackInstance cancel(StackInstance instance, String reason, String operationId) {
        instance.setDetailedStatus("CANCELLED");
        instance.setStatusReason(reason);
        return store(instance, operationId);
    }

    private StackInstance store(StackInstance instance, String operationId) {
        instance.setLastOperationId(operationId);
        instances.put(instanceKey(instance.getStackSetName(), instance.getAccount(), instance.getRegion()), instance);
        return instance;
    }

    /**
     * Deletes the stack of an instance, where it has one, as the roles of its stack set.
     *
     * @throws AwsException with the reason when CloudFormation cannot act as them, the stack left as it is
     */
    private boolean deleteStack(StackSet stackSet, StackInstance instance) {
        String stackName = instance.getStackName();
        String region = instance.getRegion();
        String account = instance.getAccount();
        StackSetRoles roles = roles(stackSet);
        if (cfnService.stackStatus(stackName, region, account) != null) {
            cfnService.stackSetRoleRefusal(account, region, roles).ifPresent(reason -> {
                throw new AwsException("AccessDenied", reason, 403);
            });
        }
        return await(cfnService.deleteStack(stackName, region, account, roles));
    }

    /** An {@code INOPERABLE} instance stays one: a delete left its stack, which no update reaches. */
    private static void markOutdated(StackInstance instance) {
        if (!"INOPERABLE".equals(instance.getStatus())) {
            instance.setStatus("OUTDATED");
        }
    }

    /** @param operationId the operation that removes it, or null for the deletion of the stack set's resource */
    private void removeInstance(StackSet stackSet, StackInstance instance, boolean retainStacks, String operationId) {
        String key = instanceKey(stackSet.getStackSetName(), instance.getAccount(), instance.getRegion());
        instance.setLastOperationId(operationId);
        try {
            // A cancelled operation leaves an instance without a stack.
            if (!retainStacks && instance.getStackName() != null && !deleteStack(stackSet, instance)) {
                instance.setStatus("INOPERABLE");
                instance.setDetailedStatus("FAILED");
                instance.setStatusReason("Stack instance deletion failed");
                instances.put(key, instance);
                return;
            }
        } catch (RuntimeException e) {
            instance.setStatus("INOPERABLE");
            instance.setDetailedStatus("FAILED");
            instance.setStatusReason(e.getMessage());
            instances.put(key, instance);
            LOG.warnv(e, "Deletion failed for StackSet {0}, account {1}, Region {2}",
                    stackSet.getStackSetName(), instance.getAccount(), instance.getRegion());
            return;
        }
        instance.setDetailedStatus("SUCCEEDED");
        instance.setStatusReason(null);
        instances.delete(key);
    }

    public List<StackInstance> listStackInstances(String name, String accountFilter, String regionFilter) {
        getStackSetOrThrow(name);
        String prefix = name + ":";
        return instances.scan(k -> k.startsWith(prefix)).stream()
                .filter(i -> accountFilter == null || accountFilter.equals(i.getAccount()))
                .filter(i -> regionFilter == null || regionFilter.equals(i.getRegion()))
                .sorted(Comparator.comparing(StackSetService::instanceCursor))
                .toList();
    }

    /** An instance's place among those of its stack set. */
    static String instanceCursor(StackInstance instance) {
        return instanceCursor(instance.getAccount(), instance.getRegion());
    }

    private static String instanceCursor(String account, String region) {
        return account + ":" + region;
    }

    public StackInstance describeStackInstance(String name, String account, String region) {
        getStackSetOrThrow(name);
        if (account == null || region == null) {
            throw new AwsException("ValidationError",
                    "StackInstanceAccount and StackInstanceRegion are required", 400);
        }
        requireKnownRegions(List.of(region));
        return instances.get(instanceKey(name, account, region))
                .orElseThrow(() -> new AwsException("StackInstanceNotFoundException", "StackInstance not found", 404));
    }

    public StackSetOperation deleteStackInstances(String name, List<String> accounts, List<String> regions,
                                                  boolean retainStacks) {
        return deleteStackInstances(name, accounts, regions, List.of(), retainStacks);
    }

    public StackSetOperation deleteStackInstances(String name, List<String> accounts, List<String> regions,
                                                  List<String> organizationalUnits, boolean retainStacks) {
        return deleteStackInstances(name, accounts, regions, organizationalUnits, retainStacks, null);
    }

    /** As above, recording the {@code OperationPreferences} the request gave on the operation it records. */
    public StackSetOperation deleteStackInstances(String name, List<String> accounts, List<String> regions,
                                                  List<String> organizationalUnits, boolean retainStacks,
                                                  StackSetOperationPreferences preferences) {
        return deleteStackInstances(name, new InstanceTargets(accounts, organizationalUnits, regions), retainStacks,
                preferences, IdentifiedRequest.NONE);
    }

    /** For a stack's resource: deletes the instances with their stacks. */
    public StackSetOperation deleteStackInstances(String name, InstanceTargets targets,
                                                  StackSetOperationPreferences preferences) {
        return deleteStackInstances(name, targets, false, preferences, IdentifiedRequest.NONE);
    }

    /** As above. A {@code request} sent again gets the operation it started before, running or ended. */
    public StackSetOperation deleteStackInstances(String name, InstanceTargets targets, boolean retainStacks,
                                                  StackSetOperationPreferences preferences,
                                                  IdentifiedRequest request) {
        StackSet stackSet;
        String operationId;
        synchronized (this) {
            stackSet = getStackSetOrThrow(name);
            Optional<StackSetOperation> started = startedBy(name, request);
            if (started.isPresent()) {
                return started.get();
            }
            requireValidPreferences(preferences);
            requireTargets(stackSet, targets);
            operationId = reserveOperation(stackSet, "DELETE", request, preferences, retainStacks).getOperationId();
        }
        StackSetOperation ended;
        String status = "FAILED";
        try {
            status = rollOut(stackSet, operationId, StackSetRollout.as(preferences),
                    removals(stackSet, targets, retainStacks, operationId));
        } finally {
            ended = finishDeleteStackInstances(stackSet, operationId, targets, status, preferences);
        }
        return ended;
    }

    private List<StackSetRollout.Task> removals(StackSet stackSet, InstanceTargets targets, boolean retainStacks,
                                                String operationId) {
        Set<String> requestedDeploymentTargets = Set.copyOf(targets.organizationalUnits());
        List<StackInstance> targetInstances = listStackInstances(stackSet.getStackSetName(), null, null).stream()
                .filter(instance -> targets.names(instance, Set.of()))
                .sorted(Comparator.comparingInt(instance -> targets.regions().indexOf(instance.getRegion()))).toList();

        List<StackSetRollout.Task> tasks = new ArrayList<>();
        for (StackInstance inst : targetInstances) {
            // Service-managed instances can be covered by multiple DeploymentTargets when a
            // parent OU and one of its descendants are both targeted. Removing one target must not
            // tear down the backing stack while another recorded target still covers the instance.
            if (!requestedDeploymentTargets.isEmpty() && !targets.addsAccount(inst.getAccount())) {
                Set<String> remainingTargets = deploymentTargetsFor(inst);
                remainingTargets.removeAll(requestedDeploymentTargets);
                if (!remainingTargets.isEmpty()) {
                    applyDeploymentTargets(inst, remainingTargets);
                    tasks.add(nothingToDo(inst, operationId));
                    continue;
                }
            }
            tasks.add(removal(stackSet, inst, retainStacks, operationId));
        }
        return tasks;
    }

    /**
     * Writes what an instance delete leaves under the stack set's name: the Regions it took from the deployment
     * targets and the end of its operation. The instance removals before it wait for stack deletes, which can
     * provision a nested stack set on another thread, so they hold no lock, and a {@code DeleteStackSet} can run once
     * the last instance is gone. These writes therefore take the lock {@link #deleteStackSet} holds and are left out
     * when the stack set the delete started on is gone, so nothing outlives it or reaches a stack set created again
     * under the name.
     */
    private synchronized StackSetOperation finishDeleteStackInstances(StackSet stackSet, String operationId,
                                                                      InstanceTargets targets, String status,
                                                                      StackSetOperationPreferences preferences) {
        String name = stackSet.getStackSetName();
        boolean stackSetRemains = stackSets.get(name)
                .map(StackSet::getStackSetId)
                .filter(stackSetId -> stackSetId.equals(stackSet.getStackSetId()))
                .isPresent();
        notifyAll();
        if (!stackSetRemains) {
            StackSetOperation operation = newOperation(stackSet, "DELETE", operationId, preferences);
            end(operation, status, ended -> { });
            return operation;
        }
        if ("SUCCEEDED".equals(status)) {
            for (String unit : targets.organizationalUnits()) {
                removeDeploymentTargetRegions(name, unit, droppedRegions(name, unit, targets));
            }
        }
        completeOperation(name, operationId, status);
        return describeStackSetOperation(name, operationId);
    }

    public List<StackSetOperation> listStackSetOperations(String name) {
        getStackSetOrThrow(name);
        String prefix = name + ":";
        return operations.scan(k -> k.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(StackSetService::operationCursor).reversed())
                .toList();
    }

    /** An operation's place among those of its stack set, which are listed from the last one started on. */
    static String operationCursor(StackSetOperation operation) {
        Instant started = operation.getCreationTimestamp();
        return "%019d.%09d:%s".formatted(started.getEpochSecond(), started.getNano(), operation.getOperationId());
    }

    public StackSetOperation describeStackSetOperation(String name, String operationId) {
        getStackSetOrThrow(name);
        if (operationId == null || operationId.isBlank()) {
            throw new AwsException("ValidationError", "OperationId is required", 400);
        }
        return operations.get(name + ":" + operationId).orElseThrow(StackSetService::operationNotFound);
    }

    /**
     * Has a running operation begin with no further instance. It is {@code STOPPING} until those in progress are done
     * and {@code STOPPED} then, whatever became of them; one that is stopped already is left so. This takes no lock:
     * the operation's own thread can hold it to the end.
     */
    public void stopStackSetOperation(String name, String operationId) {
        StackSetOperation operation = describeStackSetOperation(name, operationId);
        if (underWay.computeIfPresent(underWayKey(operation.getStackSetId(), operationId), (key, asked) -> true)
                != null) {
            return;
        }
        String status = describeStackSetOperation(name, operationId).getStatus();
        if (!"STOPPED".equals(status)) {
            throw new AwsException("InvalidOperationException", "Cannot Stop since Operation is in " + status, 400);
        }
    }

    /** The status a request is told of the operation. */
    public String statusOf(StackSetOperation operation) {
        return "RUNNING".equals(operation.getStatus())
                && stopping(underWayKey(operation.getStackSetId(), operation.getOperationId()))
                ? "STOPPING" : operation.getStatus();
    }

    private boolean stopping(String underWayKey) {
        return underWay.getOrDefault(underWayKey, false);
    }

    private static String underWayKey(String stackSetId, String operationId) {
        return stackSetId + ":" + operationId;
    }

    // ── Internal helpers ────────────────────────────────────────────────────────

    /**
     * The Regions in which a delete of {@code targets} takes the unit from the deployment targets. One some of whose
     * accounts keep their instances stays a target there, or the next move of one would take its instance away.
     */
    private Set<String> droppedRegions(String stackSetName, String organizationalUnit, InstanceTargets targets) {
        Set<String> regions = new HashSet<>(targets.regions());
        if (targets.narrowsUnits()) {
            listStackInstances(stackSetName, null, null).stream()
                    .filter(instance -> deploymentTargetsFor(instance).contains(organizationalUnit))
                    .map(StackInstance::getRegion).forEach(regions::remove);
        }
        return regions;
    }

    private void removeDeploymentTargetRegions(String stackSetName, String organizationalUnit, Set<String> regions) {
        String key = stackSetName + "::" + organizationalUnit;
        StackSetAutoDeploymentTarget target = autoDeploymentTargets.get(key).orElse(null);
        if (target == null) {
            return;
        }
        List<String> remainingRegions = target.getRegions().stream()
                .filter(region -> !regions.contains(region))
                .toList();
        if (remainingRegions.isEmpty()) {
            autoDeploymentTargets.delete(key);
        } else {
            target.setRegions(remainingRegions);
            autoDeploymentTargets.put(key, target);
        }
    }

    /** The accounts that are now within the units {@code targets} names and the units below them. */
    private Set<String> accountsOfUnits(InstanceTargets targets, String stackSetName) {
        return targets.organizationalUnits().isEmpty() ? Set.of()
                : resolveOrganizationTargets(targets.organizationalUnits(), targets.regions(), stackSetName, false)
                        .stream().map(TargetAccount::accountId).collect(Collectors.toSet());
    }

    private List<TargetAccount> resolveOrganizationTargets(List<String> organizationalUnits,
                                                           List<String> regions, String stackSetName) {
        return resolveOrganizationTargets(organizationalUnits, regions, stackSetName, true);
    }

    private List<TargetAccount> resolveOrganizationTargets(List<String> organizationalUnits,
                                                           List<String> regions, String stackSetName,
                                                           boolean persistTargets) {
        String caller = regionResolver.getAccountId();
        Organization organization;
        try {
            organization = organizationsService.describeOrganization(caller);
        } catch (AwsException e) {
            throw new AwsException("InvalidOperationException",
                    "SERVICE_MANAGED StackSets require an AWS Organization.", 400);
        }
        LinkedHashMap<String, TargetAccount> targets = new LinkedHashMap<>();
        for (String ou : organizationalUnits) {
            collectOrganizationTargets(caller, organization, ou, ou, targets);
            if (persistTargets) {
                String key = stackSetName + "::" + ou;
                LinkedHashSet<String> targetRegions = new LinkedHashSet<>(autoDeploymentTargets.get(key)
                        .map(StackSetAutoDeploymentTarget::getRegions).orElse(List.of()));
                targetRegions.addAll(regions);
                autoDeploymentTargets.put(key,
                        new StackSetAutoDeploymentTarget(stackSetName, ou, List.copyOf(targetRegions)));
            }
        }
        return new ArrayList<>(targets.values());
    }

    private void collectOrganizationTargets(String caller, Organization organization, String parentId,
                                            String requestedTargetId,
                                            LinkedHashMap<String, TargetAccount> targets) {
        for (OrganizationAccount account : organizationsService.listAccountsForParent(caller, parentId)) {
            if (!organization.getMasterAccountId().equals(account.getId()) && "ACTIVE".equals(account.getStatus())) {
                targets.compute(account.getId(), (ignored, existing) -> {
                    Set<String> associations = existing == null
                            ? new LinkedHashSet<>() : new LinkedHashSet<>(existing.organizationalUnitIds());
                    associations.add(requestedTargetId);
                    return new TargetAccount(account.getId(), associations);
                });
            }
        }
        for (OrganizationalUnit child : organizationsService.listOrganizationalUnitsForParent(caller, parentId)) {
            collectOrganizationTargets(caller, organization, child.getId(), requestedTargetId, targets);
        }
    }

    /**
     * The operation {@code request} started before, where it is one sent again: its {@code OperationId} with the
     * parameters the operation was started with. The same ID with others is refused by {@link #reserveOperation}.
     */
    private Optional<StackSetOperation> startedBy(String stackSetName, IdentifiedRequest request) {
        return request.id() == null ? Optional.empty()
                : operations.get(stackSetName + ":" + request.id())
                        .filter(operation -> request.repeats(operation.getOperationId(), operation.getRequestDigest()));
    }

    private Optional<StackSetOperation> runningOperation(String stackSetName) {
        return operations.scan(key -> key.startsWith(stackSetName + ":")).stream()
                .filter(operation -> "RUNNING".equals(operation.getStatus())).findFirst();
    }

    private StackSetOperation reserveOperation(StackSet stackSet, String action, IdentifiedRequest request,
                                               StackSetOperationPreferences preferences, Boolean retainStacks) {
        String stackSetName = stackSet.getStackSetName();
        String operationId = request.id() == null || request.id().isBlank()
                ? UUID.randomUUID().toString() : request.id();
        if (!OPERATION_ID.matcher(operationId).matches()) {
            throw new AwsException("ValidationError", "OperationId is invalid.", 400);
        }
        if (operations.get(stackSetName + ":" + operationId).isPresent()) {
            throw new AwsException("OperationIdAlreadyExistsException",
                    "Operation with Id " + operationId + " already exists", 409);
        }
        runningOperation(stackSetName).ifPresent(running -> {
            throw new AwsException("OperationInProgressException", "Another Operation on StackSet "
                    + stackSetArn(stackSet, regionResolver.getRegion()) + " is in progress: "
                    + running.getOperationId(), 409);
        });
        StackSetOperation operation = newOperation(stackSet, action, operationId, preferences);
        operation.setRequestDigest(request.digest());
        operation.setRetainStacks(retainStacks);
        underWay.put(underWayKey(stackSet.getStackSetId(), operationId), false);
        operations.put(stackSetName + ":" + operationId, operation);
        return operation;
    }

    private static AwsException operationNotFound() {
        return new AwsException("OperationNotFoundException", "Operation not found", 404);
    }

    private void completeOperation(String stackSetName, String operationId, String status) {
        StackSetOperation operation = operations.get(stackSetName + ":" + operationId)
                .orElseThrow(StackSetService::operationNotFound);
        end(operation, status, ended -> operations.put(stackSetName + ":" + operationId, ended));
    }

    /** Ends the operation in {@code status}, or {@code STOPPED} where a stop was accepted, and none is after this. */
    private void end(StackSetOperation operation, String status, Consumer<StackSetOperation> stored) {
        underWay.compute(underWayKey(operation.getStackSetId(), operation.getOperationId()), (key, asked) -> {
            operation.setStatus(Boolean.TRUE.equals(asked) ? "STOPPED" : status);
            operation.setEndTimestamp(clock.instant());
            stored.accept(operation);
            return null;
        });
    }

    private static void validateStackSetName(String name) {
        if (name == null) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("stackSetName"));
        }
        List<String> violations = new ArrayList<>();
        String length = SmithyValidationErrors.lengthOutOfRange("stackSetName", name, 1, 128);
        if (length != null) {
            violations.add(length);
        }
        if (!STACK_SET_NAME.matcher(name).matches()) {
            violations.add(SmithyValidationErrors.pattern("stackSetName", name, STACK_SET_NAME.pattern()));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    private static void validateAccountId(String account) {
        if (account == null || !account.matches("[0-9]{12}")) {
            throw new AwsException("ValidationError", "Accounts must contain 12 digit account IDs.", 400);
        }
    }

    private static void validateOuOrRoot(String value) {
        if (value == null || !OU_OR_ROOT_ID.matcher(value).matches()) {
            throw new AwsException("ValidationError", "DeploymentTargets contains an invalid organizational unit or root ID.", 400);
        }
    }

    /**
     * The stack instances a request names: those of its accounts, or of its deployment targets, in its Regions. An
     * update of a stack set that names none is one of all.
     *
     * @param accounts            the accounts of a stack set with self-managed permissions
     * @param organizationalUnits the organizational units, or the root, of one with service-managed permissions
     * @param unitAccounts        the {@code Accounts} beside these units
     * @param accountFilterType   how the two are used together, by default a {@code UNION}
     */
    public record InstanceTargets(List<String> accounts, List<String> organizationalUnits, List<String> regions,
                                  List<String> unitAccounts, String accountFilterType) {

        static final InstanceTargets ALL = new InstanceTargets(null, null, null);

        public InstanceTargets {
            accounts = accounts == null ? List.of() : accounts;
            organizationalUnits = organizationalUnits == null ? List.of() : organizationalUnits;
            regions = regions == null ? List.of() : regions;
            unitAccounts = unitAccounts == null ? List.of() : unitAccounts;
        }

        InstanceTargets(List<String> accounts, List<String> organizationalUnits, List<String> regions) {
            this(accounts, organizationalUnits, regions, null, null);
        }

        boolean all() {
            return accounts.isEmpty() && organizationalUnits.isEmpty() && regions.isEmpty() && unitAccounts.isEmpty()
                    && accountFilterType == null;
        }

        /** @param accountsOfUnits the accounts within the units and the units below them */
        boolean names(StackInstance instance, Set<String> accountsOfUnits) {
            return names(instance, accountsOfUnits.contains(instance.getAccount())
                    || deploymentTargetsFor(instance).stream().anyMatch(organizationalUnits::contains));
        }

        /** @param ofUnits whether the instance is one of the units' */
        boolean names(StackInstance instance, boolean ofUnits) {
            if (!regions.contains(instance.getRegion())) {
                return false;
            }
            return accounts.isEmpty() ? takes(instance.getAccount(), ofUnits)
                    : accounts.contains(instance.getAccount());
        }

        /** Whether the deployment targets take {@code account}, which is one of the units' or not. */
        boolean takes(String account, boolean ofUnits) {
            boolean listed = unitAccounts.contains(account);
            return switch (Objects.requireNonNullElse(accountFilterType, UNION)) {
                case "NONE" -> ofUnits;
                case "INTERSECTION" -> ofUnits && listed;
                case "DIFFERENCE" -> ofUnits && !listed;
                default -> ofUnits || listed;
            };
        }

        /** Whether the targets take {@code account} by itself, whatever unit it is in. */
        boolean addsAccount(String account) {
            return takes(account, false);
        }

        /** Whether the targets leave accounts of the units out. */
        boolean narrowsUnits() {
            return "INTERSECTION".equals(accountFilterType) || "DIFFERENCE".equals(accountFilterType);
        }
    }

    private void requireTargets(StackSet stackSet, InstanceTargets targets) {
        validateRegions(targets.regions());
        requireKnownRegions(targets.regions());
        boolean deploymentTargets = !targets.organizationalUnits().isEmpty() || !targets.unitAccounts().isEmpty();
        if (!targets.accounts().isEmpty() && deploymentTargets) {
            throw new AwsException("ValidationError", "Cannot specify both Accounts and DeploymentTargets", 400);
        }
        if (targets.accounts().isEmpty() && !deploymentTargets) {
            throw new AwsException("ValidationError",
                    "Accounts or DeploymentTargets must contain at least one value.", 400);
        }
        if (deploymentTargets && !isServiceManaged(stackSet)) {
            throw new AwsException("ValidationError",
                    "StackSets with SELF_MANAGED permission model can only have accounts as target", 400);
        }
        if (!targets.accounts().isEmpty() && isServiceManaged(stackSet)) {
            throw new AwsException("ValidationError",
                    "StackSets with SERVICE_MANAGED permission model can only have OrganizationalUnit as target", 400);
        }
        if (targets.accountFilterType() != null && !ACCOUNT_FILTER_TYPES.contains(targets.accountFilterType())) {
            throw new AwsException("ValidationError",
                    "AccountFilterType must be one of " + String.join(", ", ACCOUNT_FILTER_TYPES) + ".", 400);
        }
        targets.accounts().forEach(StackSetService::validateAccountId);
        targets.unitAccounts().forEach(StackSetService::validateAccountId);
        targets.organizationalUnits().forEach(StackSetService::validateOuOrRoot);
    }

    private void validateRegions(List<String> regions) {
        if (regions == null || regions.isEmpty()) {
            throw new AwsException("ValidationError", "Regions must contain at least one value.", 400);
        }
        if (regions.stream().anyMatch(region -> region == null || !REGION_PATTERN.matcher(region).matches())) {
            throw new AwsException("ValidationError", "Regions contains an invalid region name.", 400);
        }
    }

    /**
     * CreateStackInstances, DeleteStackInstances, UpdateStackInstances and DescribeStackInstance name a Region no
     * partition publishes: the first such Region is named and the whole call is refused, measured on AWS (us-east-1,
     * 2026-12-17). ListStackInstances takes the Region as a filter and is not validated.
     */
    private void requireKnownRegions(List<String> regions) {
        regions.stream().filter(region -> regionResolver != null && regionResolver.refusesRegion(region)).findFirst()
                .ifPresent(region -> {
                    throw new AwsException("ValidationError", "Region " + region + " is not supported", 400);
                });
    }

    /** The root and organizational units that an instance of a service-managed stack set was made for. */
    public static Set<String> deploymentTargetsFor(StackInstance instance) {
        LinkedHashSet<String> targets = new LinkedHashSet<>();
        if (instance.getDeploymentTargetIds() != null) {
            targets.addAll(instance.getDeploymentTargetIds());
        }
        if (targets.isEmpty() && instance.getOrganizationalUnitId() != null) {
            targets.add(instance.getOrganizationalUnitId());
        }
        return targets;
    }

    private static void applyDeploymentTargets(StackInstance instance, Set<String> targets) {
        List<String> orderedTargets = new ArrayList<>(targets);
        instance.setDeploymentTargetIds(orderedTargets);
        instance.setOrganizationalUnitId(orderedTargets.isEmpty() ? null : orderedTargets.getFirst());
    }

    private record DeletedStackSet(StackSet summary, String accountId, String region, Instant until) {}

    private record TargetAccount(String accountId, Set<String> organizationalUnitIds) {}

    /**
     * Deploys what the stack set describes now to an instance it has. An instance whose stack is terminal, by a
     * delete that failed or a phase some earlier operation abandoned, is one the single-stack engine refuses to update.
     * That is one instance failing, not a malformed request: AWS leaves such an instance INOPERABLE, updates the rest,
     * and reports the operation FAILED. Deploying into it anyway would raise the refusal and fail the whole call with a
     * 400.
     */
    private StackInstance updateInstance(StackSet ss, StackInstance instance, Map<String, String> overrides) {
        String stackStatus = instance.getStackName() == null ? null
                : cfnService.stackStatus(instance.getStackName(), instance.getRegion(), instance.getAccount());
        if (CloudFormationService.refusesUpdate(stackStatus)) {
            instance.setStatus("INOPERABLE");
            instance.setDetailedStatus("FAILED");
            instance.setStatusReason("Stack instance is in " + stackStatus + " state and can not be updated");
            return instance;
        }
        // An instance whose stack failed to create has none: that stack was deleted, or not begun with.
        return stackStatus == null
                ? deployInstance(ss, instance.getAccount(), instance.getRegion(), overrides, INSTANCE_CHANGE_SET,
                        "CREATE")
                : deployInstance(ss, instance.getAccount(), instance.getRegion(), overrides, UPDATE_CHANGE_SET,
                        "UPDATE");
    }

    /**
     * Drives the single-stack engine to materialize one instance's resources into the target
     * account's namespace, then returns a {@link StackInstance} describing it.
     */
    private StackInstance deployInstance(StackSet ss, String account, String region, Map<String, String> overrides,
                                         String changeSetName, String changeSetType) {
        String stackName = resolveInstanceStackName(ss.getStackSetName(), account, region);
        Map<String, String> parameters = new LinkedHashMap<>(ss.getParameters());
        parameters.putAll(overrides);
        String updatedStack = "UPDATE".equals(changeSetType) ? stackName : null;
        StackSetRoles roles = roles(ss);
        Optional<String> refusal = cfnService.stackSetRoleRefusal(account, region, roles)
                .or(() -> cfnService.instanceParameterRefusal(updatedStack, ss.getTemplateBody(), parameters,
                        region, account));
        if (refusal.isPresent()) {
            Stack former = updatedStack == null ? null : deployedStack(updatedStack, region, account);
            StackInstance refused = newInstance(ss, account, region);
            refused.setStackName(stackName);
            refused.setStackId(former == null ? null : former.getStackId());
            markOutdated(refused);
            refused.setDetailedStatus("FAILED");
            refused.setStatusReason(refusal.get());
            return refused;
        }
        // The change set is made in the target account, as the instance, so AWS::AccountId-based conditions
        // and the parameters it reads are those of the account the instance executes in.
        ChangeSet changeSet = cfnService.createChangeSet(stackName, changeSetName, changeSetType,
                ss.getTemplateBody(), null, parameters, ss.getCapabilities(), ss.getTags(), region, account, roles);
        // An instance whose stack already has what the stack set describes is left as it is, as on
        // AWS: executing its change set, which has nothing to change, would update the stack anyway.
        // An update whose change set failed for another reason leaves the stack as it is too, and the instance failed.
        // That change set is the engine's own and is not left behind.
        String unchangedReason = updatedStack != null && changeSet != null && "FAILED".equals(changeSet.getStatus())
                ? changeSet.getStatusReason() : null;
        boolean nothingToChange = CloudFormationService.NO_CHANGES_REASON.equals(unchangedReason);
        if (unchangedReason != null) {
            RequestScopes.runAs(account, region, () -> cfnService.deleteChangeSet(stackName, changeSetName, region));
        } else {
            await(cfnService.executeChangeSet(stackName, changeSetName, region, account, roles));
        }

        StackInstance inst = newInstance(ss, account, region);
        inst.setStackName(stackName);
        // A stack that failed to create is deleted, and only its id still names it.
        String stackId = changeSet != null ? changeSet.getStackId() : null;
        Stack stack = deployedStack(stackId != null ? stackId : stackName, region, account);
        if (stack != null && stack.getStackId() != null) {
            stackId = stack.getStackId();
        }
        inst.setStackId(stackId != null ? stackId : AwsArnUtils.Arn.of("cloudformation", region, account,
                CloudFormationResourceType.STACK.prefix() + stackName).toString());
        String stackStatus = stack == null ? null : stack.getStatus();
        // Only a clean create/update is a success. A failed resource deletes the stack or rolls it back, so
        // its terminal status is DELETE_COMPLETE or UPDATE_ROLLBACK_COMPLETE (not *_FAILED) — treat anything
        // else as a failed instance so the operation status reflects it. A stack with nothing to change
        // accepted the preflight and already has what the stack set describes, whatever status an
        // earlier rolled-back update left it in.
        if (nothingToChange) {
            inst.setDetailedStatus("SUCCEEDED");
        } else if (unchangedReason != null || !"CREATE_COMPLETE".equals(stackStatus)
                && !"UPDATE_COMPLETE".equals(stackStatus)) {
            markOutdated(inst);
            inst.setDetailedStatus("FAILED");
            inst.setStatusReason(unchangedReason != null || stack == null ? unchangedReason
                    : CloudFormationService.failureCause(stack));
        } else {
            inst.setDetailedStatus("SUCCEEDED");
        }
        return inst;
    }

    private static StackInstance newInstance(StackSet stackSet, String account, String region) {
        StackInstance instance = new StackInstance();
        instance.setStackSetId(stackSet.getStackSetId());
        instance.setStackSetName(stackSet.getStackSetName());
        instance.setAccount(account);
        instance.setRegion(region);
        return instance;
    }

    private StackSetRoles roles(StackSet stackSet) {
        return new StackSetRoles(stackSetArn(stackSet, regionResolver.getRegion()), isServiceManaged(stackSet),
                stackSet.getAdministrationRoleArn(), stackSet.getExecutionRoleName(),
                stackSet.getDelegatedRoleBoundaryArn());
    }

    private static boolean isServiceManaged(StackSet stackSet) {
        return "SERVICE_MANAGED".equals(stackSet.getPermissionModel());
    }

    /** The stack an instance was deployed to, or null for a deleted one that Floci no longer keeps. */
    private Stack deployedStack(String stackNameOrId, String region, String account) {
        try {
            List<Stack> stacks = cfnService.describeStacks(stackNameOrId, region, account);
            return stacks.isEmpty() ? null : stacks.getFirst();
        } catch (AwsException e) {
            if ("ValidationError".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    private StackSetOperation newOperation(StackSet stackSet, String action, String operationId,
                                           StackSetOperationPreferences preferences) {
        StackSetOperation op = new StackSetOperation(operationId, stackSet.getStackSetName(), action);
        op.setStackSetId(stackSet.getStackSetId());
        op.setCreationTimestamp(clock.instant());
        op.setStatus("RUNNING");
        op.setOperationPreferences(storedPreferences(preferences));
        return op;
    }

    /** The preferences an operation keeps: a copy, and none when the request set no member. */
    private static StackSetOperationPreferences storedPreferences(StackSetOperationPreferences preferences) {
        if (preferences == null || preferences.setsNothing()) {
            return null;
        }
        StackSetOperationPreferences copy = new StackSetOperationPreferences();
        copy.setRegionConcurrencyType(preferences.getRegionConcurrencyType());
        copy.setRegionOrder(preferences.getRegionOrder());
        copy.setFailureToleranceCount(preferences.getFailureToleranceCount());
        copy.setFailureTolerancePercentage(preferences.getFailureTolerancePercentage());
        copy.setMaxConcurrentCount(preferences.getMaxConcurrentCount());
        copy.setMaxConcurrentPercentage(preferences.getMaxConcurrentPercentage());
        copy.setConcurrencyMode(preferences.getConcurrencyMode());
        return copy;
    }

    /**
     * Refuses preferences StackSets would, before an operation is recorded: each of the two tolerance members and the
     * two concurrency members is given as a count or a percentage but not both, the values stay in their ranges and
     * the Regions in the order are Region names.
     */
    public static void requireValidPreferences(StackSetOperationPreferences preferences) {
        if (preferences == null) {
            return;
        }
        requireOneOf("regionConcurrencyType", preferences.getRegionConcurrencyType(), REGION_CONCURRENCY_TYPES);
        requireOneOf("concurrencyMode", preferences.getConcurrencyMode(), CONCURRENCY_MODES);
        if (preferences.getFailureToleranceCount() != null && preferences.getFailureTolerancePercentage() != null) {
            throw preferenceError("Specify either FailureToleranceCount or FailureTolerancePercentage, but not both.");
        }
        if (preferences.getMaxConcurrentCount() != null && preferences.getMaxConcurrentPercentage() != null) {
            throw preferenceError("Specify either MaxConcurrentCount or MaxConcurrentPercentage, but not both.");
        }
        requireWithin("failureToleranceCount", preferences.getFailureToleranceCount(), 0, Integer.MAX_VALUE);
        requireWithin("failureTolerancePercentage", preferences.getFailureTolerancePercentage(), 0, 100);
        requireWithin("maxConcurrentCount", preferences.getMaxConcurrentCount(), 1, Integer.MAX_VALUE);
        requireWithin("maxConcurrentPercentage", preferences.getMaxConcurrentPercentage(), 1, 100);
        if (preferences.getRegionOrder().size() > 128) {
            throw preferenceError("RegionOrder must contain at most 128 Regions.");
        }
        for (String region : preferences.getRegionOrder()) {
            if (region == null || !REGION_PATTERN.matcher(region).matches()) {
                throw preferenceError("RegionOrder must contain Region names.");
            }
        }
    }

    private static void requireWithin(String member, Integer value, int minimum, int maximum) {
        String violation = value == null ? null
                : SmithyValidationErrors.outOfRange("operationPreferences." + member, value, minimum, maximum);
        if (violation != null) {
            throw SmithyValidationErrors.validationError(violation);
        }
    }

    private static void requireOneOf(String member, String value, List<String> values) {
        if (value != null && !values.contains(value)) {
            throw SmithyValidationErrors.validationError(
                    SmithyValidationErrors.notInEnum(value, "operationPreferences." + member, values));
        }
    }

    private static AwsException preferenceError(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    /**
     * Refuses a body that is no template, or a template holding a null value, before the stack set
     * stores it, as CreateStackSet and UpdateStackSet do (measured, eu-west-1, 2026-10-20 and
     * 2026-10-21). StackSets passes CloudFormation's message on with the details of the service
     * exception it came in.
     */
    private void requireValidTemplate(String templateBody) {
        try {
            cfnService.requireValidTemplate(templateBody);
        } catch (AwsException e) {
            throw new AwsException(e.getErrorCode(), CloudFormationTemplateEngine.sdkErrorMessage(
                    e.getMessage(), "AmazonCloudFormation", e.getHttpStatus(), e.getErrorCode()), e.getHttpStatus());
        }
    }

    /** The stack set of that name in the request's Region; another Region's is not found, as one that doesn't exist. */
    private StackSet getStackSetOrThrow(String name) {
        return stackSets.get(name)
                .orElseThrow(() -> new AwsException("StackSetNotFoundException",
                        "StackSet " + name + " not found", 404));
    }

    private static String instanceStackName(String stackSetName, String account) {
        return "StackSet-" + stackSetName + "-" + account;
    }

    private String resolveInstanceStackName(String stackSetName, String account, String region) {
        StackInstance existing = instances.get(instanceKey(stackSetName, account, region)).orElse(null);
        if (existing != null && existing.getStackName() != null) {
            return existing.getStackName();
        }
        String name = instanceStackName(stackSetName, account);
        String status = cfnService.stackStatus(name, region, account);
        if (status != null && !"DELETE_COMPLETE".equals(status)) {
            String suffix = "-" + UUID.randomUUID();
            return name.substring(0, Math.min(name.length(), 128 - suffix.length())) + suffix;
        }
        return name;
    }

    private static String instanceKey(String stackSetName, String account, String region) {
        return stackSetName + ":" + account + ":" + region;
    }

    /**
     * Waits for an instance operation to complete. Returns {@code true} if it finished cleanly and
     * {@code false} if it failed (the failure is logged). Callers that must react to a failure —
     * {@link #deleteStackInstances} cannot drop an instance whose underlying stack delete failed —
     * inspect the result; fire-and-forget callers can ignore it.
     */
    private boolean await(Future<?> future) {
        try {
            future.get();
            return true;
        } catch (InterruptedException e) {
            // Restore the interrupt flag so a shutdown signal (e.g. Quarkus interrupting the backing
            // ExecutorService) propagates instead of being swallowed and letting the thread run on.
            Thread.currentThread().interrupt();
            LOG.warnv("StackSet instance execution interrupted: {0}", e.getMessage());
            return false;
        } catch (Exception e) {
            LOG.warnv("StackSet instance execution failed: {0}", e.getMessage());
            return false;
        }
    }
}
