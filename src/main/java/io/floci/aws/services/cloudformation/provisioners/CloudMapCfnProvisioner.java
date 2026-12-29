package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudmap.model.Namespace;
import io.floci.aws.services.cloudmap.model.Operation;
import io.floci.aws.services.cloudmap.model.Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CloudFormation provisioning for the three Cloud Map namespace types
 * ({@code AWS::ServiceDiscovery::PrivateDnsNamespace}, {@code PublicDnsNamespace} and
 * {@code HttpNamespace}) and {@code AWS::ServiceDiscovery::Service}. {@code Ref} returns the id;
 * {@code Fn::GetAtt} exposes {@code Id} and {@code Arn}, plus {@code HostedZoneId} on a DNS
 * namespace and {@code Name} on a service.
 * Description, DnsConfig, HealthCheckConfig, ServiceAttributes, Tags and a DNS namespace's SOA TTL
 * update in place, keeping the prior values to put back when a later resource fails the update; a
 * createOnly change replaces the resource, and the
 * dispatcher records it through {@link ReplacementCleanup}. A service's ServiceAttributes, when the
 * template declares them, are the whole set: a key the template no longer lists is deleted. A template
 * that does not declare them leaves the service's attributes alone. A {@code Ref} to a Number parameter
 * resolves to text, so the numeric DnsConfig and health check fields are coerced back to JSON numbers.
 */
@ApplicationScoped
public class CloudMapCfnProvisioner implements CfnResourceProvisioner {

    private static final String PRIVATE_DNS_NAMESPACE = "AWS::ServiceDiscovery::PrivateDnsNamespace";
    private static final String PUBLIC_DNS_NAMESPACE = "AWS::ServiceDiscovery::PublicDnsNamespace";
    private static final String HTTP_NAMESPACE = "AWS::ServiceDiscovery::HttpNamespace";
    private static final String SERVICE = "AWS::ServiceDiscovery::Service";
    private static final String CREATE_ONLY_ATTR = "__FlociCreateOnly";
    private static final String CREATE_ONLY_PRIOR_ATTR = "__FlociCreateOnlyPrior";
    private static final String DELETE_ATTRIBUTES = "servicediscovery:DeleteServiceAttributes";
    private static final String SNAPSHOT_ATTR = "__FlociCloudMapUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudMapService cloudMapService;

    @Inject
    public CloudMapCfnProvisioner(CloudMapService cloudMapService) {
        this.cloudMapService = cloudMapService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PRIVATE_DNS_NAMESPACE, PUBLIC_DNS_NAMESPACE, HTTP_NAMESPACE, SERVICE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        switch (r.getResourceType()) {
            case PRIVATE_DNS_NAMESPACE, PUBLIC_DNS_NAMESPACE, HTTP_NAMESPACE -> provisionNamespace(r, props, ctx);
            case SERVICE -> provisionService(r, props, ctx);
        }
        if (ctx.isUpdate() && !ctx.priorPhysicalId().equals(r.getPhysicalId())) {
            r.getAttributes().put(CREATE_ONLY_PRIOR_ATTR, attributesBefore.getOrDefault(CREATE_ONLY_ATTR, ""));
        }
    }

