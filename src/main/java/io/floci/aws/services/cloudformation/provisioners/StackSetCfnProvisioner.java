package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.InstanceOverrides;
import io.floci.aws.services.cloudformation.StackSetService;
import io.floci.aws.services.cloudformation.StackSetService.InstanceTargets;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetAutoDeploymentTarget;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::CloudFormation::StackSet}: the stack set, then a stack instance in every account and
 * Region its {@code StackInstancesGroup} names, through {@link StackSetService} as the StackSets API does.
 * {@code Ref} and {@code Fn::GetAtt StackSetId} return the stack set's id. An update applies the template,
 * parameters and settings to every instance, deploys to targets the template adds, updates the instances whose
 * {@code ParameterOverrides} it changes and removes those of the targets and Regions it drops; deleting the resource
 * deletes every instance and then the stack set. An update of the instances alone leaves the stack set as it is,
 * unless its template is given by a URL, which may have another one by then: the type's published handler sends no
 * {@code UpdateStackSet} for it either.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudformation-stackset.html">AWS::CloudFormation::StackSet</a>
 * @see <a href="https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-cloudformation/blob/7245f76daea80cbd14a8ebdb9abaa4a3751c0245/aws-cloudformation-stackset/src/main/java/software/amazon/cloudformation/stackset/util/Comparator.java">Comparator.isStackSetConfigEquals</a>
 */
@ApplicationScoped
public class StackSetCfnProvisioner implements CfnResourceProvisioner {

    private static final String STACK_SET = "AWS::CloudFormation::StackSet";
    private static final String SERVICE_MANAGED = "SERVICE_MANAGED";
    private static final String UPDATE = "cloudformation:UpdateStackSet";
    /** What an update changes without a request that updates the stack set itself. */
    private static final String[] NOT_OF_THE_SET = {"StackInstancesGroup", "OperationPreferences", "CallAs"};
    private static final String CREATE_INSTANCES = "cloudformation:CreateStackInstances";
    private static final String DELETE_INSTANCES = "cloudformation:DeleteStackInstances";
    private static final String UPDATE_INSTANCES = "cloudformation:UpdateStackInstances";
    private static final Set<String> ACCOUNT_FILTERS = Set.of("NONE", "INTERSECTION", "DIFFERENCE");
    /** Marks the snapshot of an update that changed the instances and not the stack set. */
    private static final String INSTANCES_ALONE = "instancesAlone";
    private static final String OVERRIDES = "overrides";
    private static final TypeReference<Map<String, Map<String, String>>> OVERRIDES_TYPE = new TypeReference<>() { };
    private static final String CURRENT_INSTANCES = "currentInstances";
    private static final TypeReference<Set<String>> INSTANCES_TYPE = new TypeReference<>() { };
    /** The accounts the template took of each unit before the update, and those it takes with it. */
    private static final String FORMER_ACCOUNTS = "formerAccounts";
    private static final String TAKEN_ACCOUNTS = "takenAccounts";
    private static final String FORMER_INSTANCES = "formerInstances";
    private static final TypeReference<Map<String, Map<String, AccountSelection>>> ACCOUNTS_TYPE =
            new TypeReference<>() { };
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final CreateOnlyInputs CREATE_ONLY_INPUTS =
            new CreateOnlyInputs("__FlociStackSetInputs", "__FlociStackSetPriorInputs");

    private final Instance<StackSetService> stackSetService;
    private final Instance<CloudFormationService> cfnService;
    private final CfnResourceAccess access;

