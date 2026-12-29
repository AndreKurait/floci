package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupPolicy;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for {@code AWS::EC2::SecurityGroup}. It delegates to
 * {@link Ec2Service} so the group really exists (describe-security-groups, ELBv2 and instance
 * launches resolve it), and sets the physical id to the real group id so Ref and exports resolve to
 * a real {@code sg-} id rather than a stub.
 *
 * <p>The inline {@code SecurityGroupIngress}/{@code SecurityGroupEgress} properties share their
 * rule-object mapping with the standalone rule resources, through
 * {@link Ec2SecurityGroupRuleCfnProvisioner#toIpPermission}. The first inline egress rules replace the
 * egress EC2 gives every new group; an omitted or empty list keeps it.
 *
 * <p>An update that keeps the group records what it is about to change (the rules it authorizes
 * and revokes, the tag keys it touches, and the ownership records it replaces) in
 * {@link #UPDATE_SNAPSHOT_ATTR}, so a stack update that fails on a later resource puts the group
 * back. Replacement cleanup restores a replaced group and retires its replacement.
 */
@ApplicationScoped
public class Ec2SecurityGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(Ec2SecurityGroupCfnProvisioner.class);

    private static final String SECURITY_GROUP = "AWS::EC2::SecurityGroup";
    // Internal, like the other __Floci attributes: the inline rule keys this resource last
    // authorized, so a later update can revoke the ones it dropped without touching rules a
    // standalone SecurityGroupIngress/Egress resource owns.
    static final String INGRESS_RULES_ATTR = "__FlociSgIngressRules";
    static final String EGRESS_RULES_ATTR = "__FlociSgEgressRules";
    /** In a {@link #permissionKey}: the protocol, two ports and four kinds of sources. */
    private static final int RECORDED_PARTS_WITH_PORTS = 7;
    /** The tag keys the last deployment wrote, as {@link Ec2Tags#recordKeys} records them. */
    static final String TAG_KEYS_ATTR = "__FlociSgTagKeys";
    /** What an update that kept the group changed on it, for {@link #rollbackUpdate} to undo. */
    static final String UPDATE_SNAPSHOT_ATTR = "__FlociSgUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2Service;

    @Inject
    public Ec2SecurityGroupCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SECURITY_GROUP);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        Ec2Tags.validatedTags(desiredTags);
        String region = ctx.region();
        String groupName = ctx.resolveOptional(props, "GroupName");
        if (groupName == null || groupName.isBlank()) {
            groupName = null;
        }
        String description = ctx.resolveOptional(props, "GroupDescription");
        if (description == null || description.isBlank()) {
            description = "Managed by CloudFormation";
        }
        String vpcId = ctx.resolveOptional(props, "VpcId");
        Integer maxRules = maxRules(ctx.resolveOptional(props, "MaxRules"));
        // provision() re-runs for every resource on every update. Re-creating an unchanged group
        // would mint a new group id (and collide on the name whenever the VPC id is stable), so
        // reuse the group this resource already points at.
        // An omitted name keeps the generated name, unless this update removed an explicit one.
        SecurityGroup reconciled = groupName == null && ctx.previouslyDeclared("GroupName") ? null
                : existingSecurityGroupToReconcile(ctx.priorPhysicalId(), groupName, description, vpcId, region);
        boolean generatedName = reconciled == null && groupName == null;
        if (generatedName) {
            groupName = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }
        JsonNode declaredEgress = props == null ? null : props.get("SecurityGroupEgress");
        String initialEgressDescription = reconciled == null ? ipv4AllowAllDescription(declaredEgress) : null;
        boolean reused = reconciled != null;
        // A rule that was revoked outside the stack comes back only with an update that changes the rules.
        boolean leavesIngress = reused && ctx.leaves(SECURITY_GROUP, props, "SecurityGroupIngress");
        boolean leavesEgress = reused && ctx.leaves(SECURITY_GROUP, props, "SecurityGroupEgress");
        // Read before the group is created, so a rule that is refused leaves no group behind.
        List<IpPermission> ingressRules = leavesIngress ? List.of() : declaredRules(props, "SecurityGroupIngress", ctx);
        List<IpPermission> egressRules = leavesEgress ? List.of() : declaredRules(props, "SecurityGroupEgress", ctx);
        if (!reused) {
            ctx.requireCreate(r, props, ctx.isUpdate() && stands(ctx.priorPhysicalId(), region));
        }
        SecurityGroup sg;
        if (reconciled != null) {
            sg = reconciled;
        } else if (generatedName && groupName.startsWith("sg-")) {
            sg = ec2Service.createSecurityGroupUnderGeneratedName(region, groupName, description, vpcId,
                    initialEgressDescription);
        } else if (initialEgressDescription != null) {
            sg = ec2Service.createSecurityGroupWithIpv4AllowAllEgress(region, groupName, description,
                    vpcId, initialEgressDescription);
        } else {
            sg = ec2Service.createSecurityGroup(region, groupName, description, vpcId);
        }
        // Ref on AWS::EC2::SecurityGroup returns the group id for VPC security groups.
        r.setPhysicalId(sg.getGroupId());
        r.getAttributes().put("GroupId", sg.getGroupId());
        // Id is the schema's primary identifier and equals the group id, the same value as GroupId.
        r.getAttributes().put("Id", sg.getGroupId());
        if (sg.getVpcId() != null) {
            r.getAttributes().put("VpcId", sg.getVpcId());
        }

        // Inline rule properties, shared with the standalone SecurityGroupIngress/Egress types in
        // Ec2SecurityGroupRuleCfnProvisioner. Reconcile in both directions: authorize what the
        // group does not already carry, and revoke a rule this resource authorized on a prior run
        // that the template no longer declares. Ownership is scoped by the keys recorded in the
        // internal attributes, so a rule owned by a standalone resource is never revoked here.
        // AWS updates Tags in place and keeps a tag added outside the stack, so a reused group has
        // only the keys the last deployment wrote removed; a new group carries no tags yet.
        Set<String> ownedTags = reused ? Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx) : Set.of();
        String groupId = sg.getGroupId();
        CfnRollback.guarded(r, ctx, !reused, () -> delete(SECURITY_GROUP, groupId, region), () -> undoInPlace(r), () -> {
            UnaryOperator<String> peerGroupId = peerGroupIdResolver(region);
            RulePlan ingress = leavesIngress ? RulePlan.NONE : planRules(ingressRules, sg.getIpPermissions(),
                    peerGroupId, r.getAttributes().get(INGRESS_RULES_ATTR));
            RulePlan egress = leavesEgress ? RulePlan.NONE : planRules(egressRules, sg.getIpPermissionsEgress(),
                    peerGroupId, r.getAttributes().get(EGRESS_RULES_ATTR));
            boolean firstEgressRules = !egress.declaredKeys().isEmpty() && (!reused || hadNoEgressRules(r, ctx));
            List<SecurityGroupRule> defaultEgress = firstEgressRules
                    ? undeclaredDefaultEgress(r, groupId, egress.declaredKeys(), ctx) : List.of();
            if (!reused) {
                // CreateSecurityGroup tags the group it makes, so its rules are asked for with its tags on it.
                Ec2Tags.reconcileOwned(ec2Service, region, groupId, ownedTags, desiredTags);
            }
            requireRuleCalls(r, ctx, groupId, "Ingress", ingress, false, reused);
            requireRuleCalls(r, ctx, groupId, "Egress", egress,
                    reused ? !defaultEgress.isEmpty() : firstEgressRules, reused);
            if (reused && ctx.isUpdate()) {
                snapshotInPlace(r, region, groupId, sg.getMaxRules(), ingress, egress, ownedTags, desiredTags);
            }
            // The group's own rule limit comes before the rules, so a raised limit admits the rules authorized below.
            if (!Objects.equals(sg.getMaxRules(), maxRules)
                    && !(reused && ctx.leaves(SECURITY_GROUP, props, "MaxRules"))) {
                ec2Service.setSecurityGroupMaxRules(region, groupId, maxRules);
            }
            // Release obsolete owned rules first, so an in-place replacement also works at the quota.
            for (IpPermission perm : ingress.revoke()) {
                ec2Service.revokeSecurityGroupIngress(region, groupId, List.of(perm));
            }
            for (IpPermission perm : ingress.authorize()) {
                ec2Service.authorizeSecurityGroupIngress(region, groupId, List.of(perm));
            }
            for (IpPermission perm : egress.revoke()) {
                ec2Service.revokeSecurityGroupEgress(region, groupId, List.of(perm));
            }
            revokeDefaultEgress(region, groupId, defaultEgress);
            for (IpPermission perm : egress.authorize()) {
                ec2Service.authorizeSecurityGroupEgress(region, groupId, List.of(perm));
            }
            describeRules(region, groupId, ingress.describe(), egress.describe());
            if (reused && !ctx.leavesTags(r)) {
                Ec2Tags.reconcileOwned(ec2Service, region, groupId, MovedTags.dropped(ownedTags, desiredTags),
                        ctx.givenTags(r, desiredTags));
            }
            if (!leavesIngress) {
                putRuleKeys(r, INGRESS_RULES_ATTR, ingress.declaredKeys());
            }
            if (!leavesEgress) {
                putRuleKeys(r, EGRESS_RULES_ATTR, egress.declaredKeys());
            }
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
        }, () -> !r.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR));
        ReplacementCleanup.record(r, ctx, attributesBefore);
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
        resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Undoes an update that kept the group, from the snapshot it recorded. Without one the update
     * replaced the group, so replacement cleanup restores its prior identity.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (resource.getAttributes().get(UPDATE_SNAPSHOT_ATTR) == null) {
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        undoInPlace(resource);
        return true;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        // Tolerate a group already deleted out of band, so DeleteStack does not fail on it.
        CfnDeletes.safeDelete("security group", physicalId,
                () -> ec2Service.deleteSecurityGroup(region, physicalId),
                "InvalidGroup.NotFound");
    }

    /**
     * Whether the stack gave the group no egress rule before this update: none is recorded, or the previous template
     * has none. The record does not decide alone, since a replacement that was rolled back leaves its own. A list that
     * was empty, or whose items came to {@code AWS::NoValue}, gave none.
     */
    private static boolean hadNoEgressRules(StackResource r, ProvisionContext ctx) {
        if (parseRuleKeys(r.getAttributes().get(EGRESS_RULES_ATTR)).isEmpty()) {
            return true;
        }
        if (ctx.priorProperties() == null) {
            return false;
        }
        JsonNode prior = ctx.priorEngine().resolvePropertyShape(ctx.priorProperties().get("SecurityGroupEgress"));
        return prior == null || prior.isEmpty();
    }

    /** The egress rules EC2 gave the group by itself, IPv4 and IPv6, except one its template declares. */
    private List<SecurityGroupRule> undeclaredDefaultEgress(StackResource r, String groupId, Set<String> declaredKeys,
                                                            ProvisionContext ctx) {
        return Ec2SecurityGroupRuleCfnProvisioner.defaultEgressRules(ec2Service, groupId, r,
                rule -> declaredKeys.contains(ruleKey(rule)), ctx);
    }

    /**
     * Revokes the {@link #undeclaredDefaultEgress}. The update snapshot leaves them out on purpose: CloudFormation
     * does not add them again, whether the declared rules are removed later or the update rolls back.
     */
    private void revokeDefaultEgress(String region, String groupId, List<SecurityGroupRule> defaults) {
        for (SecurityGroupRule rule : defaults) {
            CfnDeletes.safeDelete("default egress rule", rule.getSecurityGroupRuleId(),
                    () -> ec2Service.revokeSecurityGroupRulesByIds(region, groupId,
                            List.of(rule.getSecurityGroupRuleId()), true),
                    "InvalidSecurityGroupRuleId.NotFound");
        }
    }

    /** The VPC a security group would land in for this template value: the default when omitted. */
    private String effectiveVpcId(String vpcId, String region) {
        return vpcId != null && !vpcId.isEmpty() ? vpcId : String.valueOf(ec2Service.resolveDefaultVpcId(region));
    }

    /** Only the exact literal IPv4 allow-all shape can be initialized before ordinary rule reconciliation. */
    private static String ipv4AllowAllDescription(JsonNode egress) {
        if (egress == null || !egress.isArray() || egress.size() != 1) {
            return null;
        }
        JsonNode rule = egress.get(0);
        // Preserve ordinary rule resolution and validation for every other shape, including intrinsics.
        if (rule.size() == 3 && "-1".equals(JsonNodes.asText(rule.path("IpProtocol")))
                && "0.0.0.0/0".equals(JsonNodes.asText(rule.path("CidrIp"))) && rule.path("Description").isString()
                && !JsonNodes.asText(rule.get("Description")).contains("{{resolve:")) {
            return JsonNodes.asText(rule.get("Description"));
        }
        return null;
    }

    /**
     * What one direction's reconcile authorizes, revokes and gives another description, with those rules as they were,
     * and the rule keys it then records.
     */
    private record RulePlan(List<IpPermission> authorize, List<IpPermission> revoke, List<IpPermission> describe,
                            List<IpPermission> described, Set<String> declaredKeys) {

        static final RulePlan NONE = new RulePlan(List.of(), List.of(), List.of(), List.of(), Set.of());
    }

    /**
     * Requires each request on the group's rules of one {@code direction} that the plan takes, and has the rollback of
     * a {@code reused} group require the one that undoes it; a new group's rollback deletes it. {@code replacesDefault}
     * says that the group's default egress rules go for the declared ones. That takes a revoke, which no rollback
     * undoes, and an authorize too for a new group, also where one of its defaults is the declared rule.
     */
    private static void requireRuleCalls(StackResource r, ProvisionContext ctx, String groupId, String direction,
                                         RulePlan plan, boolean replacesDefault, boolean reused) {
        String authorize = "ec2:AuthorizeSecurityGroup" + direction;
        String revoke = "ec2:RevokeSecurityGroup" + direction;
        String describe = "ec2:UpdateSecurityGroupRuleDescriptions" + direction;
        Map<String, String> undoneBy = new LinkedHashMap<>();
        if (replacesDefault || !plan.revoke().isEmpty()) {
            undoneBy.put(revoke, plan.revoke().isEmpty() ? null : authorize);
        }
        if (replacesDefault && !reused || !plan.authorize().isEmpty()) {
            undoneBy.put(authorize, revoke);
        }
        if (reused && !plan.describe().isEmpty()) {
            undoneBy.put(describe, describe);
        }
        ObjectNode request = MAPPER.createObjectNode().put("GroupId", groupId);
        undoneBy.forEach((operation, undo) -> {
            ctx.requireUpdateCall(r, operation, request);
            if (reused && undo != null) {
                ctx.undoneBy(r, undo, request);
            }
        });
    }

    private void describeRules(String region, String groupId, List<IpPermission> ingress, List<IpPermission> egress) {
        if (!ingress.isEmpty()) {
            ec2Service.updateSecurityGroupRuleDescriptionsIngress(region, groupId, ingress);
        }
        if (!egress.isEmpty()) {
            ec2Service.updateSecurityGroupRuleDescriptionsEgress(region, groupId, egress);
        }
    }

    /** The description of a rule with one source. */
    private static String description(IpPermission rule) {
        return Stream.of(rule.getIpRanges().stream().map(IpRange::getDescription),
                        rule.getIpv6Ranges().stream().map(Ipv6Range::getDescription),
                        rule.getUserIdGroupPairs().stream().map(UserIdGroupPair::getDescription),
                        rule.getPrefixListIds().stream().map(PrefixListId::getDescription))
                .flatMap(descriptions -> descriptions).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** One direction's inline rules as the template declares them. */
    private static List<IpPermission> declaredRules(JsonNode props, String property, ProvisionContext ctx) {
        List<IpPermission> declared = new ArrayList<>();
        if (props != null && props.has(property)) {
            for (JsonNode rule : props.get(property)) {
                declared.add(Ec2SecurityGroupRuleCfnProvisioner.toIpPermission(rule, ctx));
            }
        }
        return declared;
    }

    /**
     * Plans one direction's inline rules: authorizes each declared rule whose source the group does
     * not already carry (one call per rule so a reject cannot take its siblings down), and revokes a rule this
     * resource authorized on a prior run that the template no longer declares. The keys this
     * resource declared were recorded in {@code storedKeys}, so only its own rules are revoked; a
     * rule a standalone SecurityGroupIngress/Egress resource added is never in that set. A declared rule the
     * group carries with another description gets the declared one.
     */
    private static RulePlan planRules(List<IpPermission> declared, List<IpPermission> existing,
                                      UnaryOperator<String> peerGroupId, String storedKeys) {
        Set<String> declaredKeys = new LinkedHashSet<>();
        for (IpPermission perm : declared) {
            declaredKeys.add(permissionKey(perm, peerGroupId));
        }
        // Compared source by source: a declared rule names one source, while a stored permission can
        // hold several, and a revoke removes its source from every permission that carries it. A
        // source the group already holds is left alone, so neither a later revoke nor a rollback
        // of this update can take it from the permission that held it first.
        Set<String> present = sourceKeys(existing, peerGroupId);
        Map<String, IpPermission> carried = new LinkedHashMap<>();
        existing.forEach(permission -> singleSources(permission)
                .forEach(single -> carried.putIfAbsent(permissionKey(single, peerGroupId), single)));
        List<IpPermission> authorize = new ArrayList<>();
        List<IpPermission> describe = new ArrayList<>();
        List<IpPermission> described = new ArrayList<>();
        for (IpPermission perm : declared) {
            String key = permissionKey(perm, peerGroupId);
            if (present.add(key)) {
                authorize.add(perm);
            } else if (carried.containsKey(key) && !Objects.equals(description(perm), description(carried.get(key)))) {
                describe.add(perm);
                described.add(carried.get(key));
            }
        }
        Set<String> priorKeys = parseRuleKeys(storedKeys);
        List<IpPermission> revoke = new ArrayList<>();
        for (IpPermission existingPermission : existing) {
            // A stored permission holds every source of its protocol and ports, so each source is judged, and
            // revoked, on its own: the rest of the permission is not this resource's to remove.
            for (IpPermission single : singleSources(existingPermission)) {
                String key = permissionKey(single, peerGroupId);
                // Ownership recorded before CIDRs were canonicalised keys the spelling the template used.
                boolean owned = priorKeys.contains(key)
                        || priorKeys.contains(permissionKey(single, peerGroupId, UnaryOperator.identity()));
                if (owned && !declaredKeys.contains(key)) {
                    revoke.add(single);
                }
            }
        }
        return new RulePlan(authorize, revoke, describe, described, declaredKeys);
    }

    /** Whether the group with these attributes declares {@code rule} in its inline rules. */
    static boolean declaresInline(Map<String, String> groupAttributes, SecurityGroupRule rule) {
        return parseRuleKeys(groupAttributes.get(rule.isEgress() ? EGRESS_RULES_ATTR : INGRESS_RULES_ATTR))
                .contains(ruleKey(rule));
    }

    /** The {@link #permissionKey} of a recorded rule, which names its one source. */
    static String ruleKey(SecurityGroupRule rule) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol(rule.getIpProtocol());
        permission.setFromPort(rule.getFromPort());
        permission.setToPort(rule.getToPort());
        if (rule.getCidrIpv4() != null) {
            permission.setIpRanges(List.of(new IpRange(rule.getCidrIpv4())));
        }
        if (rule.getCidrIpv6() != null) {
            permission.setIpv6Ranges(List.of(new Ipv6Range(rule.getCidrIpv6())));
        }
        if (rule.getReferencedGroupInfo() != null) {
            UserIdGroupPair peer = new UserIdGroupPair();
            peer.setGroupId(rule.getReferencedGroupInfo().getGroupId());
            permission.setUserIdGroupPairs(List.of(peer));
        }
        if (rule.getPrefixListId() != null) {
            PrefixListId prefixList = new PrefixListId();
            prefixList.setPrefixListId(rule.getPrefixListId());
            permission.setPrefixListIds(List.of(prefixList));
        }
        return permissionKey(permission, UnaryOperator.identity());
    }

    private static void putRuleKeys(StackResource r, String attrKey, Set<String> keys) {
        if (keys.isEmpty()) {
            r.getAttributes().remove(attrKey);
        } else {
            r.getAttributes().put(attrKey, String.join("\n", keys));
        }
    }

    /**
     * Records what an update is about to change on a reused group before it changes it: each
     * direction's rules to authorize and revoke with the rule-key record it replaces, and the tag
     * keys it touches with their values and the tag-key record. Written on every update that keeps
     * the group, so a rollback can tell an in-place update from a replacement.
     */
    /** The MaxRules a template gives, or null when it leaves the property out, which keeps the account quota. */
    private static Integer maxRules(String resolved) {
        if (resolved == null || resolved.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(resolved.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", SECURITY_GROUP + " MaxRules must be an integer, not " + resolved,
                    400);
        }
    }

    private void snapshotInPlace(StackResource r, String region, String groupId, Integer maxRules,
                                 RulePlan ingress, RulePlan egress, Set<String> ownedTags,
                                 Map<String, String> desiredTags) {
        ObjectNode prior = MAPPER.createObjectNode();
        prior.put("region", region);
        prior.put("groupId", groupId);
        if (maxRules == null) {
            prior.putNull("maxRules");
        } else {
            prior.put("maxRules", maxRules);
        }
        snapshotRules(prior.putObject("ingress"), ingress, r.getAttributes().get(INGRESS_RULES_ATTR));
        snapshotRules(prior.putObject("egress"), egress, r.getAttributes().get(EGRESS_RULES_ATTR));
        Ec2Tags.snapshotOwned(prior, ownedTags, desiredTags, Ec2Tags.current(ec2Service, region, groupId),
                r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(UPDATE_SNAPSHOT_ATTR, prior.toString());
    }

    private static void snapshotRules(ObjectNode direction, RulePlan plan, String storedKeys) {
        direction.put("ruleKeys", storedKeys);
        ArrayNode authorized = direction.putArray("authorized");
        plan.authorize().forEach(perm -> authorized.add(MAPPER.valueToTree(perm)));
        ArrayNode revoked = direction.putArray("revoked");
        plan.revoke().forEach(perm -> revoked.add(MAPPER.valueToTree(perm)));
        ArrayNode described = direction.putArray("described");
        plan.described().forEach(perm -> described.add(MAPPER.valueToTree(perm)));
    }

    /**
     * Puts a reused group back from its snapshot: revokes the rules the update authorized,
     * authorizes again the ones it revoked that the group no longer carries (EC2 here does not
     * reject a duplicate), and restores the tag keys it touched and every ownership record. The
     * snapshot is removed only after the restore succeeds, so a failed one keeps it for a
     * ContinueUpdateRollback retry, which repeats it safely.
     */
    private void undoInPlace(StackResource r) {
        JsonNode prior = CfnRollback.updateSnapshot(r, UPDATE_SNAPSHOT_ATTR);
        if (prior == null) {
            return;
        }
        String region = JsonNodes.asText(prior.path("region"));
        String groupId = JsonNodes.asText(prior.path("groupId"));
        // Restored before the rules are authorized again, so the prior limit is in force for them.
        if (prior.has("maxRules")) {
            JsonNode maxRules = prior.get("maxRules");
            ec2Service.setSecurityGroupMaxRules(region, groupId, maxRules.isNull() ? null : maxRules.asInt());
        }
        SecurityGroup current = ec2Service.describeSecurityGroups(region, List.of(groupId), List.of(), Map.of())
                .getFirst();
        UnaryOperator<String> peerGroupId = peerGroupIdResolver(region);
        JsonNode ingress = prior.path("ingress");
        for (IpPermission perm : permissions(ingress.path("authorized"))) {
            ec2Service.revokeSecurityGroupIngress(region, groupId, List.of(perm));
        }
        for (IpPermission perm : missing(permissions(ingress.path("revoked")), current.getIpPermissions(), peerGroupId)) {
            authorizeAgain(groupId, perm, rule -> ec2Service.authorizeSecurityGroupIngress(region, groupId, rule));
        }
        JsonNode egress = prior.path("egress");
        for (IpPermission perm : permissions(egress.path("authorized"))) {
            ec2Service.revokeSecurityGroupEgress(region, groupId, List.of(perm));
        }
        for (IpPermission perm : missing(permissions(egress.path("revoked")), current.getIpPermissionsEgress(),
                peerGroupId)) {
            authorizeAgain(groupId, perm, rule -> ec2Service.authorizeSecurityGroupEgress(region, groupId, rule));
        }
        describeRules(region, groupId, permissions(ingress.path("described")), permissions(egress.path("described")));
        restoreRuleKeys(r, INGRESS_RULES_ATTR, ingress);
        restoreRuleKeys(r, EGRESS_RULES_ATTR, egress);
        Ec2Tags.restoreOwned(ec2Service, region, groupId, r, TAG_KEYS_ATTR, prior);
        r.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * Puts back a rule that the update revoked. An earlier Floci took rules that AWS refuses, such as one for TCP
     * without ports. EC2 refuses them now, and with them the group could never be put back, so such a rule stays out.
     */
    private static void authorizeAgain(String groupId, IpPermission rule, Consumer<List<IpPermission>> authorize) {
        try {
            authorize.accept(List.of(rule));
        } catch (AwsException e) {
            if (!"InvalidParameterValue".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.warnv("Security group {0} is put back without a rule that EC2 refuses: {1}", groupId, e.getMessage());
        }
    }

    private static List<IpPermission> permissions(JsonNode saved) {
        List<IpPermission> permissions = new ArrayList<>();
        try {
            for (JsonNode perm : saved) {
                permissions.add(MAPPER.treeToValue(perm, IpPermission.class));
            }
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable security group rule in the update snapshot", e);
        }
        return permissions;
    }

    /**
     * The saved rules with a source the group does not carry now, so restoring them never adds a
     * duplicate source.
     */
    private static List<IpPermission> missing(List<IpPermission> saved, List<IpPermission> current,
                                              UnaryOperator<String> peerGroupId) {
        Set<String> present = sourceKeys(current, peerGroupId);
        return saved.stream()
                .filter(perm -> !present.containsAll(sourceKeys(List.of(perm), peerGroupId)))
                .toList();
    }

    /**
     * One {@link #permissionKey} per source the permissions hold, each as if its source stood alone
     * in its own permission, the shape an inline rule has. A permission with no source keeps its own
     * key.
     */
    private static Set<String> sourceKeys(List<IpPermission> permissions, UnaryOperator<String> peerGroupId) {
        Set<String> keys = new LinkedHashSet<>();
        for (IpPermission permission : permissions) {
            singleSources(permission).forEach(single -> keys.add(permissionKey(single, peerGroupId)));
        }
        return keys;
    }

    /** The permission split into one permission per source, as an inline rule has; one with no source stays whole. */
    private static List<IpPermission> singleSources(IpPermission permission) {
        List<IpPermission> sources = new ArrayList<>();
        permission.getIpRanges().forEach(range -> sources.add(withSource(permission, single -> single
                .setIpRanges(List.of(range)))));
        permission.getIpv6Ranges().forEach(range -> sources.add(withSource(permission, single -> single
                .setIpv6Ranges(List.of(range)))));
        permission.getUserIdGroupPairs().forEach(pair -> sources.add(withSource(permission, single -> single
                .setUserIdGroupPairs(List.of(pair)))));
        permission.getPrefixListIds().forEach(list -> sources.add(withSource(permission, single -> single
                .setPrefixListIds(List.of(list)))));
        if (sources.isEmpty()) {
            sources.add(permission);
        }
        return sources;
    }

    private static IpPermission withSource(IpPermission permission, Consumer<IpPermission> source) {
        IpPermission single = new IpPermission();
        single.setIpProtocol(permission.getIpProtocol());
        single.setFromPort(permission.getFromPort());
        single.setToPort(permission.getToPort());
        source.accept(single);
        return single;
    }

    private static void restoreRuleKeys(StackResource r, String attrKey, JsonNode direction) {
        String keys = CfnRollback.snapshotText(direction, "ruleKeys");
        if (keys == null) {
            r.getAttributes().remove(attrKey);
        } else {
            r.getAttributes().put(attrKey, keys);
        }
    }

    private static Set<String> parseRuleKeys(String stored) {
        if (stored == null || stored.isEmpty()) {
            return Set.of();
        }
        return Arrays.stream(stored.split("\n", -1)).map(Ec2SecurityGroupCfnProvisioner::asComparedNow)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * A recorded key with its protocol and ports as {@link SecurityGroupPolicy#ruleShape} has them. An earlier Floci
     * recorded them as the template spells them, and ports for protocols that have none.
     */
    private static String asComparedNow(String key) {
        String[] parts = key.split("\\|", -1);
        if (parts.length != RECORDED_PARTS_WITH_PORTS) {
            return key;
        }
        IpPermission traffic = new IpPermission();
        traffic.setIpProtocol(parts[0]);
        traffic.setFromPort(recordedPort(parts[1]));
        traffic.setToPort(recordedPort(parts[2]));
        return SecurityGroupPolicy.ruleShape(traffic) + "|"
                + String.join("|", Arrays.asList(parts).subList(3, parts.length));
    }

    private static Integer recordedPort(String port) {
        return "null".equals(port) ? null : Integer.valueOf(port);
    }

    /**
     * Resolves a peer group's name to its id, the same lookup {@code Ec2Service} performs when it
     * stores an authorized rule: in the Region's default VPC, whichever VPC the authorized group is
     * in, as AWS does ("For security groups in a nondefault VPC, you must specify the group ID").
     * A name matching nothing there stays a name, which authorize then refuses.
     */
    private UnaryOperator<String> peerGroupIdResolver(String region) {
        return groupName -> ec2Service.defaultVpcGroupIdByName(region, groupName).orElse(groupName);
    }

    /**
     * Identity of a permission for duplicate detection. {@link IpPermission} and the range types
     * it holds define no {@code equals}, so compare a canonical rendering instead. Descriptions
     * are left out: AWS treats a rule differing only by description as the same rule.
     */
    private static String permissionKey(IpPermission p, UnaryOperator<String> peerGroupId) {
        return permissionKey(p, peerGroupId, CidrCanonicalizer::canonicalOrSelf);
    }

    /**
     * EC2 stores rule CIDRs canonicalised, so a template's "10.0.0.5/8" has to key the same as the
     * stored "10.0.0.0/8" or every update re-authorizes it into InvalidPermission.Duplicate.
     * {@code cidr} maps each CIDR to its keyed spelling; identity reproduces the keys an earlier
     * Floci recorded, before CIDRs were canonicalised. Protocol and ports key as EC2 compares them, so
     * an explicit all-traffic rule with ports 0/0 matches the stored default that has none.
     */
    private static String permissionKey(IpPermission p, UnaryOperator<String> peerGroupId,
                                        UnaryOperator<String> cidr) {
        return String.join("|",
                SecurityGroupPolicy.ruleShape(p),
                p.getIpRanges().stream().map(IpRange::getCidrIp).filter(Objects::nonNull)
                        .map(cidr).sorted()
                        .collect(Collectors.joining(",")),
                p.getIpv6Ranges().stream().map(Ipv6Range::getCidrIpv6).filter(Objects::nonNull)
                        .map(cidr).sorted()
                        .collect(Collectors.joining(",")),
                p.getUserIdGroupPairs().stream()
                        .map(g -> peerIdentity(g, peerGroupId))
                        .filter(Objects::nonNull).sorted()
                        .collect(Collectors.joining(",")),
                p.getPrefixListIds().stream().map(PrefixListId::getPrefixListId)
                        .filter(Objects::nonNull).sorted()
                        .collect(Collectors.joining(",")));
    }

    /**
     * How a peer group is identified when two permissions are compared: its id whenever one can be
     * had. A stored pair already carries one, because authorize resolves the name as it records the
     * rule, while a pair straight from the template carries only the name it was declared with.
     * Keying a resolved id against an unresolved name never matches, which re-authorized a rule
     * naming its peer through {@code SourceSecurityGroupName} on every single update.
     */
    private static String peerIdentity(UserIdGroupPair pair, UnaryOperator<String> peerGroupId) {
        if (pair.getGroupId() != null) {
            return pair.getGroupId();
        }
        return pair.getGroupName() == null ? null : peerGroupId.apply(pair.getGroupName());
    }

    private boolean stands(String groupId, String region) {
        try {
            return !ec2Service.describeSecurityGroups(region, List.of(groupId), List.of(), Map.of()).isEmpty();
        } catch (AwsException notFound) {
            return false;
        }
    }

    /**
     * The security group this stack resource already points at, when an UpdateStack re-invocation
     * left it unchanged. Unlike most resources the physical id here is the group <em>id</em>, not
     * the name, so the rename check compares the stored group's name against the template's.
     *
     * <p>Returns {@code null} for a fresh create, a group deleted out of band, or any change AWS
     * treats as a replacement: GroupName, GroupDescription and VpcId are all immutable on a
     * security group, so a template that changes one wants a new group, not an edit to this one.
     * The caller then creates.
     */
    private SecurityGroup existingSecurityGroupToReconcile(String priorPhysicalId, String groupName,
                                                           String description, String vpcId, String region) {
        if (priorPhysicalId == null || priorPhysicalId.isBlank()) {
            return null;
        }
        try {
            return ec2Service.describeSecurityGroups(region, List.of(priorPhysicalId), List.of(), Map.of())
                    .stream()
                    .filter(existing -> groupName == null || groupName.equals(existing.getGroupName()))
                    .filter(existing -> description == null || description.equals(existing.getDescription()))
                    // Compare the VpcId the template would actually get, not the raw property.
                    // createSecurityGroup resolves an omitted VpcId to the region's default VPC,
                    // so the stored group always has one: comparing against a null property would
                    // either force a replacement on every update, or - the bug - let a template
                    // that drops VpcId keep a group sitting in the explicit VPC it named before.
                    .filter(existing -> effectiveVpcId(vpcId, region).equals(existing.getVpcId()))
                    .findFirst()
                    .orElse(null);
        } catch (AwsException notFound) {
            // Expected when the group was deleted out of band since the prior update.
            LOG.debugv(notFound, "No existing security group {0} found on file, falling back to create",
                    priorPhysicalId);
            return null;
        }
    }
}