    private void provisionNamespace(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        String vpc = ctx.resolveOptional(props, "Vpc");
        String description = ctx.resolveOptional(props, "Description");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String createOnly = Arrays.asList(name, vpc).toString();
        boolean dns = !HTTP_NAMESPACE.equals(r.getResourceType());
        Integer soaTtl = dns ? soaTtl(resolveJson(props, "Properties", ctx)) : null;

        if (ctx.isUpdate() && createOnly.equals(r.getAttributes().get(CREATE_ONLY_ATTR))) {
            Namespace current = cloudMapService.getNamespace(ctx.priorPhysicalId(), ctx.region());
            boolean tagsAlone = ctx.changesTagsAlone(r);
            // The zone's own record is put back only after an update that writes it.
            Long zoneSoaTtl = soaTtl == null || tagsAlone ? null
                    : cloudMapService.zoneSoaTtl(ctx.priorPhysicalId(), ctx.region()).orElse(null);
            if (!tagsAlone) {
                snapshot(r, current.getDescription(), null, null, dns ? current.getSoaTtl() : null, zoneSoaTtl, null,
                        ctx.region());
                cloudMapService.updateNamespace(ctx.priorPhysicalId(), description, soaTtl, ctx.region());
            }
            MovedTags.move(r, props, ctx, r.getAttributes().get("Arn"), this::tagCalls);
            return;
        }

        ctx.requireCreate(r, props, true);
        Operation op = switch (r.getResourceType()) {
            case HTTP_NAMESPACE -> cloudMapService.createHttpNamespace(name, null, description, tags, ctx.region());
            case PUBLIC_DNS_NAMESPACE ->
                    cloudMapService.createPublicDnsNamespace(name, null, description, tags, ctx.region(), soaTtl);
            default -> cloudMapService.createPrivateDnsNamespace(name, vpc, null, description, tags, ctx.region(),
                    soaTtl);
        };
        Namespace ns = cloudMapService.getNamespace(op.getTargets().get("NAMESPACE"), ctx.region());
        r.setPhysicalId(ns.getId());
        r.getAttributes().put("Id", ns.getId());
        r.getAttributes().put("Arn", ns.getArn());
        if (ns.getHostedZoneId() != null) {
            r.getAttributes().put("HostedZoneId", ns.getHostedZoneId());
        }
        r.getAttributes().put(CREATE_ONLY_ATTR, createOnly);
    }

    private void provisionService(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode dnsConfig = resolveJson(props, "DnsConfig", ctx);
        for (JsonNode record : dnsConfig.path("DnsRecords")) {
            toNumber(record, "TTL");
        }
        JsonNode healthCheckConfig = resolveJson(props, "HealthCheckConfig", ctx);
        toNumber(healthCheckConfig, "FailureThreshold");
        JsonNode customConfig = resolveJson(props, "HealthCheckCustomConfig", ctx);
        toNumber(customConfig, "FailureThreshold");

        String namespaceId = ctx.resolveOptional(props, "NamespaceId");
        if (namespaceId == null) {
            namespaceId = dnsConfig.path("NamespaceId").stringValue(null);
        }
        String name = ctx.resolveOptional(props, "Name");
        String type = ctx.resolveOptional(props, "Type");
        String description = ctx.resolveOptional(props, "Description");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Map<String, String> attributes = serviceAttributes(props, ctx);
        String createOnly = Arrays.asList(name, namespaceId, type, json(customConfig)).toString();

        if (ctx.isUpdate() && createOnly.equals(r.getAttributes().get(CREATE_ONLY_ATTR))) {
            Service current = cloudMapService.getService(ctx.priorPhysicalId(), ctx.region());
            boolean writesAttributes = attributes != null && !ctx.leaves(SERVICE, props, "ServiceAttributes");
            if (writesAttributes) {
                requireDeletes(r, current, attributes, ctx);
            }
            // The attributes and the tags have actions of their own, so each is written only where it changes, by the
            // rollback of the update too.
            if (!ctx.leavesAllBut(SERVICE, props, "ServiceAttributes", "Tags")) {
                snapshot(r, current.getDescription(), current.getDnsConfig(), current.getHealthCheckConfig(), null,
                        null, writesAttributes ? current.getAttributes() : null, ctx.region());
                cloudMapService.updateService(ctx.priorPhysicalId(), description, json(dnsConfig),
                        json(healthCheckConfig), ctx.region());
            } else if (writesAttributes) {
                snapshotAttributes(r, current.getAttributes(), ctx.region());
            }
            if (writesAttributes) {
                replaceAttributes(current, attributes);
            }
            MovedTags.move(r, props, ctx, r.getAttributes().get("Arn"), this::tagCalls);
            return;
        }

        String serviceName = name == null || name.isBlank()
                ? ctx.requireNamed(generatedName(r.getLogicalId())) : name;
        ctx.requireCreate(r, props, true);
        Service service = cloudMapService.createService(serviceName, namespaceId, null, description,
                json(dnsConfig), json(healthCheckConfig), json(customConfig), type, tags, ctx.region());
        if (attributes != null && !attributes.isEmpty()) {
            try {
                cloudMapService.updateServiceAttributes(service.getId(), attributes, ctx.region());
            } catch (RuntimeException e) {
                CfnRollback.removeCreated(r, ctx, service.getId(), e,
                        () -> cloudMapService.deleteService(service.getId(), ctx.region()));
                throw e;
            }
        }
        r.setPhysicalId(service.getId());
        r.getAttributes().put("Id", service.getId());
        r.getAttributes().put("Arn", service.getArn());
        r.getAttributes().put("Name", service.getName());
        r.getAttributes().put(CREATE_ONLY_ATTR, createOnly);
    }