    @Inject
    public StackSetCfnProvisioner(Instance<StackSetService> stackSetService, Instance<CloudFormationService> cfnService,
                                  CfnResourceAccess access) {
        this.stackSetService = stackSetService;
        this.cfnService = cfnService;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(STACK_SET);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String permissionModel = ctx.resolveOptional(props, "PermissionModel");
        if (permissionModel == null || permissionModel.isBlank()) {
            throw new AwsException("ValidationError", "PermissionModel is required for AWS::CloudFormation::StackSet", 400);
        }
        String explicitName = ctx.resolveOptional(props, "StackSetName");
        if (explicitName == null || explicitName.isBlank()) {
            throw new AwsException("ValidationError", "StackSetName is required for AWS::CloudFormation::StackSet", 400);
        }
        StackSetService stackSets = stackSetService.get();
        String templateUrl = ctx.resolveOptional(props, "TemplateURL");
        String templateBody = cfnService.get().resolveTemplateBody(
                ctx.resolveOptional(props, "TemplateBody"), templateUrl, ctx.region());
        Map<String, String> parameters = resolveParameters(props, "Parameters", ctx);
        List<String> capabilities = ctx.resolveStringList(props, "Capabilities");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String description = ctx.resolveOptional(props, "Description");
        String administrationRoleArn = ctx.resolveOptionalWritten(props, "AdministrationRoleARN");
        String executionRoleName = ctx.resolveOptionalWritten(props, "ExecutionRoleName");
        JsonNode autoDeployment = props.path("AutoDeployment");
        List<InstanceGroup> groups = resolveGroups(props, SERVICE_MANAGED.equals(permissionModel), ctx);
        for (JsonNode entry : groupEntries(props, ctx)) {
            if (ctx.resolveOptionalWritten(entry.path("DeploymentTargets"), "AccountsUrl") != null) {
                throw invalid("DeploymentTargets.AccountsUrl is not supported. Give the accounts as Accounts.");
            }
        }
        requireDistinctInstances(groups, SERVICE_MANAGED.equals(permissionModel));
        StackSetOperationPreferences preferences = resolvePreferences(props, ctx);

        if (ctx.isUpdate()) {
            if (retainsFailedUpdateState(r) && ctx.owesUndo()) {
                ctx.finishUndo(r, () -> rollbackUpdate(r));
            }
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String inputs = createOnlyInputs(explicitName, permissionModel);
        Runnable create = () -> {
            ctx.requireCreate(r, props);
            // The rollback of a stack set made here deletes it; it undoes no earlier update of the one before it.
            r.getAttributes().remove(CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR);
            String name = explicitName;
            StackSet stackSet = stackSets.createStackSet(name, templateBody, parameters, capabilities, tags, description,
                    permissionModel,
                    Boolean.TRUE.equals(optionalBoolean(autoDeployment, "Enabled", ctx)),
                    Boolean.TRUE.equals(optionalBoolean(autoDeployment, "RetainStacksOnAccountRemoval", ctx)),
                    Boolean.TRUE.equals(optionalBoolean(props.path("ManagedExecution"), "Active", ctx)),
                    administrationRoleArn, executionRoleName);
            setIdentity(r, stackSet);
            CREATE_ONLY_INPUTS.record(r, ctx, attributesBefore, inputs);
            ReplacementCleanup.record(r, ctx, attributesBefore);
            CfnRollback.guarded(r, ctx, true, () -> delete(STACK_SET, stackSet.getStackSetId(), ctx.region()), () -> { },
                    () -> {
                        for (InstanceGroup group : groups) {
                            ctx.requireUpdateCall(r, CREATE_INSTANCES,
                                    instancesIn(stackSet, group.targets().regions()));
                        }
                        createInstances(stackSets, name, groups, preferences);
                    });
        };
        boolean updating = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        if (updating) {
            boolean updated = stackSets.mutateStackSetResource(ctx.priorPhysicalId(), stackSet -> {
                String name = stackSet.getStackSetName();
                String priorInputs = CREATE_ONLY_INPUTS.read(attributesBefore);
                if (priorInputs == null) {
                    priorInputs = createOnlyInputs(ctx.previouslyDeclared("StackSetName") ? name : null,
                            stackSet.getPermissionModel());
                }
                if (!inputs.equals(priorInputs)) {
                    try {
                        if (name.equals(explicitName)) {
                            throw CfnExceptions.customNamedReplacement(name);
                        }
                        create.run();
                    } catch (RuntimeException e) {
                        if (ctx.priorPhysicalId().equals(r.getPhysicalId())) {
                            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
                        }
                        throw e;
                    }
                    return;
                }
                boolean updatesSet = templateUrl != null || !ctx.leavesAllBut(STACK_SET, props, NOT_OF_THE_SET);
                if (updatesSet) {
                    // It writes the template, the roles and the settings whichever of them changed, so the right to
                    // tag is not enough for a change of the tags.
                    access.requireAction(UPDATE, UPDATE, updateOf(stackSet, templateUrl, tags), ctx.region());
                }
                boolean serviceManaged = SERVICE_MANAGED.equals(stackSet.getPermissionModel());
                List<InstanceGroup> formerGroups = resolveGroups(ctx.priorValues(), serviceManaged, ctx);
                StackSetTargets deployed = deployedTargets(stackSets, name, serviceManaged)
                        .selectedAs(targetsOf(formerGroups, serviceManaged));
                StackSetTargets wanted = targetsOf(groups, serviceManaged);
                StackSetTargets dropped = deployed.without(wanted);
                requireInstances(r, CREATE_INSTANCES, DELETE_INSTANCES, stackSet, wanted.without(deployed), ctx);
                requireInstances(r, DELETE_INSTANCES, CREATE_INSTANCES, stackSet, dropped, ctx);
                List<InstanceGroup> overridden = overriddenAnew(groups, formerGroups, deployed, serviceManaged);
                for (InstanceGroup group : overridden) {
                    ctx.requireUpdateCall(r, UPDATE_INSTANCES, instancesIn(stackSet, group.targets().regions()));
                    ctx.undoneBy(r, UPDATE_INSTANCES, instancesIn(stackSet, group.targets().regions()));
                }
                Map<String, String> given = ctx.leavesTags(r) ? stackSet.getTags()
                        : MovedTags.whole(r, stackSet.getTags(), tags, ctx);
                ObjectNode snapshot = MAPPER.createObjectNode().put("account", ctx.accountId()).put("region", ctx.region());
                snapshot.set("stackSet", MAPPER.valueToTree(stackSet));
                snapshot.set("targets", MAPPER.valueToTree(deployed.regions()));
                snapshot.set(FORMER_ACCOUNTS, MAPPER.valueToTree(deployed.asMap()));
                snapshot.set(TAKEN_ACCOUNTS, MAPPER.valueToTree(wanted.asMap()));
                snapshot.set(FORMER_INSTANCES,
                        MAPPER.valueToTree(instancesByTarget(stackSets, name, serviceManaged).asMap()));
                snapshot.set(OVERRIDES, MAPPER.valueToTree(stackSets.parameterOverrides(name)));
                snapshot.set(CURRENT_INSTANCES, MAPPER.valueToTree(stackSets.currentInstances(name)));
                if (updatesSet) {
                    ObjectNode former = ctx.priorValues();
                    ctx.undoneBy(r, CfnHandlerAccess.request(UPDATE, UPDATE), updateOf(stackSet,
                            former == null ? null : JsonNodes.asText(former.path("TemplateURL"), null),
                            stackSet.getTags()));
                } else {
                    snapshot.put(INSTANCES_ALONE, true);
                }
                r.getAttributes().put(CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
                if (updatesSet) {
                    requireSuccess(stackSets.updateStackSetResource(name, templateBody, parameters, capabilities,
                            given, description,
                            optionalBoolean(autoDeployment, "Enabled", ctx),
                            optionalBoolean(autoDeployment, "RetainStacksOnAccountRemoval", ctx),
                            optionalBoolean(props.path("ManagedExecution"), "Active", ctx),
                            administrationRoleArn, executionRoleName, preferences));
                }
                createInstances(stackSets, name, groups, preferences);
                for (InstanceGroup group : overridden) {
                    requireSuccess(stackSets.updateStackInstances(name, group.targets(), preferences,
                            group.toOverrides()));
                }
                removeTargets(stackSets, name, serviceManaged, dropped, preferences);
                setIdentity(r, stackSet);
                CREATE_ONLY_INPUTS.record(r, ctx, attributesBefore, inputs);
                ReplacementCleanup.record(r, ctx, attributesBefore);
            });
            if (!updated) {
                throw new AwsException("StackSetNotFoundException", "The original StackSet no longer exists", 404);
            }
            return;
        }
        create.run();
    }

    private static String createOnlyInputs(String name, String permissionModel) {
        return MAPPER.createObjectNode().put("name", name).put("permissionModel", permissionModel).toString();
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR);
        CREATE_ONLY_INPUTS.clearPrior(resource);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR);
        CREATE_ONLY_INPUTS.clearPrior(resource);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        ReplacementCleanup.mergeDisplaced(previous, attempted);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return retainsFailedUpdateState(resource);
    }

