package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.iam.IamRequestShapes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.PolicyVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * CloudFormation provisioning for {@code AWS::IAM::ManagedPolicy}, a standalone customer-managed
 * policy with an ARN that must be detached from its principals before deletion. {@code Ref} and
 * {@code Fn::GetAtt PolicyArn} return the policy ARN. A managed policy name is account-global, so
 * the physical name is honoured verbatim from {@code ManagedPolicyName} when set. Without one the
 * generated name is kept until an update replaces the policy.
 *
 * <p>On {@code UpdateStack} with an unchanged name the policy this stack provisioned already
 * exists, so {@code PolicyDocument} is applied as a new default version in place (pruning the
 * oldest versions to stay under IAM's five-version cap) and principals no longer listed are detached,
 * matching CloudFormation. A failure mid-update restores the version and attachment state this pass
 * changed rather than leaving the policy half-migrated. When a later resource fails the stack update, the
 * same undo runs from {@link CfnRollback#IAM_MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR}: the previous default version
 * is the default again, the version the update created is gone, the pruned documents are back, and the
 * principals it attached or detached are as they were.
 *
 * <p>{@code ManagedPolicyName}, {@code Path} and {@code Description} are create-only, so an update
 * that changes one of them creates a new policy. {@link ReplacementCleanup} deletes the old policy
 * once the update commits, or the new one when it rolls back. An update that needs a replacement
 * while keeping {@code ManagedPolicyName} is refused, as CloudFormation refuses it for any
 * custom-named resource.
 */
@ApplicationScoped
public class IamManagedPolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamManagedPolicyCfnProvisioner.class);
    private static final String TYPE = "AWS::IAM::ManagedPolicy";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT = CfnRollback.IAM_MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final List<String> TARGET_ATTRIBUTES = List.of(
            "ManagedPolicyRoleTargets", "ManagedPolicyUserTargets", "ManagedPolicyGroupTargets",
            "ManagedPolicyRoleTargetIds", "ManagedPolicyUserTargetIds", "ManagedPolicyGroupTargetIds");
    /**
     * The PolicyId and targets of both policies of a replacement, by policy ARN. The replacement cleanup only hands
     * back an ARN, and the public attributes describe the live policy.
     */
    private static final String REPLACEMENT_TARGETS_ATTR = "__FlociManagedPolicyReplacementTargets";
    private static final List<String> REPLACEMENT_ATTRIBUTES = List.of("PolicyId",
            "ManagedPolicyRoleTargets", "ManagedPolicyUserTargets", "ManagedPolicyGroupTargets",
            "ManagedPolicyRoleTargetIds", "ManagedPolicyUserTargetIds", "ManagedPolicyGroupTargetIds");

    private final CfnIam iam;

    @Inject
    public IamManagedPolicyCfnProvisioner(CfnIam iam) {
        this.iam = iam;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext update) {
        if (update.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        r.getAttributes().remove(SNAPSHOT);
        // Ref is the ARN, but the create-only property is the name in it. Compared by name alone: a
        // stack provisioned before Path was applied owns its policy at "/".
        ProvisionContext ctx = update.isUpdate()
                ? update.withPriorPhysicalId(policyName(update.priorPhysicalId())) : update;
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "ManagedPolicyName"),
                r.getLogicalId(), 128, false, UnaryOperator.identity());
        String policyName = change.name();
        String declaredPath = ctx.resolveOptionalWritten(props, "Path");
        String path = declaredPath == null ? "/" : declaredPath;
        String description = ctx.resolveOptionalWritten(props, "Description");
        String document = ctx.resolvePolicyDocument(props);
        checkCreateRequest(policyName, path, description, document);
        List<String> roleNames = ctx.resolveStringList(props, "Roles");
        List<String> userNames = ctx.resolveStringList(props, "Users");
        List<String> groupNames = ctx.resolveStringList(props, "Groups");
        String existingArn = r.getPhysicalId();

        // Check every declared target before creating a policy or publishing a new version.
        List<IamRole> declaredRoles = roleNames.stream().map(iam::getRole).toList();
        List<IamUser> declaredUsers = userNames.stream().map(iam::getUser).toList();
        List<IamGroup> declaredGroups = groupNames.stream().map(iam::getGroup).toList();
        String roleTargetIds = targetIds(declaredRoles, IamRole::getRoleId);
        String userTargetIds = targetIds(declaredUsers, IamUser::getUserId);
        String groupTargetIds = targetIds(declaredGroups, IamGroup::getGroupId);

        IamPolicy policy;
        IamService.PolicyEntities priorEntities = null;
        boolean createdPolicy = false;
        String previousDefaultVersionId = null;
        PolicyVersion createdVersionForRollback = null;
        List<PolicyVersion> prunedVersionsForRollback = new ArrayList<>();
        AttachmentChanges changes = new AttachmentChanges();
        String previousRoleTargets = r.getAttributes().get("ManagedPolicyRoleTargets");
        String previousUserTargets = r.getAttributes().get("ManagedPolicyUserTargets");
        String previousGroupTargets = r.getAttributes().get("ManagedPolicyGroupTargets");
        String previousRoleTargetIds = r.getAttributes().get("ManagedPolicyRoleTargetIds");
        String previousUserTargetIds = r.getAttributes().get("ManagedPolicyUserTargetIds");
        String previousGroupTargetIds = r.getAttributes().get("ManagedPolicyGroupTargetIds");
        Map<String, String> previousTargets = new LinkedHashMap<>();
        for (String attribute : TARGET_ATTRIBUTES) {
            String value = r.getAttributes().get(attribute);
            if (value != null) {
                previousTargets.put(attribute, value);
            }
        }
        boolean stackAlreadyOwnsPolicy = !change.replaces() && existingArn != null
                && policyName(existingArn).equals(policyName);
        try {
            policy = iam.createPolicy(stackAlreadyOwnsPolicy ? existingArn : null, policyName, path, description,
                    document);
            createdPolicy = true;
        } catch (AwsException e) {
            // Stack UPDATE with an unchanged policy name: the policy this stack provisioned on a
            // previous pass already exists. PolicyDocument is a mutable property, so CloudFormation
            // updates the policy in place (a new default version) rather than replacing it. Only
            // adopt when the existing physical id is this exact policy: a collision with a policy
            // some other stack owns must still fail like AWS does.
            if (!stackAlreadyOwnsPolicy || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            policy = iam.getPolicy(existingArn);
            String policyId = r.getAttributes().get("PolicyId");
            // A missing PolicyId means this resource predates PolicyId tracking (an upgrade from an
            // older floci pass): its identity cannot be verified, and the ARN alone is not proof of
            // ownership, since a policy deleted and recreated under the same name reuses the same
            // ARN with a different PolicyId. Fail closed rather than adopting a policy this stack no
            // longer owns.
            if (policyId == null || !policyId.equals(policy.getPolicyId())) {
                throw e;
            }
            priorEntities = iam.listEntitiesForPolicy(existingArn);
            previousDefaultVersionId = policy.getDefaultVersionId();
            if (iam.needsPolicyVersion(existingArn, document)) {
                // IAM caps a managed policy at 5 versions; prune the oldest non-default ones the way
                // CloudFormation does, so repeated stack updates never die on LimitExceeded.
                List<PolicyVersion> versions = iam.listPolicyVersions(existingArn).stream()
                        .filter(v -> !v.isDefaultVersion())
                        .sorted(Comparator.comparingInt(v -> Integer.parseInt(v.getVersionId().substring(1))))
                        .toList();
                for (int i = 0; i <= versions.size() - 4; i++) {
                    PolicyVersion pruned = versions.get(i);
                    // Captured before deletion so a later failure in this same update can recreate the
                    // content: the version id itself is gone for good (AWS never reissues one), but the
                    // document must survive a rollback that reports COMPLETE.
                    prunedVersionsForRollback.add(pruned);
                    iam.deletePolicyVersion(existingArn, pruned.getVersionId());
                }
                createdVersionForRollback = iam.createPolicyVersion(existingArn, document, true);
            }
            // Targets this stack attached on the previous pass but no longer listed in the
            // template are detached, matching CloudFormation's update semantics.
            List<PrincipalDetachAction> detachActions = List.of(
                    new PrincipalDetachAction(IamManagedPolicyDeletes.recordedTargets(
                            previousRoleTargets, previousRoleTargetIds, priorEntities.roles(),
                            IamRole::getRoleId, IamRole::getRoleName),
                            roleNames, iam::detachRolePolicy, changes.detachedRoles),
                    new PrincipalDetachAction(IamManagedPolicyDeletes.recordedTargets(
                            previousUserTargets, previousUserTargetIds, priorEntities.users(),
                            IamUser::getUserId, IamUser::getUserName),
                            userNames, iam::detachUserPolicy, changes.detachedUsers),
                    new PrincipalDetachAction(IamManagedPolicyDeletes.recordedTargets(
                            previousGroupTargets, previousGroupTargetIds, priorEntities.groups(),
                            IamGroup::getGroupId, IamGroup::getGroupName),
                            groupNames, iam::detachGroupPolicy, changes.detachedGroups));
            for (PrincipalDetachAction action : detachActions) {
                for (String previousName : action.previousNames()) {
                    if (action.desiredNames().contains(previousName)) {
                        continue;
                    }
                    try {
                        action.detach().accept(previousName, existingArn);
                        action.detachedNames().add(previousName);
                    } catch (AwsException detachFailure) {
                        if (!"NoSuchEntity".equals(detachFailure.getErrorCode())) {
                            restoreOnUpdateFailure(detachFailure, r, existingArn,
                                    false, changes,
                                    previousRoleTargets, previousUserTargets, previousGroupTargets,
                                    previousRoleTargetIds, previousUserTargetIds, previousGroupTargetIds,
                                    previousDefaultVersionId, createdVersionForRollback,
                                    prunedVersionsForRollback);
                            throw detachFailure;
                        }
                    }
                }
            }
        }
        if (change.replaces()) {
            rememberTargets(r, existingArn);
        }
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        r.getAttributes().put("PolicyId", policy.getPolicyId());
        r.setPhysicalId(policy.getArn());
        // PolicyArn is the attribute CloudFormation documents for this type, and what a template
        // written against AWS asks for. Without it Fn::GetAtt does not resolve and the unresolved
        // literal reaches whatever consumed it, a role's ManagedPolicyArns typically, which then
        // fails with "policy does not exist" and rolls the stack back. "Arn" stays for callers
        // already using it.
        r.getAttributes().put("Arn", policy.getArn());
        r.getAttributes().put("PolicyArn", policy.getArn());
        r.getAttributes().put("DefaultVersionId", policy.getDefaultVersionId());
        r.getAttributes().put("ManagedPolicyRoleTargets", String.join("\n", roleNames));
        r.getAttributes().put("ManagedPolicyUserTargets", String.join("\n", userNames));
        r.getAttributes().put("ManagedPolicyGroupTargets", String.join("\n", groupNames));
        setTargetAttribute(r, "ManagedPolicyRoleTargetIds", roleTargetIds);
        setTargetAttribute(r, "ManagedPolicyUserTargetIds", userTargetIds);
        setTargetAttribute(r, "ManagedPolicyGroupTargetIds", groupTargetIds);

        String policyArn = policy.getArn();
        if (change.replaces()) {
            rememberTargets(r, policyArn);
        }
        // On adopt, attachments from the previous pass are not this attempt's to undo.
        Set<String> previouslyAttachedRoles = priorEntities == null
                ? Set.of() : priorEntities.roles().stream()
                        .map(IamRole::getRoleName)
                        .collect(Collectors.toSet());
        Set<String> previouslyAttachedUsers = priorEntities == null
                ? Set.of() : priorEntities.users().stream()
                        .map(IamUser::getUserName)
                        .collect(Collectors.toSet());
        Set<String> previouslyAttachedGroups = priorEntities == null
                ? Set.of() : priorEntities.groups().stream()
                        .map(IamGroup::getGroupName)
                        .collect(Collectors.toSet());
        try {
            for (String roleName : roleNames) {
                iam.attachRolePolicy(roleName, policyArn);
                if (!previouslyAttachedRoles.contains(roleName)) {
                    changes.attachedRoles.add(roleName);
                }
            }
            for (String userName : userNames) {
                iam.attachUserPolicy(userName, policyArn);
                if (!previouslyAttachedUsers.contains(userName)) {
                    changes.attachedUsers.add(userName);
                }
            }
            for (String groupName : groupNames) {
                iam.attachGroupPolicy(groupName, policyArn);
                if (!previouslyAttachedGroups.contains(groupName)) {
                    changes.attachedGroups.add(groupName);
                }
            }
        } catch (RuntimeException failure) {
            restoreOnUpdateFailure(failure, r, policyArn, createdPolicy, changes,
                    previousRoleTargets, previousUserTargets, previousGroupTargets,
                    previousRoleTargetIds, previousUserTargetIds, previousGroupTargetIds,
                    previousDefaultVersionId, createdVersionForRollback,
                    prunedVersionsForRollback);
            if (change.replaces() && r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
                ReplacementCleanup.recordOrphan(r, policyArn, TYPE, ctx.region());
            }
            throw failure;
        }
        if (priorEntities != null) {
            saveSnapshot(r, previousDefaultVersionId, createdVersionForRollback, prunedVersionsForRollback, changes,
                    previousTargets);
        }
    }

    private static String policyName(String policyArn) {
        return AwsArnUtils.parse(policyArn).resourceId();
    }

    /** Holds the template's values to the constraints IAM declares for {@code CreatePolicy}. */
    private static void checkCreateRequest(String policyName, String path, String description, String document) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("PolicyName", policyName);
        params.putSingle("PolicyDocument", document);
        params.putSingle("Path", path);
        if (description != null) {
            params.putSingle("Description", description);
        }
        IamRequestShapes.check("CreatePolicy", params);
    }

    /**
     * Undoes whatever this update attempt already did to the managed policy before it failed:
     * shared by the attach loop and the obsolete-target detach loops, since a detach failure can
     * escape before the attach loop even runs and must still restore the version and attachment
     * state already changed in this pass.
     */
    private void restoreOnUpdateFailure(RuntimeException failure, StackResource r, String policyArn,
                                        boolean createdPolicy, AttachmentChanges changes,
                                        String previousRoleTargets, String previousUserTargets,
                                         String previousGroupTargets,
                                         String previousRoleTargetIds, String previousUserTargetIds,
                                         String previousGroupTargetIds, String previousDefaultVersionId,
                                        PolicyVersion createdVersionForRollback,
                                        List<PolicyVersion> prunedVersionsForRollback) {
        boolean cleanupSucceeded = undoPolicyChanges(failure, policyArn, createdPolicy, changes,
                previousDefaultVersionId, createdVersionForRollback == null
                        ? null : createdVersionForRollback.getVersionId(),
                prunedVersionsForRollback.stream().map(PolicyVersion::getDocument)
                        .collect(Collectors.toCollection(ArrayList::new)));
        if (cleanupSucceeded && createdPolicy) {
            r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
        } else if (cleanupSucceeded) {
            setTargetAttribute(r, "ManagedPolicyRoleTargets", previousRoleTargets);
            setTargetAttribute(r, "ManagedPolicyUserTargets", previousUserTargets);
            setTargetAttribute(r, "ManagedPolicyGroupTargets", previousGroupTargets);
            setTargetAttribute(r, "ManagedPolicyRoleTargetIds", previousRoleTargetIds);
            setTargetAttribute(r, "ManagedPolicyUserTargetIds", previousUserTargetIds);
            setTargetAttribute(r, "ManagedPolicyGroupTargetIds", previousGroupTargetIds);
            if (previousDefaultVersionId != null) {
                r.getAttributes().put("DefaultVersionId", previousDefaultVersionId);
            }
        }
        if (!cleanupSucceeded) {
            // A compensating call above failed (added as a suppressed exception on failure): the
            // policy's version/attachments were only partially restored. Surface that so the stack
            // reports UPDATE_ROLLBACK_FAILED instead of assuming this resource is fully restored.
            String reason = failure.getMessage() != null
                    ? failure.getMessage()
                    : failure.getClass().getSimpleName();
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    /**
     * Puts the policy back as it was before this update attempt: detaches what the attempt attached,
     * deletes a policy it created, re-attaches what it detached, makes the previous version the
     * default again, drops the version it published and recreates the documents it pruned. Every
     * step may run twice, so a failed rollback can be retried; the documents still owed are the ones
     * left in {@code prunedDocuments}. Returns whether every step succeeded, adding the failures to
     * {@code failure} as suppressed.
     */
    private boolean undoPolicyChanges(RuntimeException failure, String policyArn, boolean createdPolicy,
                                      AttachmentChanges changes, String previousDefaultVersionId,
                                      String createdVersionId, List<String> prunedDocuments) {
        boolean cleanupSucceeded = true;
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "group", changes.attachedGroups,
                tolerateGone(name -> iam.detachGroupPolicy(name, policyArn)), "detach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "user", changes.attachedUsers,
                tolerateGone(name -> iam.detachUserPolicy(name, policyArn)), "detach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "role", changes.attachedRoles,
                tolerateGone(name -> iam.detachRolePolicy(name, policyArn)), "detach");
        if (createdPolicy
                && !CfnRollback.attemptIamCleanup(failure, "delete policy " + policyArn,
                        () -> iam.deletePolicy(policyArn))) {
            cleanupSucceeded = false;
        }
        // An adopted update may already have detached targets and replaced the default version.
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "group", changes.detachedGroups,
                name -> iam.attachGroupPolicy(name, policyArn), "reattach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "user", changes.detachedUsers,
                name -> iam.attachUserPolicy(name, policyArn), "reattach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "role", changes.detachedRoles,
                name -> iam.attachRolePolicy(name, policyArn), "reattach");
        if (previousDefaultVersionId != null) {
            String restoreDescription = "restore default policy version " + previousDefaultVersionId + " on "
                    + policyArn;
            if (!CfnRollback.attemptIamCleanup(failure, restoreDescription,
                    () -> iam.setDefaultPolicyVersion(policyArn, previousDefaultVersionId))) {
                cleanupSucceeded = false;
            }
            if (createdVersionId != null) {
                String pruneDescription = "delete stray policy version " + createdVersionId + " on " + policyArn;
                if (!CfnRollback.attemptIamCleanup(failure, pruneDescription,
                        () -> tolerateGone(version -> iam.deletePolicyVersion(policyArn, version))
                                .accept(createdVersionId))) {
                    cleanupSucceeded = false;
                }
            }
            // Versions pruned to stay under IAM's 5-version cap before publishing this attempt's new
            // default are gone for good under their original version id, but the document itself
            // must not be: restoring only the default and deleting the stray version above frees
            // exactly the slot(s) needed to recreate their content now, so a "successful" rollback
            // does not quietly destroy policy history that predates this update.
            for (String document : new ArrayList<>(prunedDocuments)) {
                String restoreContentDescription = "restore pruned policy version content on " + policyArn;
                if (CfnRollback.attemptIamCleanup(failure, restoreContentDescription,
                        () -> iam.restorePolicyVersion(policyArn, document, false))) {
                    prunedDocuments.remove(document);
                } else {
                    cleanupSucceeded = false;
                }
            }
        }
        return cleanupSucceeded;
    }

    /** Wraps an undo step so that an entity already gone, as a repeated rollback finds it, is not a failure. */
    private static Consumer<String> tolerateGone(Consumer<String> step) {
        return name -> {
            try {
                step.accept(name);
            } catch (AwsException e) {
                if (!"NoSuchEntity".equals(e.getErrorCode())) {
                    throw e;
                }
                LOG.debugv("Rollback step on {0} found it already gone", name);
            }
        };
    }

    /**
     * Records what an update in place changed, for the rollback of a later failure in the same
     * stack update: the default version it replaced and the one it published, the documents it
     * pruned, the principals it attached and detached, and the target attributes it replaced.
     */
    private static void saveSnapshot(StackResource r, String previousDefaultVersionId,
                                     PolicyVersion createdVersion, List<PolicyVersion> pruned,
                                     AttachmentChanges changes, Map<String, String> previousTargets) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("defaultVersionId", previousDefaultVersionId);
        if (createdVersion != null) {
            snapshot.put("createdVersionId", createdVersion.getVersionId());
        }
        writePruned(snapshot, pruned.stream().map(PolicyVersion::getDocument).toList());
        ObjectNode attached = snapshot.putObject("attached");
        putNames(attached, "roles", changes.attachedRoles);
        putNames(attached, "users", changes.attachedUsers);
        putNames(attached, "groups", changes.attachedGroups);
        ObjectNode detached = snapshot.putObject("detached");
        putNames(detached, "roles", changes.detachedRoles);
        putNames(detached, "users", changes.detachedUsers);
        putNames(detached, "groups", changes.detachedGroups);
        ObjectNode attributes = snapshot.putObject("attributes");
        previousTargets.forEach(attributes::put);
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
    }

    private static void writePruned(ObjectNode snapshot, Collection<String> documents) {
        ArrayNode array = snapshot.putArray("pruned");
        documents.forEach(array::add);
    }

    private static void putNames(ObjectNode parent, String field, Collection<String> names) {
        ArrayNode array = parent.putArray(field);
        names.forEach(array::add);
    }

    private static List<String> snapshotNames(JsonNode parent, String field) {
        List<String> names = new ArrayList<>();
        parent.path(field).forEach(name -> names.add(JsonNodes.asText(name)));
        return names;
    }

    private static void setTargetAttribute(StackResource resource, String key, String value) {
        if (value == null) {
            resource.getAttributes().remove(key);
        } else {
            resource.getAttributes().put(key, value);
        }
    }

    private static <T> String targetIds(List<T> entities, Function<T, String> idGetter) {
        if (entities.isEmpty()
                || entities.stream().anyMatch(entity -> entity == null || idGetter.apply(entity) == null)) {
            return null;
        }
        return entities.stream().map(idGetter).collect(Collectors.joining("\n"));
    }

    private static boolean attemptPrincipalCleanup(RuntimeException failure, String policyArn, String type,
                                                   Collection<String> names, Consumer<String> action,
                                                   String operation) {
        boolean succeeded = true;
        List<String> reversed = new ArrayList<>(names);
        Collections.reverse(reversed);
        for (String name : reversed) {
            String preposition = "reattach".equals(operation) ? " to " : " from ";
            String description = operation + " policy " + policyArn + preposition + type + " " + name;
            if (!CfnRollback.attemptIamCleanup(failure, description, () -> action.accept(name))) {
                succeeded = false;
            }
        }
        return succeeded;
    }

    private static final class AttachmentChanges {
        private final Set<String> attachedRoles = new LinkedHashSet<>();
        private final Set<String> attachedUsers = new LinkedHashSet<>();
        private final Set<String> attachedGroups = new LinkedHashSet<>();
        private final List<String> detachedRoles = new ArrayList<>();
        private final List<String> detachedUsers = new ArrayList<>();
        private final List<String> detachedGroups = new ArrayList<>();
    }

    private record PrincipalDetachAction(List<String> previousNames, List<String> desiredNames,
                                         BiConsumer<String, String> detach, List<String> detachedNames) {
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        return ReplacementCleanup.complete(resource, (type, policyArn, region) -> deleteReplaced(resource, policyArn));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
        keepOwedTargets(resource, replacementTargets(resource));
    }

    /**
     * Undoes an update in place from its snapshot. The snapshot stays on the resource when a step
     * fails, so that a ContinueUpdateRollback runs the steps again. An update that replaced the
     * policy has no snapshot, and its new policy is the replacement cleanup's to delete.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            boolean rolledBack = ReplacementCleanup.rollback(resource,
                    (type, policyArn, region) -> deleteReplaced(resource, policyArn));
            keepOwedTargets(resource, replacementTargets(resource));
            return rolledBack;
        }
        String policyArn = resource.getPhysicalId();
        AttachmentChanges changes = new AttachmentChanges();
        changes.attachedRoles.addAll(snapshotNames(snapshot.path("attached"), "roles"));
        changes.attachedUsers.addAll(snapshotNames(snapshot.path("attached"), "users"));
        changes.attachedGroups.addAll(snapshotNames(snapshot.path("attached"), "groups"));
        changes.detachedRoles.addAll(snapshotNames(snapshot.path("detached"), "roles"));
        changes.detachedUsers.addAll(snapshotNames(snapshot.path("detached"), "users"));
        changes.detachedGroups.addAll(snapshotNames(snapshot.path("detached"), "groups"));
        List<String> prunedDocuments = snapshotNames(snapshot, "pruned");
        IllegalStateException failure = new IllegalStateException(
                "Could not restore managed policy " + policyArn + " to the state before the update");
        String previousDefaultVersionId = CfnRollback.snapshotText(snapshot, "defaultVersionId");
        boolean restored = undoPolicyChanges(failure, policyArn, false, changes, previousDefaultVersionId,
                CfnRollback.snapshotText(snapshot, "createdVersionId"), prunedDocuments);
        if (!restored) {
            // A document restored now is not recreated again by the retry, which would exceed the version cap.
            ObjectNode remaining = (ObjectNode) snapshot;
            writePruned(remaining, prunedDocuments);
            resource.getAttributes().put(SNAPSHOT, remaining.toString());
            Throwable first = failure.getSuppressed()[0];
            for (int i = 1; i < failure.getSuppressed().length; i++) {
                first.addSuppressed(failure.getSuppressed()[i]);
            }
            throw first instanceof RuntimeException runtime ? runtime : failure;
        }
        JsonNode attributes = snapshot.path("attributes");
        for (String attribute : TARGET_ATTRIBUTES) {
            setTargetAttribute(resource, attribute, CfnRollback.snapshotText(attributes, attribute));
        }
        setTargetAttribute(resource, "DefaultVersionId", previousDefaultVersionId);
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    /** Carries a new policy the failed update could not remove, with the targets its delete detaches. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        ReplacementCleanup.mergeDisplaced(previous, attempted);
        ObjectNode targets = replacementTargets(previous);
        replacementTargets(attempted).properties().forEach(entry -> targets.set(entry.getKey(), entry.getValue()));
        keepOwedTargets(previous, targets);
    }

    private static ObjectNode replacementTargets(StackResource resource) {
        JsonNode stored = CfnRollback.updateSnapshot(resource, REPLACEMENT_TARGETS_ATTR);
        return stored == null ? MAPPER.createObjectNode() : (ObjectNode) stored;
    }

    private static void rememberTargets(StackResource resource, String policyArn) {
        ObjectNode byArn = replacementTargets(resource);
        ObjectNode targets = byArn.putObject(policyArn);
        for (String key : REPLACEMENT_ATTRIBUTES) {
            String value = resource.getAttributes().get(key);
            if (value != null) {
                targets.put(key, value);
            }
        }
        resource.getAttributes().put(REPLACEMENT_TARGETS_ATTR, byArn.toString());
    }

    /** Stores only the targets of policies the replacement cleanup still owes a delete. */
    private static void keepOwedTargets(StackResource resource, ObjectNode byArn) {
        byArn.retain(ReplacementCleanup.owedPhysicalIds(resource));
        if (byArn.isEmpty()) {
            resource.getAttributes().remove(REPLACEMENT_TARGETS_ATTR);
        } else {
            resource.getAttributes().put(REPLACEMENT_TARGETS_ATTR, byArn.toString());
        }
    }

    /**
     * Deletes one policy of a replacement, detaching the targets recorded for that policy. A policy
     * recreated under the same ARN has another PolicyId and is left alone, as an update in place does.
     */
    private void deleteReplaced(StackResource resource, String policyArn) {
        StackResource policy = new StackResource();
        policy.setLogicalId(resource.getLogicalId());
        policy.setResourceType(TYPE);
        policy.setPhysicalId(policyArn);
        replacementTargets(resource).path(policyArn).properties().forEach(target ->
                policy.getAttributes().put(target.getKey(), JsonNodes.asText(target.getValue())));
        String policyId = policy.getAttributes().get("PolicyId");
        if (policyId != null && !ownsPolicy(policyArn, policyId)) {
            LOG.debugv("IAM policy {0} is no longer the one the stack created, treating as deleted", policyArn);
            return;
        }
        IamManagedPolicyDeletes.detachAndDeletePolicy(iam, policy);
    }

    private boolean ownsPolicy(String policyArn, String policyId) {
        try {
            return policyId.equals(iam.getPolicy(policyArn).getPolicyId());
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        IamManagedPolicyDeletes.detachAndDeletePolicy(iam, resource);
    }

    /** Deletes a policy that an update replaced; the resource names the targets of the new one. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        IamManagedPolicyDeletes.detachFromAllAndDeletePolicy(iam, physicalId);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }
}