    /** The SOA time to live of the {@code Properties} a DNS namespace names, or null when it names none. */
    private static Integer soaTtl(JsonNode properties) {
        JsonNode ttl = properties.path("DnsProperties").path("SOA").path("TTL");
        if (ttl.isMissingNode() || ttl.isNull()) {
            return null;
        }
        try {
            return Integer.valueOf(JsonNodes.asText(ttl, "").trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "Value of property Properties.DnsProperties.SOA.TTL must be an integer.", 400);
        }
    }

    /** Keeps what an in-place update overwrites, for {@link #rollbackUpdate} to put back. */
    private static void snapshot(StackResource r, String description, String dnsConfig,
                                 String healthCheckConfig, Long soaTtl, Long zoneSoaTtl,
                                 Map<String, String> attributes, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("Region", region);
        snapshot.put("Description", description);
        snapshot.put("SoaTtl", soaTtl);
        snapshot.put("ZoneSoaTtl", zoneSoaTtl);
        snapshot.put("DnsConfig", dnsConfig);
        snapshot.put("HealthCheckConfig", healthCheckConfig);
        if (attributes != null) {
            snapshot.set("Attributes", MAPPER.valueToTree(attributes));
        }
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
    }

    /** As above, for an update that writes the attributes of a service alone: its rollback leaves the settings. */
    private static void snapshotAttributes(StackResource r, Map<String, String> attributes, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("Region", region);
        snapshot.set("Attributes", MAPPER.valueToTree(attributes));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
    }

