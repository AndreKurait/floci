package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EKS::AccessEntry} as CreateAccessEntry and AssociateAccessPolicy do, each request with the
 * permission it needs ({@link CfnEksAccessEntries}). {@code Ref} and {@code AccessEntryArn} are the entry's ARN.
 * {@code ClusterName}, {@code PrincipalArn} and {@code Type} are create-only. An update sets {@code Username} and
 * {@code KubernetesGroups}, a dropped one to EKS's default, and associates the policies of {@code AccessPolicies};
 * those of the previous template it no longer lists are disassociated, ones associated outside the stack stay.
 */
@ApplicationScoped
public class EksAccessEntryCfnProvisioner extends EksMemberProvisioner {

    private static final String TYPE = "AWS::EKS::AccessEntry";

    private final EksService eks;
    private final CfnEksAccessEntries entries;

    @Inject
    public EksAccessEntryCfnProvisioner(EksService eks, CfnEksAccessEntries entries) {
        this.eks = eks;
        this.entries = entries;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    EksService eks() {
        return eks;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        PropertyChanges changes = ctx.changes(TYPE, props);
        Start start = start(r, ctx, changes);
        JsonNode properties = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        String clusterName = text(properties, "ClusterName");
        String principal = text(properties, "PrincipalArn");
        String username = text(properties, "Username");
        List<String> groups = texts(properties, "KubernetesGroups");
        Map<String, AccessScope> policies = policies(properties.path("AccessPolicies"));
        Map<String, String> tags = ReservedTags.stripReservedTags(ctx.resolveTags(props, "Tags"));
        AccessEntry prior = start.priorId() == null ? null : entries.find(start.priorId()).orElse(null);
        if (start.replaces() && prior != null && prior.clusterName().equals(clusterName)
                && prior.principalArn().equals(principal)) {
            // Only Type changed: the principal has its one entry on the cluster until the update is over.
            throw CfnExceptions.customNamedReplacement(principal);
        }
        Cluster cluster = settledCluster(clusterName);
        if (start.keeps() && prior != null) {
            // The policies have actions of their own: an update that leaves them does not give back one taken away.
            boolean identity = changed(changes, "Username", ctx) || changed(changes, "KubernetesGroups", ctx);
            boolean access = changed(changes, "AccessPolicies", ctx);
            Map<String, AccessScope> before = policies(ctx.priorProperties() == null ? null
                    : ctx.priorEngine().resolveNodeOmittingNoValue(ctx.priorProperties().get("AccessPolicies")));
            update(r, ctx, cluster, prior, identity ? new Identity(username, groups) : null,
                    access ? policies : Map.of(), access ? before.keySet() : Set.of(), tags);
        } else {
            CreateAccessEntryRequest request = new CreateAccessEntryRequest(principal, text(properties, "Type"),
                    username, groups, tags, null);
            ctx.requireCreate(r, props);
            create(r, ctx, start, () -> entries.create(cluster, request, ctx.region()).accessEntryArn(),
                    () -> policies.forEach((policy, scope) ->
                            entries.associate(cluster, principal, policy, scope, ctx.region())));
        }
        r.getAttributes().put("AccessEntryArn", r.getPhysicalId());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    /** What an update sets of an entry's Kubernetes identity; a null member goes back to its default. */
    private record Identity(String username, List<String> groups) { }

    private void update(StackResource r, ProvisionContext ctx, Cluster cluster, AccessEntry live, Identity identity,
                        Map<String, AccessScope> policies, Set<String> previous, Map<String, String> tags) {
        String principal = live.principalArn();
        Map<String, AccessScope> held = entries.policies(cluster, principal);
        ObjectNode snapshot = MAPPER.createObjectNode().put("cluster", cluster.getName()).put("principal", principal);
        if (identity != null) {
            snapshot.put("username", live.username());
            snapshot.set("groups", MAPPER.valueToTree(live.kubernetesGroups()));
        }
        ObjectNode heldBefore = snapshot.putObject("policies");
        policies.keySet().forEach(policy -> heldBefore.set(policy, MAPPER.valueToTree(held.get(policy))));
        List<String> dropped = previous.stream()
                .filter(policy -> held.containsKey(policy) && !policies.containsKey(policy)).toList();
        dropped.forEach(policy -> heldBefore.set(policy, MAPPER.valueToTree(held.get(policy))));
        update(r, ctx, live.accessEntryArn(), snapshot, tags, () -> {
            if (identity != null) {
                entries.update(cluster.getName(), principal, identity.username(), identity.groups(), ctx.region());
            }
            policies.forEach((policy, scope) ->
                    entries.associate(cluster, principal, policy, scope, ctx.region()));
            dropped.forEach(policy -> entries.disassociate(cluster, principal, policy, ctx.region()));
        });
    }

    @Override
    void restore(JsonNode snapshot) {
        String principal = JsonNodes.asText(snapshot.path("principal"));
        String region = JsonNodes.asText(snapshot.path("region"));
        Cluster cluster = settledCluster(JsonNodes.asText(snapshot.path("cluster")));
        if (snapshot.has("groups")) {
            entries.update(cluster.getName(), principal, text(snapshot, "username"), texts(snapshot, "groups"), region);
        }
        snapshot.path("policies").properties().forEach(policy -> {
            if (policy.getValue().isNull()) {
                entries.disassociate(cluster, principal, policy.getKey(), region);
            } else {
                entries.associate(cluster, principal, policy.getKey(),
                        MAPPER.convertValue(policy.getValue(), AccessScope.class), region);
            }
        });
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /** The template's access policies by ARN, each scope as EKS stores it. */
    private static Map<String, AccessScope> policies(JsonNode list) {
        Map<String, AccessScope> policies = new LinkedHashMap<>();
        if (list instanceof ArrayNode items) {
            for (JsonNode item : items) {
                JsonNode scope = item.path("AccessScope");
                List<String> namespaces = texts(scope, "Namespaces");
                policies.put(text(item, "PolicyArn"), new AccessScope(text(scope, "Type"),
                        namespaces == null ? List.of() : namespaces.stream().distinct().toList()));
            }
        }
        return policies;
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        entries.tag(arn, tags, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        entries.untag(arn, keys, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        AccessEntry entry = entries.find(physicalId).orElse(null);
        if (entry == null) {
            return;
        }
        activeCluster(entry.clusterName()).ifPresent(cluster -> CfnDeletes.safeDelete("EKS access entry", physicalId,
                () -> entries.delete(cluster, entry.principalArn(), region), "ResourceNotFoundException"));
    }
}
