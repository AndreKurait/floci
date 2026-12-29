package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elb.model.ClassicHealthCheck;
import io.floci.aws.services.elb.model.ClassicListener;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import io.floci.aws.services.elb.model.ClassicLoadBalancerAttributes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/** CloudFormation lifecycle for a Classic load balancer, through the Classic service. */
@ApplicationScoped
public class ElbClassicCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::ElasticLoadBalancing::LoadBalancer";
    /** The properties that ModifyLoadBalancerAttributes takes. */
    private static final List<String> ATTRIBUTES = List.of("AccessLoggingPolicy", "ConnectionDrainingPolicy",
            "ConnectionSettings", "CrossZone");
    private static final String ATTACH_SUBNETS = "elasticloadbalancing:AttachLoadBalancerToSubnets";
    private static final String APPLY_GROUPS = "elasticloadbalancing:ApplySecurityGroupsToLoadBalancer";
    private static final String CREATE_LISTENERS = "elasticloadbalancing:CreateLoadBalancerListeners";
    private static final String DELETE_LISTENERS = "elasticloadbalancing:DeleteLoadBalancerListeners";
    private static final String SNAPSHOT = "__FlociClassicLoadBalancerUpdateSnapshot";
    private static final String USED_SUBNET = CfnRollback.USES_ATTR_PREFIX + "Subnet.";
    private static final String USED_GROUP = CfnRollback.USES_ATTR_PREFIX + "SecurityGroup.";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final ElbClassicService service;

    @Inject
    public ElbClassicCfnProvisioner(ElbClassicService service) {
        this.service = service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(TYPE, Set.of("SourceSecurityGroup"));
    }

    @Override
    public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        JsonNode props = ctx.engine().resolveNodeOmittingNoValue(properties);
        if (props == null || !props.isObject()) {
            throw new AwsException("ValidationError", "Classic load-balancer Properties must be an object.", 400);
        }
        rejectUnsupportedPolicies(props);
        List<ClassicListener> listeners = listeners(props);
        ElbClassicCfnPolicies.Plan policies = ElbClassicCfnPolicies.prepare(props, listeners);
        String explicitName = ctx.resolveOptional(props, "LoadBalancerName");
        String name = ctx.stablePhysicalName(explicitName, resource.getLogicalId(), 32, false);
        String scheme = ctx.resolveOrDefault(props, "Scheme", "internet-facing");
        ClassicLoadBalancer prior = ctx.isUpdate() && service.hasLoadBalancer(ctx.region(), ctx.priorPhysicalId())
                ? service.requireLoadBalancer(ctx.region(), ctx.priorPhysicalId()) : null;
        if (prior != null && replacementRequired(prior, props, scheme, ctx)
                && name.equals(ctx.priorPhysicalId())) {
            if (explicitName != null) {
                throw new AwsException("ValidationError",
                        "A custom-named Classic load balancer requires a new name for replacement.", 400);
            }
            name = ctx.generatePhysicalName(resource.getLogicalId(), 32, false);
        }

        Map<String, String> before = Map.copyOf(resource.getAttributes());
        boolean created = prior == null || !name.equals(ctx.priorPhysicalId());
        String physicalName = name;
        service.holdNodes(ctx.region(), physicalName);
        try {
            if (created) {
                ctx.requireCreate(resource, properties, prior != null);
                ClassicLoadBalancer loadBalancer = service.createLoadBalancer(ctx.region(), physicalName, listeners,
                        ctx.resolveStringList(props, "AvailabilityZones"), ctx.resolveStringList(props, "Subnets"),
                        ctx.resolveStringList(props, "SecurityGroups"), scheme, ctx.resolveTags(props, "Tags"));
                resource.setPhysicalId(loadBalancer.getLoadBalancerName());
            } else {
                Predicate<String> left = property -> ctx.leaves(TYPE, properties, property);
                requireNetwork(resource, prior, props, left, ctx);
                requireEntries(resource, prior, props, listeners, left, ctx);
                ObjectNode snapshot = snapshot(prior, ctx.region(),
                        resource.getAttributes().get(ElbClassicCfnPolicies.MANAGED));
                CfnRollback.noteTagsAlone(snapshot, resource, ctx);
                resource.getAttributes().put(SNAPSHOT, snapshot.toString());
            }
            CfnRollback.guarded(resource, ctx, created,
                    () -> service.deleteLoadBalancer(ctx.region(), physicalName),
                    () -> restore(resource),
                    () -> {
                        apply(physicalName, props, listeners, ctx, created,
                                property -> !created && ctx.leaves(TYPE, properties, property));
                        if (!created) {
                            MovedTags.move(resource, props, ctx, physicalName, this::tagCalls);
                        }
                        if (created || !ctx.leaves(TYPE, properties, "Listeners", "Policies")) {
                            ElbClassicCfnPolicies.apply(service, ctx.region(), physicalName, policies, resource);
                        }
                        service.startNodes(ctx.region(), physicalName);
                        attributes(resource, service.requireLoadBalancer(ctx.region(), physicalName));
                    });
        } catch (RuntimeException failure) {
            if (created && prior != null
                    && !resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
                // Nothing of the replacement is left, and the one before it is untouched.
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            }
            throw failure;
        } finally {
            service.releaseNodes(ctx.region(), physicalName);
        }
        ReplacementCleanup.record(resource, ctx, before);
    }

    private static boolean replacementRequired(ClassicLoadBalancer prior, JsonNode props, String scheme,
                                                ProvisionContext ctx) {
        if (!Objects.equals(prior.getScheme(), scheme)) {
            return true;
        }
        for (String property : List.of("Subnets", "AvailabilityZones", "HealthCheck")) {
            boolean present = props.hasNonNull(property) && !props.path(property).isEmpty();
            boolean previouslyPresent = ctx.previouslyDeclared(property)
                    && !ctx.priorProperties().path(property).isEmpty();
            if (present != previouslyPresent) {
                return true;
            }
        }
        return false;
    }

    private static void rejectUnsupportedPolicies(JsonNode props) {
        for (String property : List.of("AppCookieStickinessPolicy", "LBCookieStickinessPolicy")) {
            if (props.hasNonNull(property) && !props.path(property).isEmpty()) {
                throw new AwsException("UnsupportedOperation",
                        "Classic load-balancer property " + property + " is not supported by Floci.", 400);
            }
        }
    }

    private static List<ClassicListener> listeners(JsonNode props) {
        JsonNode values = props.path("Listeners");
        if (!values.isArray() || values.isEmpty()) {
            throw new AwsException("ValidationError", "At least one Classic listener is required.", 400);
        }
        List<ClassicListener> result = new ArrayList<>();
        for (JsonNode value : values) {
            ClassicListener listener = new ClassicListener();
            listener.setProtocol(required(value, "Protocol"));
            listener.setLoadBalancerPort(integer(value, "LoadBalancerPort", true));
            listener.setInstancePort(integer(value, "InstancePort", true));
            listener.setInstanceProtocol(text(value, "InstanceProtocol"));
            listener.setSslCertificateId(text(value, "SSLCertificateId"));
            if (result.stream().anyMatch(existing ->
                    existing.getLoadBalancerPort().equals(listener.getLoadBalancerPort()))) {
                throw new AwsException("ValidationError", "Only one Classic listener is allowed per port.", 400);
            }
            result.add(listener);
        }
        return result;
    }

    /** Each setting has an action of its own, so one that the update leaves ({@code left}) is not written. */
    private void apply(String name, JsonNode props, List<ClassicListener> listeners,
                       ProvisionContext ctx, boolean created, Predicate<String> left) {
        String region = ctx.region();
        Set<String> dropped = ctx.droppedProperties(props);
        if (!created) {
            if (!left.test("Listeners")) {
                reconcileListeners(region, name, listeners);
            }
            if (props.hasNonNull("Subnets") && !left.test("Subnets")) {
                List<String> wanted = ctx.resolveStringList(props, "Subnets");
                List<String> current = List.copyOf(service.requireLoadBalancer(region, name).getSubnets());
                List<String> added = difference(wanted, current);
                List<String> removed = difference(current, wanted);
                if (!added.isEmpty()) {
                    service.attachToSubnets(region, name, added);
                }
                if (!removed.isEmpty()) {
                    service.detachFromSubnets(region, name, removed);
                }
            } else if (props.hasNonNull("AvailabilityZones") && !left.test("AvailabilityZones")) {
                List<String> wanted = ctx.resolveStringList(props, "AvailabilityZones");
                List<String> current = List.copyOf(service.requireLoadBalancer(region, name).getAvailabilityZones());
                List<String> added = difference(wanted, current);
                List<String> removed = difference(current, wanted);
                if (!added.isEmpty()) {
                    service.enableAvailabilityZones(region, name, added);
                }
                if (!removed.isEmpty()) {
                    service.disableAvailabilityZones(region, name, removed);
                }
            }
            if (props.hasNonNull("SecurityGroups") && !left.test("SecurityGroups")) {
                service.applySecurityGroups(region, name, ctx.resolveStringList(props, "SecurityGroups"));
            } else if (dropped.contains("SecurityGroups")) {
                throw new AwsException("UnsupportedOperation",
                        "Removing Classic SecurityGroups from an existing template is not supported by Floci.", 400);
            }
        }
        if (props.hasNonNull("HealthCheck") && !left.test("HealthCheck")) {
            JsonNode value = props.path("HealthCheck");
            ClassicHealthCheck health = new ClassicHealthCheck();
            health.setTarget(required(value, "Target"));
            health.setInterval(integer(value, "Interval", true));
            health.setTimeout(integer(value, "Timeout", true));
            health.setHealthyThreshold(integer(value, "HealthyThreshold", true));
            health.setUnhealthyThreshold(integer(value, "UnhealthyThreshold", true));
            service.configureHealthCheck(region, name, health);
        }
        JsonNode logging = props.path("AccessLoggingPolicy");
        JsonNode draining = props.path("ConnectionDrainingPolicy");
        JsonNode connections = props.path("ConnectionSettings");
        ClassicLoadBalancerAttributes defaults = new ClassicLoadBalancerAttributes();
        if (!ATTRIBUTES.stream().allMatch(left)) {
            service.modifyLoadBalancerAttributes(region, name, new ElbClassicService.AttributeUpdate(
                    bool(props, "CrossZone", dropped.contains("CrossZone") ? false : null),
                    bool(logging, "Enabled", dropped.contains("AccessLoggingPolicy") ? false : null),
                    text(logging, "S3BucketName"), text(logging, "S3BucketPrefix"),
                    integer(logging, "EmitInterval", false),
                    bool(draining, "Enabled", dropped.contains("ConnectionDrainingPolicy") ? false : null),
                    draining.hasNonNull("Timeout") ? integer(draining, "Timeout", true)
                            : dropped.contains("ConnectionDrainingPolicy") ? defaults.getConnectionDrainingTimeout()
                            : null,
                    connections.hasNonNull("IdleTimeout") ? integer(connections, "IdleTimeout", true)
                            : dropped.contains("ConnectionSettings") ? defaults.getIdleTimeout() : null,
                    Map.of()));
        }
        if (writesInstances(props, left, ctx)) {
            List<String> wanted = ctx.resolveStringList(props, "Instances");
            List<String> current = List.copyOf(service.requireLoadBalancer(region, name).getInstanceIds());
            List<String> added = difference(wanted, current);
            List<String> removed = difference(current, wanted);
            if (!added.isEmpty()) {
                service.registerInstances(region, name, added);
            }
            if (!removed.isEmpty()) {
                service.deregisterInstances(region, name, removed);
            }
        }
    }

    private MovedTags.Calls tagCalls(String name, String region) {
        return new MovedTags.Calls(() -> service.requireLoadBalancer(region, name).getTags(),
                keys -> service.removeTags(region, List.of(name), keys),
                tags -> service.addTags(region, List.of(name), tags));
    }

    private void reconcileListeners(String region, String name, List<ClassicListener> wanted) {
        List<ClassicListener> current = List.copyOf(service.requireLoadBalancer(region, name).getListeners());
        List<Integer> removed = others(current, wanted).stream().map(ClassicListener::getLoadBalancerPort).toList();
        List<ClassicListener> added = others(wanted, current);
        if (!removed.isEmpty()) {
            service.deleteLoadBalancerListeners(region, name, removed);
        }
        if (!added.isEmpty()) {
            service.createLoadBalancerListeners(region, name, added);
        }
    }

    /** Requires the requests that give the load balancer other subnets and security groups, before it is changed. */
    private static void requireNetwork(StackResource resource, ClassicLoadBalancer prior, JsonNode props,
                                       Predicate<String> left, ProvisionContext ctx) {
        String name = prior.getLoadBalancerName();
        if (props.hasNonNull("Subnets") && !left.test("Subnets")) {
            List<String> wanted = ctx.resolveStringList(props, "Subnets");
            List<String> added = difference(wanted, prior.getSubnets());
            if (!added.isEmpty()) {
                ctx.requireUpdateCall(resource, ATTACH_SUBNETS, request(name, "Subnets", added));
            }
            List<String> removed = difference(prior.getSubnets(), wanted);
            if (!removed.isEmpty()) {
                ctx.undoneBy(resource, ATTACH_SUBNETS, request(name, "Subnets", removed));
            }
        }
        if (props.hasNonNull("SecurityGroups") && !left.test("SecurityGroups")) {
            List<String> wanted = ctx.resolveStringList(props, "SecurityGroups");
            if (!Set.copyOf(wanted).equals(Set.copyOf(prior.getSecurityGroups()))) {
                ctx.requireUpdateCall(resource, APPLY_GROUPS, request(name, "SecurityGroups", wanted));
                ctx.undoneBy(resource, APPLY_GROUPS, request(name, "SecurityGroups", prior.getSecurityGroups()));
            }
        }
    }

    /** Requires the requests that give the load balancer the instances, zones and listeners it lacks or take others. */
    private static void requireEntries(StackResource resource, ClassicLoadBalancer prior, JsonNode props,
                                       List<ClassicListener> listeners, Predicate<String> left,
                                       ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode().put("LoadBalancerName", prior.getLoadBalancerName());
        if (writesInstances(props, left, ctx)) {
            ctx.requireMoves(resource, prior.getInstanceIds(), ctx.resolveStringList(props, "Instances"),
                    "elasticloadbalancing:RegisterInstancesWithLoadBalancer",
                    "elasticloadbalancing:DeregisterInstancesFromLoadBalancer", request);
        }
        if (props.hasNonNull("AvailabilityZones") && !left.test("AvailabilityZones")) {
            ctx.requireMoves(resource, prior.getAvailabilityZones(),
                    ctx.resolveStringList(props, "AvailabilityZones"),
                    "elasticloadbalancing:EnableAvailabilityZonesForLoadBalancer",
                    "elasticloadbalancing:DisableAvailabilityZonesForLoadBalancer", request);
        }
        if (!left.test("Listeners")) {
            List<ClassicListener> added = others(listeners, prior.getListeners());
            if (!added.isEmpty()) {
                ctx.requireMove(resource, CREATE_LISTENERS, DELETE_LISTENERS, listening(request, added));
            }
            List<ClassicListener> removed = others(prior.getListeners(), listeners);
            if (!removed.isEmpty()) {
                ctx.requireMove(resource, DELETE_LISTENERS, CREATE_LISTENERS, listening(request, removed));
            }
        }
    }

    /** {@code request} with {@code listeners}, those alone that it makes: one that stays is not decided on again. */
    private static ObjectNode listening(ObjectNode request, List<ClassicListener> listeners) {
        ObjectNode listening = request.deepCopy();
        ArrayNode entries = listening.putArray("Listeners");
        for (ClassicListener listener : listeners) {
            ObjectNode entry = entries.addObject().put("Protocol", listener.getProtocol())
                    .put("LoadBalancerPort", listener.getLoadBalancerPort())
                    .put("InstanceProtocol", listener.getInstanceProtocol())
                    .put("InstancePort", listener.getInstancePort());
            if (listener.getSslCertificateId() != null) {
                entry.put("SSLCertificateId", listener.getSslCertificateId());
            }
        }
        return listening;
    }

    /** The {@code listeners} that none of {@code known} is the same as. */
    private static List<ClassicListener> others(List<ClassicListener> listeners, List<ClassicListener> known) {
        return listeners.stream().filter(value -> known.stream()
                .noneMatch(old -> MAPPER.valueToTree(value).equals(MAPPER.valueToTree(old)))).toList();
    }

    /** Not those of a load balancer whose template never had any: an Auto Scaling group may have registered them. */
    private static boolean writesInstances(JsonNode props, Predicate<String> left, ProvisionContext ctx) {
        return !left.test("Instances")
                && (props.hasNonNull("Instances") || ctx.droppedProperties(props).contains("Instances"));
    }

    private static ObjectNode request(String name, String member, List<String> values) {
        return MAPPER.createObjectNode().put("LoadBalancerName", name).set(member, MAPPER.valueToTree(values));
    }

    private static List<String> difference(List<String> first, List<String> second) {
        return first.stream().filter(value -> !second.contains(value)).toList();
    }

    private static ObjectNode snapshot(ClassicLoadBalancer value, String region, String managedPolicies) {
        ObjectNode result = MAPPER.createObjectNode().put("region", region).put("name", value.getLoadBalancerName());
        result.put("managedPolicies", managedPolicies);
        ObjectNode configuration = result.putObject("configuration");
        configuration.set("listeners", MAPPER.valueToTree(value.getListeners()));
        configuration.set("subnets", MAPPER.valueToTree(value.getSubnets()));
        configuration.set("availabilityZones", MAPPER.valueToTree(value.getAvailabilityZones()));
        configuration.set("securityGroups", MAPPER.valueToTree(value.getSecurityGroups()));
        configuration.set("instanceIds", MAPPER.valueToTree(value.getInstanceIds()));
        configuration.set("healthCheck", MAPPER.valueToTree(value.getHealthCheck()));
        configuration.set("attributes", MAPPER.valueToTree(value.getAttributes()));
        configuration.set("tags", MAPPER.valueToTree(value.getTags()));
        configuration.set("policies", MAPPER.valueToTree(value.getPolicies()));
        configuration.set("listenerPolicies", MAPPER.valueToTree(value.getListenerPolicies()));
        return result;
    }

    private boolean restore(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return true;
        }
        if (!CfnRollback.takeTagsAlone(snapshot)) {
            service.restoreLoadBalancerConfiguration(snapshot.path("region").asString(),
                    snapshot.path("name").asString(),
                    MAPPER.convertValue(snapshot.path("configuration"), ClassicLoadBalancer.class));
        }
        MovedTags.restore(resource, this::tagCalls);
        attributes(resource, service.requireLoadBalancer(snapshot.path("region").asString(), snapshot.path("name").asString()));
        if (snapshot.hasNonNull("managedPolicies")) {
            resource.getAttributes().put(ElbClassicCfnPolicies.MANAGED, snapshot.path("managedPolicies").asString());
        } else {
            resource.getAttributes().remove(ElbClassicCfnPolicies.MANAGED);
        }
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    private static void attributes(StackResource resource, ClassicLoadBalancer value) {
        resource.getAttributes().put("DNSName", value.getDnsName());
        resource.getAttributes().put("CanonicalHostedZoneName", value.getCanonicalHostedZoneName());
        resource.getAttributes().put("CanonicalHostedZoneNameID", value.getCanonicalHostedZoneNameId());
        Map<String, String> sourceGroup = new LinkedHashMap<>();
        if (value.getSourceSecurityGroupName() != null) {
            sourceGroup.put("GroupName", value.getSourceSecurityGroupName());
            sourceGroup.put("OwnerAlias", value.getSourceSecurityGroupOwnerAlias());
            resource.getAttributes().put("SourceSecurityGroup.GroupName", value.getSourceSecurityGroupName());
            resource.getAttributes().put("SourceSecurityGroup.OwnerAlias", value.getSourceSecurityGroupOwnerAlias());
        }
        resource.getAttributes().put("SourceSecurityGroup", MAPPER.valueToTree(sourceGroup).toString());
        recordUses(resource, USED_SUBNET, value.getSubnets());
        recordUses(resource, USED_GROUP, value.getSecurityGroups());
    }

    private static void recordUses(StackResource resource, String prefix, List<String> values) {
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(prefix));
        for (int index = 0; index < values.size(); index++) {
            resource.getAttributes().put(prefix + index, values.get(index));
        }
    }

    private static String text(JsonNode props, String key) {
        return props.hasNonNull(key) ? props.path(key).asString() : null;
    }

    private static String required(JsonNode props, String key) {
        String value = text(props, key);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", key + " is required.", 400);
        }
        return value;
    }

    private static Integer integer(JsonNode props, String key, boolean required) {
        String value = required ? required(props, key) : text(props, key);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException failure) {
            throw new AwsException("ValidationError", key + " must be an integer.", 400);
        }
    }

    private static Boolean bool(JsonNode props, String key, Boolean absent) {
        String value = text(props, key);
        if (value == null) {
            return absent;
        }
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw new AwsException("ValidationError", key + " must be a boolean.", 400);
        }
        return Boolean.valueOf(value);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId != null && !physicalId.isBlank()) {
            service.deleteLoadBalancer(region, physicalId);
        }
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
        if ("UPDATE_COMPLETE".equals(resource.getStatus())) {
            resource.getAttributes().remove(SNAPSHOT);
        }
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT, before -> {
            String region = CfnRollback.snapshotText(before, "region");
            return before.set("configuration", snapshot(service.requireLoadBalancer(region,
                    CfnRollback.snapshotText(before, "name")), region, null).path("configuration"));
        });
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete) || restore(resource);
    }

    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus()) && resource.getAttributes().containsKey(SNAPSHOT);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        String snapshot = attempted.getAttributes().get(SNAPSHOT);
        if (snapshot != null) {
            previous.getAttributes().put(SNAPSHOT, snapshot);
        }
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }
}