    /** The ServiceAttributes the template declares, or null when it declares none. */
    private static Map<String, String> serviceAttributes(JsonNode props, ProvisionContext ctx) {
        JsonNode declared = resolveJson(props, "ServiceAttributes", ctx);
        if (!declared.isObject()) {
            return null;
        }
        Map<String, String> attributes = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : declared.properties()) {
            attributes.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
        }
        return attributes;
    }

    /** Requires what deleting an attribute needs, for the update and for the rollback that takes back a new one. */
    private static void requireDeletes(StackResource r, Service service, Map<String, String> desired,
                                       ProvisionContext ctx) {
        List<String> stale = missing(service.getAttributes(), desired);
        if (!stale.isEmpty()) {
            ctx.requireUpdateCall(r, DELETE_ATTRIBUTES, deleting(service.getId(), stale));
        }
        List<String> added = missing(desired, service.getAttributes());
        if (!added.isEmpty()) {
            ctx.undoneBy(r, DELETE_ATTRIBUTES, deleting(service.getId(), added));
        }
    }

    private static ObjectNode deleting(String serviceId, List<String> keys) {
        return MAPPER.createObjectNode().put("ServiceId", serviceId).set("Attributes", MAPPER.valueToTree(keys));
    }

    /** The keys of {@code attributes} that {@code others} has not. */
    private static List<String> missing(Map<String, String> attributes, Map<String, String> others) {
        return attributes.keySet().stream().filter(key -> !others.containsKey(key)).toList();
    }

    /** Leaves the service holding exactly {@code desired}: deletes the keys it lists no more, then writes the rest. */
    private void replaceAttributes(Service service, Map<String, String> desired) {
        List<String> stale = missing(service.getAttributes(), desired);
        if (!stale.isEmpty()) {
            cloudMapService.deleteServiceAttributes(service.getId(), stale, service.getRegion());
        }
        if (!desired.isEmpty()) {
            cloudMapService.updateServiceAttributes(service.getId(), desired, service.getRegion());
        }
    }

    /** Resolves an object property to a fresh node, safe to mutate, or a MissingNode when absent. */
    private static JsonNode resolveJson(JsonNode props, String name, ProvisionContext ctx) {
        return props == null ? MissingNode.getInstance() : ctx.engine().resolveNode(props.path(name));
    }

    private static String json(JsonNode node) {
        return node.isObject() ? node.toString() : null;
    }

    private static Long number(JsonNode value) {
        return value.isNumber() ? Long.valueOf(JsonNodes.longValue(value)) : null;
    }

    private static void toNumber(JsonNode parent, String field) {
        if (parent instanceof ObjectNode object && object.path(field).isString()) {
            String text = object.path(field).stringValue(null);
            if (text.matches("\\d+")) {
                object.put(field, new BigInteger(text));
            }
        }
    }

    /** CloudFormation names an unnamed service {@code <LogicalId>-<12 chars>}, with no stack prefix. */
    private static String generatedName(String logicalId) {
        String prefix = logicalId.length() > 50 ? logicalId.substring(0, 50) : logicalId;
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> cloudMapService.listTagsForResource(arn, region),
                keys -> cloudMapService.untagResource(arn, keys, region),
                tags -> cloudMapService.tagResource(arn, tags, region));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (SERVICE.equals(resourceType)) {
            CfnDeletes.safeDelete("Cloud Map service", physicalId,
                    () -> cloudMapService.deleteService(physicalId, region), "ServiceNotFound");
            return;
        }
        CfnDeletes.safeDelete("Cloud Map namespace", physicalId,
                () -> cloudMapService.deleteNamespace(physicalId, region), "NamespaceNotFound");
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
        resource.getAttributes().remove(CREATE_ONLY_PRIOR_ATTR);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT_ATTR) || MovedTags.recorded(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CREATE_ONLY_PRIOR_ATTR);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record, an in-place update from the snapshot taken
     * before it, and the tags from the record of their own. With none of these, the provision failed
     * before changing anything (every other in-place mutation is preceded by the snapshot, and the
     * dispatcher records a replacement once provisioning succeeds), so there is nothing to undo.
     * {@link ReplacementCleanup} leaves {@code __Floci} attributes alone, so the createOnly record of
     * the prior entity is put back here. A restore that throws leaves the snapshot for the next attempt.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean replaced = ReplacementCleanup.rollback(resource, this::delete);
        String prior = resource.getAttributes().remove(CREATE_ONLY_PRIOR_ATTR);
        if (prior != null) {
            if (prior.isEmpty()) {
                resource.getAttributes().remove(CREATE_ONLY_ATTR);
            } else {
                resource.getAttributes().put(CREATE_ONLY_ATTR, prior);
            }
        }
        String snapshot = resource.getAttributes().get(SNAPSHOT_ATTR);
        if (!replaced) {
            if (snapshot != null) {
                restore(resource, snapshot);
            }
            MovedTags.restore(resource, this::tagCalls);
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    private void restore(StackResource resource, String raw) {
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the Cloud Map update snapshot for "
                    + resource.getLogicalId(), e);
        }
        String region = snapshot.path("Region").stringValue(null);
        if (region == null || region.isBlank()) {
            region = AwsArnUtils.regionIfArn(resource.getAttributes().get("Arn"))
                    .orElseThrow(() -> new IllegalStateException("Cloud Map update snapshot names no Region for "
                            + resource.getLogicalId()));
        }
        String description = snapshot.path("Description").stringValue(null);
        if (SERVICE.equals(resource.getResourceType())) {
            if (snapshot.has("Description")) {
                cloudMapService.updateService(resource.getPhysicalId(), description,
                        snapshot.path("DnsConfig").stringValue(null),
                        snapshot.path("HealthCheckConfig").stringValue(null), region);
            }
            if (snapshot.path("Attributes").isObject()) {
                Map<String, String> attributes = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> entry : snapshot.path("Attributes").properties()) {
                    attributes.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
                }
                replaceAttributes(cloudMapService.getService(resource.getPhysicalId(), region), attributes);
            }
        } else {
            // A snapshot of an earlier Floci has no ZoneSoaTtl: its update did not write the record either.
            cloudMapService.restoreNamespace(resource.getPhysicalId(), description, number(snapshot.path("SoaTtl")),
                    number(snapshot.path("ZoneSoaTtl")), region);
        }
    }
}
