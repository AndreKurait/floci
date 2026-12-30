package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.DhcpConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EC2::DHCPOptions}, whose tags change in place, and
 * {@code AWS::EC2::VPCDHCPOptionsAssociation}, whose physical ID is the set and the VPC as
 * {@code dopt-…|vpc-…}. A VPC has one set at a time, so another set for the same VPC takes the place of the
 * first at once, and a rollback associates the first again.
 */
@ApplicationScoped
public class Ec2DhcpCfnProvisioner implements CfnSnapshotUndo {

    private static final String OPTIONS = "AWS::EC2::DHCPOptions";
    private static final String ASSOCIATION = "AWS::EC2::VPCDHCPOptionsAssociation";
    private static final String SNAPSHOT = "__FlociDhcpUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociDhcpOptionsTagKeys";
    /** What a VPC without a set of its own is associated with. */
    private static final String NO_OPTIONS = "default";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    @Inject
    public Ec2DhcpCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(OPTIONS, ASSOCIATION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        String type = r.getResourceType();
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(type).readOnly());
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean exists = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        boolean kept = exists && !ctx.changes(type, props).requiresReplacement();
        if (OPTIONS.equals(type)) {
            provisionOptions(r, given, ctx.resolveTags(props, "Tags"), ctx, kept);
        } else if (!kept) {
            associate(r, given, ctx, exists);
        }
    }

    private void provisionOptions(StackResource r, JsonNode given, Map<String, String> tags, ProvisionContext ctx,
                                  boolean kept) {
        String region = ctx.region();
        Ec2Service.validateNewResourceTags(Ec2Tags.validatedTags(tags));
        if (!kept) {
            r.setPhysicalId(ec2.createDhcpOptions(region, configurations(given)).getDhcpOptionsId());
        }
        String id = r.getPhysicalId();
        Set<String> owned = kept ? Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx) : Set.of();
        CfnRollback.guarded(r, ctx, !kept, () -> ec2.deleteDhcpOptions(region, id), () -> restoreSnapshot(r), () -> {
            Map<String, String> current = Ec2Tags.current(ec2, region, id);
            if (kept) {
                ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
                Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
                r.getAttributes().put(SNAPSHOT, snapshot.toString());
            }
            Ec2Tags.reconcileOwned(ec2, region, id, owned, tags, current);
        });
        r.getAttributes().put("DhcpOptionsId", id);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    /** The properties under the names CreateDhcpOptions has for them; which values it takes is EC2's to say. */
    private static List<DhcpConfiguration> configurations(JsonNode given) {
        List<DhcpConfiguration> configurations = new ArrayList<>();
        configure(configurations, "domain-name", given.path("DomainName"));
        configure(configurations, "domain-name-servers", given.path("DomainNameServers"));
        configure(configurations, "ntp-servers", given.path("NtpServers"));
        configure(configurations, "netbios-name-servers", given.path("NetbiosNameServers"));
        configure(configurations, "netbios-node-type", given.path("NetbiosNodeType"));
        configure(configurations, "ipv6-address-preferred-lease-time", given.path("Ipv6AddressPreferredLeaseTime"));
        return configurations;
    }

    private static void configure(List<DhcpConfiguration> configurations, String key, JsonNode value) {
        List<String> values = value.isArray() ? value.valueStream().map(JsonNodes::asText).toList()
                : value.isMissingNode() ? List.of() : List.of(JsonNodes.asText(value));
        if (!values.isEmpty()) {
            configurations.add(new DhcpConfiguration(key, values));
        }
    }

    private void associate(StackResource r, JsonNode given, ProvisionContext ctx, boolean replaces) {
        String optionsId = given.path("DhcpOptionsId").stringValue();
        String vpcId = given.path("VpcId").stringValue();
        ec2.associateDhcpOptions(ctx.region(), optionsId, vpcId);
        r.setPhysicalId(optionsId + "|" + vpcId);
        if (replaces) {
            r.getAttributes().put(SNAPSHOT, MAPPER.createObjectNode().put("region", ctx.region()).toString());
        }
    }

    /** A VPC that has another set by now, as after a replacement, keeps it. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (OPTIONS.equals(resourceType)) {
            CfnDeletes.safeDelete("DHCP options set", physicalId, () -> ec2.deleteDhcpOptions(region, physicalId),
                    "InvalidDhcpOptionsID.NotFound");
            return;
        }
        String[] pair = physicalId.split("\\|");
        if (pair.length != 2) {
            // A stub from before this type had a provisioner: there is nothing to take off a VPC.
            return;
        }
        CfnDeletes.safeDelete("DHCP options association", physicalId,
                () -> ec2.associateDhcpOptionsIfCurrent(region, NO_OPTIONS, pair[1], pair[0]), "InvalidVpcID.NotFound");
    }

    /** A template that gives the association another logical ID makes it there first, so the one it drops leaves it. */
    @Override
    public boolean isDeclaredElsewhere(StackResource resource, String region,
                                       Collection<StackResource> stackResources) {
        return ASSOCIATION.equals(resource.getResourceType())
                && CfnDeletes.isUnderAnotherLogicalId(resource, stackResources);
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    /** Deleting the association that replaced one leaves its VPC without a set, so the first is made again. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /** The tags of a set that stayed, or the association that the resource names again. */
    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = snapshot.path("region").stringValue();
        if (OPTIONS.equals(resource.getResourceType())) {
            Ec2Tags.restoreOwned(ec2, region, resource.getPhysicalId(), resource, TAG_KEYS_ATTR, snapshot);
            return;
        }
        String[] pair = resource.getPhysicalId().split("\\|");
        // Not over a set that somebody gave the VPC while the update ran.
        ec2.associateDhcpOptionsIfCurrent(region, pair[0], pair[1], NO_OPTIONS);
    }
}
