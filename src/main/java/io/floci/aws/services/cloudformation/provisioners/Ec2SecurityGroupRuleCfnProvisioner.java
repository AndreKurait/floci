package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for the standalone security-group rule resources:
 * {@code AWS::EC2::SecurityGroupIngress} and {@code AWS::EC2::SecurityGroupEgress} (issue #1992).
 *
 * <p>The rule-object to {@link IpPermission} mapping lives here as
 * {@link #toIpPermission(JsonNode, ProvisionContext)} because the inline
 * {@code SecurityGroupIngress}/{@code SecurityGroupEgress} properties of
 * {@code AWS::EC2::SecurityGroup} take the same shape. {@link Ec2SecurityGroupCfnProvisioner}
 * provisions the group and calls this method, so there is one mapping rather than two.
 */
@ApplicationScoped
public class Ec2SecurityGroupRuleCfnProvisioner implements CfnResourceProvisioner {

    private static final String GROUP = "AWS::EC2::SecurityGroup";
    private static final String INGRESS = "AWS::EC2::SecurityGroupIngress";
    private static final String EGRESS = "AWS::EC2::SecurityGroupEgress";
    private static final Set<String> COMMON_PROPERTIES =
            Set.of("CidrIp", "CidrIpv6", "Description", "FromPort", "GroupId", "IpProtocol", "ToPort");
    private static final Set<String> INGRESS_PROPERTIES =
            Set.of("GroupName", "SourcePrefixListId", "SourceSecurityGroupId",
                    "SourceSecurityGroupName", "SourceSecurityGroupOwnerId");
    private static final Set<String> EGRESS_PROPERTIES =
            Set.of("DestinationPrefixListId", "DestinationSecurityGroupId");
    private static final String RULE = "Security group rule";
    /** The description an in-place update replaced, for {@link #rollbackUpdate} to put back. */
    static final String DESCRIPTION_SNAPSHOT_ATTR = "__FlociSgRuleDescription";

    private final Ec2Service ec2Service;
    private final CfnResourceAccess access;
    /**
     * The stack of each rule that a resource made since the start. Resources that are created side by side do not see
     * each other's attributes, so the one that repeats a rule of its stack learns it here.
     */
    private final Map<String, String> stackByRuleId = new ConcurrentHashMap<>();
    /**
     * Held while a resource adds its rule to a group, takes one over and revokes the group's default ones, so whoever
     * meets a rule finds its stack too, and none is revoked while another resource takes it over.
     */
    private final StripedLocks ruleCreation = new StripedLocks(64);

    @Inject
    public Ec2SecurityGroupRuleCfnProvisioner(Ec2Service ec2Service, CfnResourceAccess access) {
        this.ec2Service = ec2Service;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INGRESS, EGRESS);
    }

    @Override
    public Set<String> importIdentifiers(String resourceType) {
        return Set.of("Id");
    }

    @Override
    public void importResource(StackResource resource, JsonNode properties, Map<String, String> identifiers,
                               ProvisionContext ctx) {
        boolean egress = EGRESS.equals(resource.getResourceType());
        properties = importProperties(properties, egress, ctx.engine());
        if (!properties.hasNonNull("IpProtocol")
                || (!properties.hasNonNull("GroupId") && (egress || !properties.hasNonNull("GroupName")))) {
            throw new AwsException("ValidationError", "A security group rule requires IpProtocol and a group", 400);
        }
        toIpPermission(properties, ctx);
        String id = identifiers.get("Id");
        SecurityGroupRule rule = ec2Service.describeSecurityGroupRules(ctx.region(), List.of(), List.of(id)).stream()
                .filter(candidate -> candidate.isEgress() == egress).findFirst().orElseThrow(() ->
                        new AwsException("ValidationError", "Security group rule " + id + " does not exist", 400));
        resource.setPhysicalId(rule.getSecurityGroupRuleId());
        resource.getAttributes().put("Id", rule.getSecurityGroupRuleId());
    }

    private JsonNode importProperties(JsonNode properties, boolean egress, CloudFormationTemplateEngine engine) {
        Set<String> directionProperties = egress ? EGRESS_PROPERTIES : INGRESS_PROPERTIES;
        CfnPropertyTypes.Reader reader = new CfnPropertyTypes.Reader(engine);
        ObjectNode resolved = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            String key = property.getKey();
            if (!COMMON_PROPERTIES.contains(key) && !directionProperties.contains(key)) {
                throw new AwsException("ValidationError", "Unsupported security group rule property " + key, 400);
            }
            String shape = "FromPort".equals(key) || "ToPort".equals(key) ? "Integer" : "String";
            JsonNode value = reader.read("/" + key, property.getValue(), shape);
            if (value != null) {
                resolved.set(key, value);
            }
        }
        reader.finish();
        return resolved;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean ingress = switch (r.getResourceType()) {
            case INGRESS -> true;
            case EGRESS -> false;
            default -> throw new IllegalStateException(
                    "Ec2SecurityGroupRuleCfnProvisioner cannot handle " + r.getResourceType());
        };

        String groupId = resolveGroupId(props, ctx);
        IpPermission perm = toIpPermission(props, ctx);

        // The rule this one replaces: the prior physical id an update names, else the one the resource records, as
        // upstream reads it, so a description-only change finds the previous rule in either case.
        String previousRuleId = ctx.priorPhysicalId() != null ? ctx.priorPhysicalId() : r.getPhysicalId();
        boolean hadPrevious = previousRuleId != null && previousRuleId.startsWith("sgr-");
        if (ctx.isUpdate() && groupId != null && !groupId.isBlank()) {
            SecurityGroupRule current = ec2Service.describeSecurityGroupRules(
                            ctx.region(), List.of(groupId), List.of(previousRuleId)).stream()
                    .filter(rule -> rule.isEgress() != ingress && matchesPermission(rule, perm, ctx, groupId))
                    .findFirst().orElse(null);
            if (current != null) {
                if ((props.has("Description") || ctx.previouslyDeclared("Description"))
                        && !Objects.equals(current.getDescription(), ctx.resolveOptional(props, "Description"))) {
                    // The description this in-place update replaces, for rollbackUpdate to put back.
                    ObjectNode prior = JacksonConfig.jsonMapper().createObjectNode()
                            .put("region", ctx.region()).put("groupId", groupId).put("ruleId", previousRuleId);
                    prior.put("description", current.getDescription() == null ? "" : current.getDescription());
                    r.getAttributes().put(DESCRIPTION_SNAPSHOT_ATTR, prior.toString());
                    if (ingress) {
                        ec2Service.updateSecurityGroupRuleDescriptionsIngress(ctx.region(), groupId, List.of(perm));
                    } else {
                        ec2Service.updateSecurityGroupRuleDescriptionsEgress(ctx.region(), groupId, List.of(perm));
                    }
                }
                name(r, previousRuleId);
                return;
            }
            ctx.requireCreate(r, props);
        }

        synchronized (ruleCreation.lockFor(String.valueOf(groupId))) {
            authorizeAndName(r, ingress, groupId, perm, hadPrevious ? previousRuleId : null, ctx);
        }
    }

    /**
     * Authorizes the rule, or names the equal one that the stack has already, in the place of the previous one. The
     * first separate egress rule of a stack's group takes the place of the default ones too, as in CloudFormation.
     */
    private void authorizeAndName(StackResource r, boolean ingress, String groupId, IpPermission perm,
                                  String previousRuleId, ProvisionContext ctx) {
        boolean hadPrevious = previousRuleId != null;
        List<SecurityGroupRule> otherDefaults = ingress
                ? List.of() : otherDefaults(r, groupId, perm, previousRuleId, ctx);
        otherDefaults.forEach(rule -> requireRevoke(ctx.region(), rule.getSecurityGroupRuleId()));
        List<SecurityGroupRule> rules;
        boolean created = true;
        boolean groupsDefault = false;
        try {
            rules = authorize(ingress, ctx, groupId, perm);
        } catch (AwsException e) {
            if (!"InvalidPermission.Duplicate".equals(e.getErrorCode())) {
                throw e;
            }
            // A change to the description alone names the very rule the previous run created, which EC2
            // rejects as a duplicate. That rule already stands, so only its description is updated.
            Optional<SecurityGroupRule> same = hadPrevious
                    ? findSameCidrRule(ctx.region(), groupId, previousRuleId, perm) : Optional.empty();
            if (same.isPresent()) {
                ObjectNode prior = JacksonConfig.jsonMapper().createObjectNode()
                        .put("region", ctx.region()).put("groupId", groupId).put("ruleId", previousRuleId);
                prior.put("description", same.get().getDescription());
                r.getAttributes().put(DESCRIPTION_SNAPSHOT_ATTR, prior.toString());
                describe(ctx.region(), groupId, same.get(), perm);
                name(r, previousRuleId);
                return;
            }
            // CloudFormation deploys a rule that the stack has already: in the group itself, as CDK declares the
            // default egress rule again with disableInlineRules, or by another resource. The rule stands, and this
            // resource names it too. A duplicate of any other rule is a real failure.
            SecurityGroupRule standing = ec2Service.describeSecurityGroupRules(ctx.region(), List.of(groupId), List.of())
                    .stream().filter(rule -> rule.isEgress() != ingress && matchesPermission(rule, perm, ctx, groupId))
                    .filter(rule -> madeByStack(groupId, rule.getSecurityGroupRuleId(), r, ctx))
                    .findFirst().orElseThrow(() -> e);
            created = false;
            groupsDefault = isGroupsDefault(standing, r, ctx);
            rules = List.of(standing);
        }

        // Ref and Fn::GetAtt Id both return the rule id, as they do in CloudFormation. The logical
        // id is only a fallback for the (unreachable in practice) case of no rule being recorded —
        // a null physical id would make the stack skip this resource on delete.
        String ruleId = !rules.isEmpty() && rules.get(0).getSecurityGroupRuleId() != null
                ? rules.get(0).getSecurityGroupRuleId()
                : r.getLogicalId();
        boolean leavesPrevious = hadPrevious && !previousRuleId.equals(ruleId);
        boolean held = leavesPrevious && isHeldByAnother(previousRuleId, r, ctx);
        Map<String, String> priorAttributes = new HashMap<>(r.getAttributes());
        if (groupsDefault) {
            // Nothing else declares it, so it is this resource's now, as it declares it. The other default goes first:
            // a failure here leaves this one to the group.
            otherDefaults.forEach(rule -> remove(ctx.region(), rule.getSecurityGroupRuleId()));
            describe(ctx.region(), groupId, rules.getFirst(), perm);
            stackByRuleId.put(ruleId, stackKey(ctx));
        }
        name(r, ruleId);
        if (created && !otherDefaults.isEmpty()) {
            CfnRollback.guarded(r, ctx, true, () -> remove(ctx.region(), ruleId), () -> { },
                    () -> otherDefaults.forEach(rule -> remove(ctx.region(), rule.getSecurityGroupRuleId())));
        }
        if (leavesPrevious && ctx.isUpdate()) {
            // The update can still fail, so the previous rule stands until it commits. A rule that something else
            // of the stack has stays when it fails, and the group's default one goes with this resource.
            ReplacementCleanup.record(r, ctx, priorAttributes, true, created || groupsDefault);
            if (held) {
                ReplacementCleanup.release(r, previousRuleId::equals);
            }
        } else if (leavesPrevious && !held) {
            revoke(ctx.region(), previousRuleId);
        }
    }

    /**
     * Has the resource name the rule. Equal rules of a stack are one rule with one id on AWS, and removing one of
     * their resources leaves it (measured in github.com/go-to-k/cdkd/pull/4506). So the resource also claims it, and
     * {@link #delete(StackResource, String, Collection)} is told of the others that do.
     */
    private static void name(StackResource r, String ruleId) {
        r.setPhysicalId(ruleId);
        r.getAttributes().put("Id", ruleId);
        CfnWrittenPolicy.claim(r.getAttributes(), List.of(ruleId), null);
    }

    /** Protocol and ports as EC2 compares them: an all-traffic rule has no ports, whatever either side names. */
    private static boolean isForTraffic(SecurityGroupRule rule, IpPermission permission) {
        IpPermission standing = new IpPermission();
        standing.setIpProtocol(rule.getIpProtocol());
        standing.setFromPort(rule.getFromPort());
        standing.setToPort(rule.getToPort());
        return SecurityGroupPolicy.ruleShape(standing).equals(SecurityGroupPolicy.ruleShape(permission));
    }

    private boolean matchesPermission(SecurityGroupRule rule, IpPermission permission,
                                      ProvisionContext ctx, String groupId) {
        if (!isForTraffic(rule, permission)) {
            return false;
        }
        if (permission.getIpRanges().size() == 1) {
            return CidrCanonicalizer.sameBlock(rule.getCidrIpv4(), permission.getIpRanges().getFirst().getCidrIp());
        }
        if (permission.getIpv6Ranges().size() == 1) {
            return CidrCanonicalizer.sameBlock(rule.getCidrIpv6(), permission.getIpv6Ranges().getFirst().getCidrIpv6());
        }
        if (permission.getPrefixListIds().size() == 1) {
            return Objects.equals(rule.getPrefixListId(), permission.getPrefixListIds().getFirst().getPrefixListId());
        }
        if (permission.getUserIdGroupPairs().size() != 1 || rule.getReferencedGroupInfo() == null) {
            return false;
        }
        UserIdGroupPair peer = permission.getUserIdGroupPairs().getFirst();
        String peerId = peer.getGroupId();
        if (peerId == null && peer.getGroupName() != null) {
            // A peer's name is resolved in the default VPC, as authorize resolved it when it recorded the rule.
            peerId = ec2Service.defaultVpcGroupIdByName(ctx.region(), peer.getGroupName()).orElse(null);
        }
        return peerId != null && peerId.equals(rule.getReferencedGroupInfo().getGroupId())
                && (peer.getUserId() == null || peer.getUserId().equals(rule.getReferencedGroupInfo().getUserId()));
    }

    /** A description-only update records no replacement, so the default would leave the snapshot behind. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(DESCRIPTION_SNAPSHOT_ATTR);
        return CfnResourceProvisioner.super.completeUpdate(resource);
    }

    /** The rule that a recorded replacement left stays while another resource of the stack names it. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource, Collection<StackResource> peers) {
        resource.getAttributes().remove(DESCRIPTION_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, (type, ruleId, region) -> {
            if (!CfnWrittenPolicy.isClaimed(CfnWrittenPolicy.attributesOf(peers), ruleId)) {
                delete(type, ruleId, region);
            }
        });
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource, Collection<StackResource> peers) {
        return completeUpdate(resource, peers);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(DESCRIPTION_SNAPSHOT_ATTR);
        CfnResourceProvisioner.super.clearUpdate(resource);
    }

    /**
     * Puts back the description an update changed in place. Any other update replaced the rule, which
     * the default rollback handles only when it recorded the replacement.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode prior = CfnRollback.updateSnapshot(resource, DESCRIPTION_SNAPSHOT_ATTR);
        if (prior == null) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        String description = JsonNodes.asText(prior.path("description"), "");
        ec2Service.modifySecurityGroupRules(JsonNodes.asText(prior.path("region")), JsonNodes.asText(prior.path("groupId")),
                List.of(Map.of("SecurityGroupRuleId", JsonNodes.asText(prior.path("ruleId")), "Description", description)));
        resource.getAttributes().remove(DESCRIPTION_SNAPSHOT_ATTR);
        return true;
    }

    private List<SecurityGroupRule> authorize(boolean ingress, ProvisionContext ctx, String groupId, IpPermission perm) {
        synchronized (ruleCreation.lockFor(String.valueOf(groupId))) {
            List<SecurityGroupRule> rules = ingress
                    ? ec2Service.authorizeSecurityGroupIngress(ctx.region(), groupId, List.of(perm))
                    : ec2Service.authorizeSecurityGroupEgress(ctx.region(), groupId, List.of(perm));
            rules.stream().map(SecurityGroupRule::getSecurityGroupRuleId).filter(Objects::nonNull)
                    .forEach(id -> stackByRuleId.put(id, stackKey(ctx)));
            return rules;
        }
    }

    private void revoke(String region, String ruleId) {
        requireRevoke(region, ruleId);
        remove(region, ruleId);
    }

    private void remove(String region, String ruleId) {
        ec2Service.deleteSecurityGroupRule(region, ruleId);
        stackByRuleId.remove(ruleId);
    }

    /** Requires what revoking the rule needs on its group, which the stack knows by the rule's ID alone. */
    private void requireRevoke(String region, String ruleId) {
        if (access.enforces()) {
            ec2Service.describeSecurityGroupRules(region, List.of(), List.of(ruleId)).forEach(rule -> access.require(
                    rule.isEgress() ? "ec2:RevokeSecurityGroupEgress" : "ec2:RevokeSecurityGroupIngress",
                    JacksonConfig.jsonMapper().createObjectNode().put("GroupId", rule.getGroupId()), region));
        }
    }

    private static String stackKey(ProvisionContext ctx) {
        return String.join("/", ctx.accountId(), ctx.region(), ctx.stackName());
    }

    /**
     * Whether the group is the stack's own, or a resource of the stack made the rule, also one that an update gave
     * another since. Its own by its type: a custom resource can return the id of any group.
     */
    private boolean madeByStack(String groupId, String ruleId, StackResource resource, ProvisionContext ctx) {
        return stackKey(ctx).equals(stackByRuleId.get(ruleId)) || isNamedByAnother(ruleId, resource, ctx)
                || isOwed(ruleId, resource, ctx)
                || ctx.engine().attributesOf(GROUP, groupId).isPresent();
    }

    private static boolean isNamedByAnother(String ruleId, StackResource resource, ProvisionContext ctx) {
        return CfnWrittenPolicy.peersOf(ctx, resource).stream().anyMatch(attributes -> ruleId.equals(attributes.get("Id")));
    }

    /** Whether a resource of the stack, this one or another, is to delete the rule yet. */
    private static boolean isOwed(String ruleId, StackResource resource, ProvisionContext ctx) {
        return ReplacementCleanup.owesDelete(resource.getAttributes(), ruleId)
                || CfnWrittenPolicy.peersOf(ctx, resource).stream()
                        .anyMatch(attributes -> ReplacementCleanup.owesDelete(attributes, ruleId));
    }

    /** The recorded rule, if it is the CIDR rule {@code perm} declares. */
    private Optional<SecurityGroupRule> findSameCidrRule(String region, String groupId, String ruleId, IpPermission perm) {
        return ec2Service.describeSecurityGroupRules(region, List.of(groupId), List.of(ruleId)).stream()
                .filter(rule -> isForTraffic(rule, perm) && sameCidr(rule, perm))
                .findFirst();
    }

    private static boolean sameCidr(SecurityGroupRule rule, IpPermission perm) {
        String cidr4 = perm.getIpRanges().isEmpty() ? null : perm.getIpRanges().getFirst().getCidrIp();
        String cidr6 = perm.getIpv6Ranges().isEmpty() ? null : perm.getIpv6Ranges().getFirst().getCidrIpv6();
        return (cidr4 == null ? rule.getCidrIpv4() == null : CidrCanonicalizer.sameBlock(rule.getCidrIpv4(), cidr4))
                && (cidr6 == null ? rule.getCidrIpv6() == null : CidrCanonicalizer.sameBlock(rule.getCidrIpv6(), cidr6));
    }

    /** Gives a CIDR rule that stands already the description {@code perm} declares for it. */
    private void describe(String region, String groupId, SecurityGroupRule rule, IpPermission perm) {
        String description = perm.getIpRanges().isEmpty()
                ? perm.getIpv6Ranges().getFirst().getDescription() : perm.getIpRanges().getFirst().getDescription();
        if (!Objects.equals(rule.getDescription(), description)) {
            ec2Service.modifySecurityGroupRules(region, groupId, List.of(Map.of(
                    "SecurityGroupRuleId", rule.getSecurityGroupRuleId(),
                    "Description", description == null ? "" : description)));
        }
    }

    /**
     * The default rules of the stack's group, IPv4 and IPv6, but for the one that {@code perm} declares. A group
     * outside the stack has none here: another stack may declare the rule, which this one cannot see.
     */
    private List<SecurityGroupRule> otherDefaults(StackResource resource, String groupId, IpPermission perm,
                                                  String previousRuleId, ProvisionContext ctx) {
        if (groupId == null || ctx.engine().attributesOf(GROUP, groupId).isEmpty()) {
            return List.of();
        }
        return ec2Service.describeSecurityGroupRules(ctx.region(), List.of(groupId), List.of()).stream()
                .filter(rule -> isGroupsDefault(rule, resource, ctx)
                        && !rule.getSecurityGroupRuleId().equals(previousRuleId)
                        && !matchesPermission(rule, perm, ctx, groupId))
                .toList();
    }

    /** The rules EC2 gave the group by itself, IPv4 and IPv6, as {@link #isUndeclaredDefault} knows them. */
    static List<SecurityGroupRule> defaultEgressRules(Ec2Service ec2Service, String groupId, StackResource resource,
                                                      Predicate<SecurityGroupRule> declaredInline,
                                                      ProvisionContext ctx) {
        return ec2Service.describeSecurityGroupRules(ctx.region(), List.of(groupId), List.of()).stream()
                .filter(rule -> isUndeclaredDefault(rule, resource, declaredInline, ctx)).toList();
    }

    private boolean isGroupsDefault(SecurityGroupRule rule, StackResource resource, ProvisionContext ctx) {
        return !stackByRuleId.containsKey(rule.getSecurityGroupRuleId())
                && isUndeclaredDefault(rule, resource, candidate -> isDeclaredInline(candidate, ctx), ctx);
    }

    /**
     * Whether the rule is one EC2 gives each new group, all traffic to every address without a description, and no
     * resource of the stack declares it yet, on its own or in the group. A rule that this update replaced is none
     * either: a rollback puts it back.
     */
    private static boolean isUndeclaredDefault(SecurityGroupRule rule, StackResource resource,
                                               Predicate<SecurityGroupRule> declaredInline, ProvisionContext ctx) {
        String ruleId = rule.getSecurityGroupRuleId();
        return isAllTrafficEgress(rule) && rule.getDescription() == null
                && !isNamedByAnother(ruleId, resource, ctx)
                && !isOwed(ruleId, resource, ctx)
                && !declaredInline.test(rule);
    }

    private static boolean isAllTrafficEgress(SecurityGroupRule rule) {
        return rule.isEgress() && "-1".equals(rule.getIpProtocol())
                && ("0.0.0.0/0".equals(rule.getCidrIpv4()) || "::/0".equals(rule.getCidrIpv6()));
    }

    /** Whether the rule stays when this resource leaves it: another names it, or its group declares it inline. */
    private boolean isHeldByAnother(String ruleId, StackResource resource, ProvisionContext ctx) {
        return isNamedByAnother(ruleId, resource, ctx)
                || isHeldInline(ctx.region(), ruleId, rule -> isDeclaredInline(rule, ctx));
    }

    private static boolean isDeclaredInline(SecurityGroupRule rule, ProvisionContext ctx) {
        return ctx.engine().attributesOf(GROUP, rule.getGroupId())
                .filter(group -> Ec2SecurityGroupCfnProvisioner.declaresInline(group, rule)).isPresent();
    }

    /**
     * Whether the rule's group declares it inline too, as {@code declaredInline} tells, and has no other record of it,
     * as after an update that moved the rule into the group: the group did not authorize again what it had.
     */
    private boolean isHeldInline(String region, String ruleId, Predicate<SecurityGroupRule> declaredInline) {
        if (ruleId == null || !ruleId.startsWith("sgr-")) {
            return false;
        }
        SecurityGroupRule rule = ec2Service.describeSecurityGroupRules(region, List.of(), List.of(ruleId)).stream()
                .findFirst().orElse(null);
        if (rule == null || rule.getGroupId() == null || !declaredInline.test(rule)) {
            return false;
        }
        String key = Ec2SecurityGroupCfnProvisioner.ruleKey(rule);
        return ec2Service.describeSecurityGroupRules(region, List.of(rule.getGroupId()), List.of()).stream()
                .noneMatch(other -> other.isEgress() == rule.isEgress()
                        && !ruleId.equals(other.getSecurityGroupRuleId())
                        && key.equals(Ec2SecurityGroupCfnProvisioner.ruleKey(other)));
    }

    @Override
    public boolean isDeclaredElsewhere(StackResource resource, String region,
                                       Supplier<Collection<StackResource>> stackResources) {
        return isHeldInline(region, resource.getPhysicalId(), rule -> stackResources.get().stream()
                .anyMatch(group -> GROUP.equals(group.getResourceType()) && rule.getGroupId().equals(group.getPhysicalId())
                        && Ec2SecurityGroupCfnProvisioner.declaresInline(group.getAttributes(), rule)));
    }

    /** The rule stays while another resource of the stack names it. */
    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        if (!CfnWrittenPolicy.isClaimed(CfnWrittenPolicy.attributesOf(peers), resource.getPhysicalId())) {
            delete(resource, region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || !physicalId.startsWith("sgr-")) {
            return;
        }
        // A standalone rule can target a group that outlives the stack, so the permission has to be
        // revoked explicitly. deleteSecurityGroupRule already absorbs the two cases a stack delete
        // runs into, returning false for a rule that is no longer recorded and succeeding when the
        // group itself is gone, so a throw from here is a real failure and belongs to the caller.
        revoke(region, physicalId);
    }

    /**
     * Maps a CloudFormation rule object — the properties of a standalone
     * SecurityGroupIngress/Egress resource, or one entry of a security group's inline
     * {@code SecurityGroupIngress}/{@code SecurityGroupEgress} list — onto the EC2 model.
     */
    public static IpPermission toIpPermission(JsonNode rule, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        IpPermission perm = new IpPermission();
        perm.setIpProtocol(resolve(rule, "IpProtocol", engine));
        if (SecurityGroupPolicy.hasPorts(perm.getIpProtocol())) {
            // One that is there but empty is refused: without it an ICMPv6 rule is for every type or code.
            ctx.resolveOptionalLimit(rule, "FromPort", RULE);
            ctx.resolveOptionalLimit(rule, "ToPort", RULE);
        }
        perm.setFromPort(ctx.resolveOptionalInt(rule, "FromPort"));
        perm.setToPort(ctx.resolveOptionalInt(rule, "ToPort"));
        // One Description property covers whichever peer the rule names, matching CloudFormation.
        String description = resolve(rule, "Description", engine);
        String cidr = resolve(rule, "CidrIp", engine);
        String cidr6 = resolve(rule, "CidrIpv6", engine);
        String peerGroup = firstNonBlank(
                resolve(rule, "SourceSecurityGroupId", engine),
                resolve(rule, "DestinationSecurityGroupId", engine));
        // Ingress also names a peer by group name, with an owner id for a group in another
        // account. Egress has no name variant. Counting only the id form rejected a template
        // that did name exactly one source.
        String peerGroupName = resolve(rule, "SourceSecurityGroupName", engine);
        String peerGroupOwner = resolve(rule, "SourceSecurityGroupOwnerId", engine);
        String prefixList = firstNonBlank(
                resolve(rule, "SourcePrefixListId", engine),
                resolve(rule, "DestinationPrefixListId", engine));

        // "You must specify exactly one of the following sources: an IPv4 address range, an IPv6
        // address range, a prefix list, or a security group." Naming several used to authorize a
        // rule record per peer while only the first id was kept, so delete revoked one of them and
        // an update left the others on the group.
        String peer = firstNonBlank(peerGroup, peerGroupName);
        long sources = Stream.of(cidr, cidr6, peer, prefixList)
                .filter(s -> s != null && !s.isBlank())
                .count();
        // Exactly one, so zero is rejected too. Letting none through sent an IpPermission naming
        // no peer at all, which the stack then reported as successfully provisioned.
        if (sources != 1) {
            throw new AwsException("ValidationError",
                    "A security group rule must specify exactly one of CidrIp, CidrIpv6, "
                    + "a prefix list, or a security group.", 400);
        }

        if (cidr != null && !cidr.isBlank()) {
            IpRange range = new IpRange();
            range.setCidrIp(cidr);
            range.setDescription(description);
            perm.getIpRanges().add(range);
        }
        if (cidr6 != null && !cidr6.isBlank()) {
            Ipv6Range range6 = new Ipv6Range();
            range6.setCidrIpv6(cidr6);
            range6.setDescription(description);
            perm.getIpv6Ranges().add(range6);
        }
        if (prefixList != null && !prefixList.isBlank()) {
            // The destination or source list is part of the rule's identity: two rules differing only in it are
            // distinct, and a rule that dropped it would be a rule to nowhere.
            perm.getPrefixListIds().add(new PrefixListId(prefixList, description));
        }
        if (peer != null && !peer.isBlank()) {
            UserIdGroupPair pair = new UserIdGroupPair();
            // Ec2Service resolves a name to an id on authorize, before it records the rule, so the
            // name form is handed over as-is rather than resolved twice.
            if (peerGroup != null && !peerGroup.isBlank()) {
                pair.setGroupId(peerGroup);
            } else {
                pair.setGroupName(peerGroupName);
            }
            if (peerGroupOwner != null && !peerGroupOwner.isBlank()) {
                pair.setUserId(peerGroupOwner);
            }
            pair.setDescription(description);
            perm.getUserIdGroupPairs().add(pair);
        }
        return perm;
    }

    /**
     * GroupId is the VPC form. GroupName is the EC2-Classic/default-VPC form: look the group up by
     * name so the rule lands on it, falling back to the raw name so a miss reports what was asked
     * for rather than {@code null}.
     */
    private String resolveGroupId(JsonNode props, ProvisionContext ctx) {
        String groupId = ctx.resolveOptional(props, "GroupId");
        if (groupId != null && !groupId.isBlank()) {
            return groupId;
        }
        String groupName = ctx.resolveOptional(props, "GroupName");
        if (groupName == null || groupName.isBlank()) {
            return null;
        }
        return ec2Service.describeSecurityGroups(ctx.region(), List.of(), List.of(groupName), Map.of())
                .stream()
                .map(SecurityGroup::getGroupId)
                .findFirst()
                .orElse(groupName);
    }

    private static String firstNonBlank(String preferred, String fallback) {
        return preferred != null && !preferred.isBlank() ? preferred : fallback;
    }

    private static String resolve(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return engine.resolve(props.get(name));
    }
}