    /** Not where the snapshot is that of an update that succeeded and whose rollback was skipped. */
    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus()) && retainsFailedUpdateState(resource);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR, before -> RequestScopes.callAs(
                CfnRollback.snapshotText(before, "account"), CfnRollback.snapshotText(before, "region"), () -> {
                    StackSetService stackSets = stackSetService.get();
                    StackSet held = stackSets.describeStackSet(
                            CfnRollback.snapshotText(before.path("stackSet"), "stackSetName"));
                    before.set("targets", MAPPER.valueToTree(deployedTargets(stackSets, held.getStackSetName(),
                            SERVICE_MANAGED.equals(held.getPermissionModel())).regions()));
                    if (before.has(OVERRIDES)) {
                        before.set(OVERRIDES, MAPPER.valueToTree(stackSets.parameterOverrides(held.getStackSetName())));
                    }
                    return before.set("stackSet", MAPPER.valueToTree(held));
                }));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return CfnRollback.owedUntilDone(resource, () -> restoreUpdate(resource));
    }

    private boolean restoreUpdate(StackResource resource) {
        String attemptedId = resource.getPhysicalId();
        boolean hasPriorInputs = CREATE_ONLY_INPUTS.hasPrior(resource);
        try {
            JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR);
            if (snapshot != null) {
                restoreUpdateSnapshot(snapshot);
                resource.getAttributes().remove(CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR);
                ReplacementCleanup.rollback(resource, this::delete);
                return true;
            }
            return ReplacementCleanup.rollback(resource, this::delete);
        } finally {
            if (hasPriorInputs && !Objects.equals(attemptedId, resource.getPhysicalId())) {
                CREATE_ONLY_INPUTS.restorePrior(resource);
            }
        }
    }

    private void restoreUpdateSnapshot(JsonNode snapshot) {
        StackSet prior = MAPPER.convertValue(snapshot.path("stackSet"), StackSet.class);
        boolean serviceManaged = SERVICE_MANAGED.equals(prior.getPermissionModel());
        StackSetTargets inPlace = new StackSetTargets();
        snapshot.path("targets").properties().forEach(target -> {
            List<String> regions = new ArrayList<>();
            target.getValue().forEach(region -> regions.add(JsonNodes.asText(region)));
            inPlace.add(target.getKey(), regions, AccountSelection.ALL);
        });
        StackSetTargets former = inPlace.selectedAs(accountsIn(snapshot, FORMER_ACCOUNTS));
        StackSetTargets taken = accountsIn(snapshot, TAKEN_ACCOUNTS);
        StackSetTargets instancesBefore = accountsIn(snapshot, FORMER_INSTANCES);
        Map<String, Map<String, String>> overrides = snapshot.has(OVERRIDES)
                ? MAPPER.convertValue(snapshot.path(OVERRIDES), OVERRIDES_TYPE) : Map.of();
        Set<String> currentBefore = snapshot.has(CURRENT_INSTANCES)
                ? MAPPER.convertValue(snapshot.path(CURRENT_INSTANCES), INSTANCES_TYPE) : Set.of();
        boolean restored = RequestScopes.callAs(JsonNodes.asText(snapshot.path("account")), JsonNodes.asText(snapshot.path("region")),
                () -> {
                    StackSetService stackSets = stackSetService.get();
                    return stackSets.mutateStackSetResource(prior.getStackSetId(), current -> {
                        String name = prior.getStackSetName();
                        StackSetTargets added = deployedTargets(stackSets, name, serviceManaged).selectedAs(taken)
                                .without(former).without(instancesBefore);
                        // An instance from before the update keeps its stack, whatever target the update added to it.
                        StackSetTargets addedToFormer = added.and(instancesByTarget(stackSets, name, serviceManaged)
                                .coveredBy(instancesBefore));
                        removeTargets(stackSets, name, serviceManaged, added.without(addedToFormer), null);
                        if (!snapshot.has(INSTANCES_ALONE)) {
                            // Before anything is deployed again, which is done as the roles the stack set names.
                            stackSets.restoreRoles(name, prior.getAdministrationRoleArn(),
                                    prior.getExecutionRoleName());
                        }
                        if (snapshot.has(OVERRIDES)) {
                            stackSets.restoreParameterOverrides(name, overrides, currentBefore,
                                            snapshot.has(INSTANCES_ALONE))
                                    .ifPresent(StackSetCfnProvisioner::requireSuccess);
                        }
                        if (!snapshot.has(INSTANCES_ALONE)) {
                            requireSuccess(stackSets.updateStackSetResource(name, prior.getTemplateBody(),
                                    prior.getParameters(), prior.getCapabilities(), prior.getTags(),
                                    prior.getDescription(), serviceManaged ? prior.isAutoDeploymentEnabled() : null,
                                    prior.isRetainStacksOnAccountRemoval(), prior.isManagedExecutionActive()));
                        }
                        for (StackSetTargets.Part part : former.parts()) {
                            requireSuccess(stackSets.createStackInstances(name, instancesOf(part, serviceManaged), null,
                                    StackSetService.overridesIn(overrides)));
                        }
                        // With another target left, a delete takes only its own from the instance.
                        removeTargets(stackSets, name, serviceManaged, addedToFormer.coveredBy(
                                instancesByTarget(stackSets, name, serviceManaged)), null);
                    });
                });
        if (!restored) {
            throw new AwsException("StackSetNotFoundException", "The original StackSet no longer exists", 404);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        StackSetService stackSets = stackSetService.get();
        stackSets.mutateStackSetResource(physicalId, stackSet -> {
            for (Set<String> regions : deployedTargets(stackSets, stackSet.getStackSetName(), false).regionSets()) {
                access.require(DELETE_INSTANCES, instancesIn(stackSet, regions), region);
            }
            stackSets.deleteStackSetWithInstances(stackSet.getStackSetName());
        });
    }

    /**
     * One {@code StackInstancesGroup} entry: the instances it names, and the parameters that have a value of their own
     * in them.
     */
    private record InstanceGroup(InstanceTargets targets, Map<String, String> overrides) {

        List<String> named(boolean serviceManaged) {
            return serviceManaged ? targets.organizationalUnits() : targets.accounts();
        }

        AccountSelection selection() {
            return AccountSelection.of(targets.accountFilterType(), targets.unitAccounts());
        }

        InstanceOverrides toOverrides() {
            return (account, region, present) -> overrides;
        }
    }

    private static void setIdentity(StackResource r, StackSet stackSet) {
        r.setPhysicalId(stackSet.getStackSetId());
        r.getAttributes().put("StackSetId", stackSet.getStackSetId());
    }

    private static void createInstances(StackSetService stackSets, String name, List<InstanceGroup> groups,
                                        StackSetOperationPreferences preferences) {
        for (InstanceGroup group : groups) {
            requireSuccess(stackSets.createStackInstances(name, group.targets(), preferences, group.toOverrides()));
        }
    }

    /**
     * The instances in {@code deployed}, one group for each target, whose overrides {@code groups} gives otherwise than
     * {@code former}, the previous template's groups. An override changed outside the stack stays until the template
     * changes it: the type's published handler compares the two templates as well, in the InstancesAnalyzer beside the
     * Comparator linked above.
     */
    private static List<InstanceGroup> overriddenAnew(List<InstanceGroup> groups, List<InstanceGroup> former,
                                                      StackSetTargets deployed, boolean serviceManaged) {
        Map<List<String>, Map<String, String>> before = new HashMap<>();
        for (InstanceGroup group : former) {
            for (String target : group.named(serviceManaged)) {
                group.targets().regions().forEach(region ->
                        before.putIfAbsent(List.of(target, region), group.overrides()));
            }
        }
        List<InstanceGroup> changed = new ArrayList<>();
        for (InstanceGroup group : groups) {
            StackSetTargets kept = new StackSetTargets();
            for (String target : group.named(serviceManaged)) {
                for (String region : group.targets().regions()) {
                    AccountSelection selection = deployed.in(target, region).and(group.selection());
                    if (!selection.takesNone()
                            && !group.overrides().equals(before.getOrDefault(List.of(target, region), Map.of()))) {
                        kept.add(target, List.of(region), selection);
                    }
                }
            }
            kept.parts().forEach(part ->
                    changed.add(new InstanceGroup(instancesOf(part, serviceManaged), group.overrides())));
        }
        return changed;
    }

    /**
     * The targets in place and their Regions, read before an update deploys anything: the targets recorded for a
     * service-managed stack set, which also covers a target that has no instance, and the instances of a
     * self-managed one.
     */
    private static StackSetTargets deployedTargets(StackSetService stackSets, String name, boolean serviceManaged) {
        StackSetTargets deployed = new StackSetTargets();
        if (serviceManaged) {
            for (StackSetAutoDeploymentTarget target : stackSets.listStackSetAutoDeploymentTargets(name)) {
                deployed.add(target.getOrganizationalUnitId(), target.getRegions(), AccountSelection.ALL);
            }
        } else {
            for (StackInstance instance : stackSets.listStackInstances(name, null, null)) {
                deployed.add(instance.getAccount(), List.of(instance.getRegion()), AccountSelection.ALL);
            }
        }
        return deployed;
    }

    /** The accounts that have an instance of a service-managed stack set, by the targets it was made for. */
    private static StackSetTargets instancesByTarget(StackSetService stackSets, String name, boolean serviceManaged) {
        StackSetTargets made = new StackSetTargets();
        if (serviceManaged) {
            for (StackInstance instance : stackSets.listStackInstances(name, null, null)) {
                AccountSelection account = new AccountSelection(false, Set.of(instance.getAccount()));
                StackSetService.deploymentTargetsFor(instance)
                        .forEach(target -> made.add(target, List.of(instance.getRegion()), account));
            }
        }
        return made;
    }

    /** The targets the groups of a template name. */
    private static StackSetTargets targetsOf(List<InstanceGroup> groups, boolean serviceManaged) {
        StackSetTargets named = new StackSetTargets();
        for (InstanceGroup group : groups) {
            for (String target : group.named(serviceManaged)) {
                named.add(target, group.targets().regions(), group.selection());
            }
        }
        return named;
    }

    private static StackSetTargets accountsIn(JsonNode snapshot, String member) {
        return snapshot.has(member) ? StackSetTargets.of(MAPPER.convertValue(snapshot.path(member), ACCOUNTS_TYPE))
                : new StackSetTargets();
    }

    /** The instances of {@code part}, as a request names them. */
    private static InstanceTargets instancesOf(StackSetTargets.Part part, boolean serviceManaged) {
        List<String> target = List.of(part.target());
        return serviceManaged
                ? new InstanceTargets(null, target, part.regions(), List.copyOf(part.selection().accounts()),
                        part.selection().filter())
                : new InstanceTargets(target, null, part.regions(), null, null);
    }

    /**
     * Requires what the requests for the instances of {@code targets} need, which what creates or updates the set does
     * not: one for each set of Regions that a target, or several of them, has.
     */
    private static void requireInstances(StackResource r, String operation, String undo, StackSet stackSet,
                                         StackSetTargets targets, ProvisionContext ctx) {
        for (Set<String> regions : targets.regionSets()) {
            ctx.requireUpdateCall(r, operation, instancesIn(stackSet, regions));
            ctx.undoneBy(r, undo, instancesIn(stackSet, regions));
        }
    }

    /** What a policy's condition may read of the request for instances of the stack set in {@code regions}. */
    private static ObjectNode instancesIn(StackSet stackSet, Collection<String> regions) {
        ObjectNode request = ofStackSet(stackSet);
        regions.forEach(request.putArray("Regions")::add);
        return request;
    }

    private static ObjectNode ofStackSet(StackSet stackSet) {
        return MAPPER.createObjectNode().put("StackSetName", stackSet.getStackSetId());
    }

    /** What a policy's condition may read of the request that updates the stack set. */
    private static ObjectNode updateOf(StackSet stackSet, String templateUrl, Map<String, String> tags) {
        ObjectNode request = ofStackSet(stackSet);
        if (templateUrl != null) {
            request.put("TemplateURL", templateUrl);
        }
        ArrayNode given = request.putArray("Tags");
        tags.forEach((key, value) -> given.addObject().put("Key", key).put("Value", value));
        return request;
    }

    /** Deletes the instances of {@code dropped}, the targets and Regions the template no longer names. */
    private static void removeTargets(StackSetService stackSets, String name, boolean serviceManaged,
                                      StackSetTargets dropped, StackSetOperationPreferences preferences) {
        for (StackSetTargets.Part part : dropped.parts()) {
            requireSuccess(stackSets.deleteStackInstances(name, instancesOf(part, serviceManaged), preferences));
        }
    }

    private static void requireSuccess(StackSetOperation operation) {
        if ("FAILED".equals(operation.getStatus()) || "STOPPED".equals(operation.getStatus())) {
            throw new AwsException("ValidationError", "Stack set operation " + operation.getOperationId()
                    + " was unexpectedly stopped or failed", 400);
        }
    }

    private static List<InstanceGroup> resolveGroups(JsonNode props, boolean serviceManaged, ProvisionContext ctx) {
        List<InstanceGroup> groups = new ArrayList<>();
        for (JsonNode entry : groupEntries(props, ctx)) {
            JsonNode targets = entry.path("DeploymentTargets");
            List<String> accounts = ctx.resolveStringList(targets, "Accounts");
            List<String> units = ctx.resolveStringList(targets, "OrganizationalUnitIds");
            boolean ofUnits = serviceManaged && !units.isEmpty();
            groups.add(new InstanceGroup(new InstanceTargets(ofUnits ? null : accounts, units,
                    ctx.resolveStringList(entry, "Regions"), ofUnits ? accounts : null,
                    ofUnits ? ctx.resolveOptionalWritten(targets, "AccountFilterType") : null),
                    resolveParameters(entry, "ParameterOverrides", ctx)));
        }
        return groups;
    }

    private static JsonNode groupEntries(JsonNode props, ProvisionContext ctx) {
        JsonNode group = props == null ? MissingNode.getInstance() : props.path("StackInstancesGroup");
        JsonNode entries = group.isMissingNode() || group.isNull() ? null : ctx.engine().resolveNode(group);
        return entries == null || !entries.isArray() ? MissingNode.getInstance() : entries;
    }

    /**
     * Refuses groups that don't tell which accounts of a unit they take, or that name an instance twice, as the type's
     * published handler does. Where one takes some accounts of a unit, whether two of them have an account in common is
     * not known, so they may name the unit twice with the same overrides alone.
     *
     * @see <a href="https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-cloudformation/blob/7245f76daea80cbd14a8ebdb9abaa4a3751c0245/aws-cloudformation-stackset/src/main/java/software/amazon/cloudformation/stackset/util/Validator.java">Validator</a>
     */
    private static void requireDistinctInstances(List<InstanceGroup> groups, boolean serviceManaged) {
        boolean filters = groups.stream().anyMatch(group -> group.targets().accountFilterType() != null);
        Map<String, Map<String, String>> overrides = new HashMap<>();
        Set<List<String>> named = new HashSet<>();
        for (InstanceGroup group : groups) {
            InstanceTargets targets = group.targets();
            String filter = Objects.requireNonNullElse(targets.accountFilterType(), "NONE");
            if (!ACCOUNT_FILTERS.contains(filter)) {
                throw invalid(filter + " is not a valid AccountFilterType");
            }
            if ("NONE".equals(filter) && !targets.unitAccounts().isEmpty()) {
                throw invalid("AccountFilterType should be specified when both OrganizationalUnitIds and Accounts are "
                        + "provided");
            }
            if (!"NONE".equals(filter) && targets.unitAccounts().isEmpty()) {
                throw invalid("Accounts should be specified when Account-level Targeting is enabled");
            }
            for (String target : new LinkedHashSet<>(group.named(serviceManaged))) {
                if (filters && !group.overrides().equals(
                        overrides.computeIfAbsent(target, ignored -> group.overrides()))) {
                    throw invalid("An OrganizationalUnitIds cannot be associated with more than one Parameters set");
                }
                for (String region : new LinkedHashSet<>(targets.regions())) {
                    if (!named.add(List.of(target, region)) && !filters) {
                        throw invalid("Stack instance [" + target + "," + region + "] is duplicated");
                    }
                }
            }
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidRequest", message, 400);
    }

    /** The {@code OperationPreferences} the resource declares, which every operation it starts goes by. */
    private static StackSetOperationPreferences resolvePreferences(JsonNode props, ProvisionContext ctx) {
        JsonNode declared = props.path("OperationPreferences");
        JsonNode node = declared.isMissingNode() || declared.isNull() ? null : ctx.engine().resolveNode(declared);
        if (node == null || !node.isObject()) {
            return null;
        }
        StackSetOperationPreferences preferences = new StackSetOperationPreferences();
        preferences.setRegionConcurrencyType(ctx.resolveOptionalWritten(node, "RegionConcurrencyType"));
        preferences.setRegionOrder(ctx.resolveStringList(node, "RegionOrder"));
        preferences.setFailureToleranceCount(ctx.resolveOptionalInt(node, "FailureToleranceCount"));
        preferences.setFailureTolerancePercentage(ctx.resolveOptionalInt(node, "FailureTolerancePercentage"));
        preferences.setMaxConcurrentCount(ctx.resolveOptionalInt(node, "MaxConcurrentCount"));
        preferences.setMaxConcurrentPercentage(ctx.resolveOptionalInt(node, "MaxConcurrentPercentage"));
        preferences.setConcurrencyMode(ctx.resolveOptionalWritten(node, "ConcurrencyMode"));
        if (preferences.setsNothing()) {
            return null;
        }
        StackSetService.requireValidPreferences(preferences);
        return preferences;
    }

    private static Map<String, String> resolveParameters(JsonNode props, String property, ProvisionContext ctx) {
        Map<String, String> parameters = new LinkedHashMap<>();
        JsonNode declared = props.path(property);
        JsonNode entries = declared.isMissingNode() || declared.isNull() ? null : ctx.engine().resolveNode(declared);
        if (entries == null || !entries.isArray()) {
            return parameters;
        }
        for (JsonNode entry : entries) {
            String key = ctx.engine().resolve(entry.path("ParameterKey"));
            if (key != null && !key.isBlank()) {
                String value = ctx.engine().resolve(entry.path("ParameterValue"));
                parameters.put(key, value == null ? "" : value);
            }
        }
        return parameters;
    }

    private static Boolean optionalBoolean(JsonNode node, String name, ProvisionContext ctx) {
        return ctx.resolveOptionalBoolean(node.isObject() ? node : null, name);
    }

}
