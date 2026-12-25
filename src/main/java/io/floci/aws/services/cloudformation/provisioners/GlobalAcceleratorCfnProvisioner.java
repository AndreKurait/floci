package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.globalaccelerator.GlobalAcceleratorService;
import io.floci.aws.services.globalaccelerator.model.Accelerator;
import io.floci.aws.services.globalaccelerator.model.AcceleratorAttributes;
import io.floci.aws.services.globalaccelerator.model.EndpointGroup;
import io.floci.aws.services.globalaccelerator.model.IpSet;
import io.floci.aws.services.globalaccelerator.model.Listener;
import io.floci.aws.services.globalaccelerator.model.PortOverride;
import io.floci.aws.services.globalaccelerator.model.PortRange;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Provisions Global Accelerator's accelerators, listeners and endpoint groups. {@code Ref} is the ARN of each. */
@ApplicationScoped
public class GlobalAcceleratorCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String ACCELERATOR = "AWS::GlobalAccelerator::Accelerator";
    private static final String LISTENER = "AWS::GlobalAccelerator::Listener";
    private static final String GROUP = "AWS::GlobalAccelerator::EndpointGroup";

    /** The {@code HealthCheckPort} of an endpoint group that takes its listener's. */
    private static final int LISTENER_PORT = -1;

    private final GlobalAcceleratorService accelerators;

    @Inject
    public GlobalAcceleratorCfnProvisioner(GlobalAcceleratorService accelerators) {
        this.accelerators = accelerators;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ACCELERATOR, LISTENER, GROUP);
    }

    @Override
    public Map<String, Set<String>> listAttributes() {
        return Map.of(ACCELERATOR, Set.of("Ipv4Addresses", "Ipv6Addresses"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        PropertyChanges changes = ctx.changes(type, props);
        boolean creates = !ctx.isUpdate() || stub || changes.requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ACCELERATOR.equals(type) ? ctx.resolveTags(props, "Tags") : Map.of();
        switch (r.getResourceType()) {
            case ACCELERATOR -> accelerator(r, values, tags, creates, creates
                    || EksCfnProvisioner.changed(changes, "IpAddresses", ctx), left(r, props, creates, ctx), ctx);
            case LISTENER -> listener(r, values, creates, ctx);
            case GROUP -> endpointGroup(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    /** With {@code readdresses} it takes the template's addresses, of which Global Accelerator may add the second. */
    private void accelerator(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             boolean readdresses, Predicate<String> left, ProvisionContext ctx) {
        String name = text(values, "Name");
        String addressType = text(values, "IpAddressType");
        List<String> addresses = readdresses ? texts(values, "IpAddresses") : null;
        boolean enabled = Objects.requireNonNullElse(flag(values, "Enabled"), true);
        boolean flowLogs = Objects.requireNonNullElse(flag(values, "FlowLogsEnabled"), false);
        String bucket = text(values, "FlowLogsS3Bucket");
        String prefix = text(values, "FlowLogsS3Prefix");
        if (creates) {
            r.setPhysicalId(accelerators.createAccelerator(name, addressType, addresses, enabled, tags)
                    .getAcceleratorArn());
            accelerators.updateAcceleratorAttributes(r.getPhysicalId(), flowLogs, bucket, prefix);
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (!Stream.of("Enabled", "IpAddresses", "IpAddressType", "Name").allMatch(left)) {
                    accelerators.updateAccelerator(r.getPhysicalId(), name, addressType, addresses, enabled);
                }
                if (!Stream.of("FlowLogsEnabled", "FlowLogsS3Bucket", "FlowLogsS3Prefix").allMatch(left)) {
                    accelerators.updateAcceleratorAttributes(r.getPhysicalId(), flowLogs, bucket, prefix);
                }
            });
        }
        Accelerator made = accelerators.describeAccelerator(r.getPhysicalId());
        r.getAttributes().put("AcceleratorArn", r.getPhysicalId());
        r.getAttributes().put("DnsName", made.getDnsName());
        r.getAttributes().put("DualStackDnsName", Objects.requireNonNullElse(made.getDualStackDnsName(), ""));
        r.getAttributes().put("Ipv4Addresses", addresses(made, "IPv4"));
        r.getAttributes().put("Ipv6Addresses", addresses(made, "IPv6"));
    }

    private static String addresses(Accelerator accelerator, String family) {
        return String.join(",", accelerator.getIpSets().stream()
                .filter(set -> family.equalsIgnoreCase(set.getIpFamily()))
                .map(IpSet::getIpAddresses).flatMap(List::stream).toList());
    }

    private void listener(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        List<PortRange> ports = MAPPER.convertValue(values.get("PortRanges"), new TypeReference<>() { });
        String protocol = text(values, "Protocol");
        String affinity = Objects.requireNonNullElse(text(values, "ClientAffinity"), "NONE");
        if (creates) {
            r.setPhysicalId(accelerators.createListener(text(values, "AcceleratorArn"), ports, protocol, affinity)
                    .getListenerArn());
        } else {
            change(r, null, Map.of(), ctx,
                    () -> accelerators.updateListener(r.getPhysicalId(), ports, protocol, affinity));
        }
        r.getAttributes().put("ListenerArn", r.getPhysicalId());
    }

    /** One without a value of its own has the documented default, also after an update that drops it. */
    private void endpointGroup(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String listener = text(values, "ListenerArn");
        String region = text(values, "EndpointGroupRegion");
        EndpointGroup group = new EndpointGroup();
        group.setTrafficDialPercentage(values.hasNonNull("TrafficDialPercentage")
                ? (float) values.get("TrafficDialPercentage").asDouble() : 100f);
        int port = Objects.requireNonNullElse(number(values, "HealthCheckPort"), LISTENER_PORT);
        group.setHealthCheckPort(port == LISTENER_PORT
                ? accelerators.describeListener(listener).getPortRanges().getFirst().getFromPort() : port);
        group.setHealthCheckProtocol(Objects.requireNonNullElse(text(values, "HealthCheckProtocol"), "TCP"));
        group.setHealthCheckPath(Objects.requireNonNullElse(text(values, "HealthCheckPath"), "/"));
        group.setHealthCheckIntervalSeconds(
                Objects.requireNonNullElse(number(values, "HealthCheckIntervalSeconds"), 30));
        group.setThresholdCount(Objects.requireNonNullElse(number(values, "ThresholdCount"), 3));
        group.setPortOverrides(values.hasNonNull("PortOverrides")
                ? MAPPER.convertValue(values.get("PortOverrides"), new TypeReference<List<PortOverride>>() { })
                : List.of());
        JsonNode endpoints = values.hasNonNull("EndpointConfigurations") ? values.get("EndpointConfigurations")
                : MAPPER.createArrayNode();
        if (creates) {
            create(GROUP, listener + " in " + region, "EndpointGroupAlreadyExistsException",
                    () -> r.setPhysicalId(accelerators.createEndpointGroup(listener, region, endpoints,
                            group.getTrafficDialPercentage(), group.getHealthCheckPort(),
                            group.getHealthCheckProtocol(), group.getHealthCheckPath(),
                            group.getHealthCheckIntervalSeconds(), group.getThresholdCount(),
                            group.getPortOverrides()).getEndpointGroupArn()));
        } else {
            change(r, null, Map.of(), ctx, () -> write(r.getPhysicalId(), group, endpoints));
        }
        r.getAttributes().put("EndpointGroupArn", r.getPhysicalId());
    }

    private void write(String arn, EndpointGroup group, JsonNode endpoints) {
        accelerators.updateEndpointGroup(arn, endpoints, group.getTrafficDialPercentage(),
                group.getHealthCheckPort(), group.getHealthCheckProtocol(), group.getHealthCheckPath(),
                group.getHealthCheckIntervalSeconds(), group.getThresholdCount(), group.getPortOverrides());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case ACCELERATOR -> deleteDisabled(physicalId);
                case LISTENER -> accelerators.deleteListener(physicalId);
                default -> accelerators.deleteEndpointGroup(physicalId);
            }
        }, "AcceleratorNotFoundException", "ListenerNotFoundException", "EndpointGroupNotFoundException");
    }

    /** An accelerator has to be disabled to be deleted; one that stays, for a listener it has, stays enabled. */
    private void deleteDisabled(String arn) {
        boolean enabled = Boolean.TRUE.equals(accelerators.describeAccelerator(arn).getEnabled());
        accelerators.updateAccelerator(arn, null, null, null, false);
        try {
            accelerators.deleteAccelerator(arn);
        } catch (AwsException refused) {
            accelerators.updateAccelerator(arn, null, null, null, enabled);
            throw refused;
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case ACCELERATOR -> Map.of("accelerator", accelerators.describeAccelerator(physicalId),
                    "attributes", accelerators.describeAcceleratorAttributes(physicalId));
            case LISTENER -> accelerators.describeListener(physicalId);
            default -> accelerators.describeEndpointGroup(physicalId);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case ACCELERATOR -> accelerators.restoreAccelerator(
                    MAPPER.convertValue(held.get("accelerator"), Accelerator.class),
                    MAPPER.convertValue(held.get("attributes"), AcceleratorAttributes.class));
            case LISTENER -> {
                Listener listener = MAPPER.convertValue(held, Listener.class);
                accelerators.updateListener(physicalId, listener.getPortRanges(), listener.getProtocol(),
                        listener.getClientAffinity());
            }
            default -> write(physicalId, MAPPER.convertValue(held, EndpointGroup.class),
                    held.get("EndpointDescriptions"));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return accelerators.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        accelerators.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        accelerators.untagResource(arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
