package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEncryptionExclusion;
import io.floci.aws.services.ec2.model.VpnGateway;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import tools.jackson.core.type.TypeReference;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static io.floci.aws.services.ec2.Ec2Ids.randomHex;

/**
 * Virtual private gateways, their attachment to a VPC and the route tables they propagate routes to. No traffic
 * passes one. As with customer gateways, a deleted gateway stays describable in the {@code deleted} state, without
 * its tags. Every change holds EC2's lock on what references a VPC, which DeleteVpc holds too.
 */
@ApplicationScoped
public class Ec2VpnGatewayService implements Ec2TaggableResourceProvider, VpcDependencyProvider {

    static final String TYPE_IPSEC_1 = "ipsec.1";
    private static final String ID_PREFIX = "vgw-";
    private static final long DEFAULT_ASN = 64512;

    private final StorageBackend<String, VpnGateway> gateways;
    private final Ec2Service ec2;
    private final Provider<Ec2VpnConnectionService> connections;

    @Inject
    public Ec2VpnGatewayService(StorageFactory storageFactory, Ec2Service ec2,
                                Provider<Ec2VpnConnectionService> connections) {
        this(storageFactory.create("ec2", "ec2-vpn-gateways.json", new TypeReference<Map<String, VpnGateway>>() {}),
                ec2, connections);
    }

    Ec2VpnGatewayService(StorageBackend<String, VpnGateway> gateways, Ec2Service ec2,
                         Provider<Ec2VpnConnectionService> connections) {
        this.gateways = gateways;
        this.ec2 = ec2;
        this.connections = connections;
    }

    public VpnGateway create(String region, String type, Long amazonSideAsn, String availabilityZone, List<Tag> tags) {
        requireIpsec(type);
        long asn = amazonSideAsn == null ? DEFAULT_ASN : amazonSideAsn;
        if ((asn < 64512 || asn > 65534) && (asn < 4_200_000_000L || asn > 4_294_967_294L)) {
            throw new AwsException("InvalidParameterValue", "Value (" + asn + ") for parameter amazonSideAsn is "
                    + "invalid. Valid values: 64512 to 65534 and 4200000000 to 4294967294", 400);
        }
        VpnGateway created = new VpnGateway(ID_PREFIX + randomHex(17), VpnGateway.AVAILABLE, asn, availabilityZone,
                null);
        String storeKey = key(region, created.vpnGatewayId());
        gateways.put(storeKey, created);
        tagOrForget(ec2, region, created.vpnGatewayId(), tags, () -> gateways.delete(storeKey));
        return created;
    }

    /** All gateways of the Region, deleted ones included, or the named ones; an unknown id fails the call. */
    public List<VpnGateway> describe(String region, List<String> ids) {
        if (!ids.isEmpty()) {
            return ids.stream().distinct().map(id -> require(region, id)).toList();
        }
        return gateways.scan(storeKey -> storeKey.startsWith(key(region, ""))).stream()
                .sorted(Comparator.comparing(VpnGateway::vpnGatewayId)).toList();
    }

    /** Attaches the gateway to the VPC. Attaching it again to the VPC it is attached to changes nothing. */
    public void attach(String region, String vpnGatewayId, String vpcId) {
        ec2.runWithSubnetReferencesHeld(region, () -> {
            VpnGateway gateway = requireAvailable(region, vpnGatewayId);
            ec2.getRequiredVpc(region, vpcId);
            if (vpcId.equals(gateway.vpcId())) {
                return;
            }
            if (gateway.vpcId() != null) {
                throw new AwsException("VpnGatewayAttachmentLimitExceeded",
                        "The vpnGateway '" + vpnGatewayId + "' is already attached to " + gateway.vpcId(), 400);
            }
            if (hasVpcDependency(region, vpcId)) {
                throw new AwsException("InvalidParameterValue",
                        "Network " + vpcId + " already has a virtual private gateway attached", 400);
            }
            gateways.put(key(region, vpnGatewayId), gateway.withVpc(vpcId));
        });
    }

    /**
     * Detaches the gateway. It then propagates routes to no table, as {@link #propagating} answers, until it is
     * attached to the same VPC again.
     */
    public void detach(String region, String vpnGatewayId, String vpcId) {
        ec2.runWithSubnetReferencesHeld(region, () -> {
            VpnGateway gateway = require(region, vpnGatewayId);
            if (!Objects.equals(vpcId, gateway.vpcId())) {
                throw new AwsException("InvalidVpnGatewayAttachment.NotFound",
                        "The attachment with vpn gateway ID '" + vpnGatewayId + "' and vpc ID '" + vpcId
                                + "' does not exist", 400);
            }
            gateways.put(key(region, vpnGatewayId), gateway.withVpc(null));
            ec2.endGatewayAssociation(region, vpnGatewayId);
        });
    }

    /** Refused while the gateway is attached to a VPC or a VPN connection uses it. Deleting it again succeeds. */
    public void delete(String region, String vpnGatewayId) {
        ec2.runWithSubnetReferencesHeld(region, () -> {
            VpnGateway gateway = require(region, vpnGatewayId);
            if (gateway.isDeleted()) {
                return;
            }
            if (gateway.vpcId() != null || connections.get().uses(region, vpnGatewayId)) {
                throw new AwsException("IncorrectState", "The vpnGateway ID '" + vpnGatewayId + "' is in use", 400);
            }
            ec2.removeTags(region, vpnGatewayId);
            ec2.endRoutePropagation(region, vpnGatewayId);
            gateways.put(key(region, vpnGatewayId), gateway.asDeleted());
            ec2.blackholeRoutes(region, route -> vpnGatewayId.equals(route.getGatewayId()));
        });
    }

    public void enableRoutePropagation(String region, String routeTableId, String vpnGatewayId) {
        ec2.runWithSubnetReferencesHeld(region, () -> {
            VpnGateway gateway = require(region, vpnGatewayId);
            String vpcId = ec2.getRequiredRouteTable(region, routeTableId).getVpcId();
            if (!vpcId.equals(gateway.vpcId())) {
                throw new AwsException("Gateway.NotAttached",
                        "resource " + vpnGatewayId + " is not attached to network " + vpcId, 400);
            }
            ec2.setRoutePropagation(region, routeTableId, vpnGatewayId, true);
        });
    }

    public void disableRoutePropagation(String region, String routeTableId, String vpnGatewayId) {
        require(region, vpnGatewayId);
        ec2.setRoutePropagation(region, routeTableId, vpnGatewayId, false);
    }

    /** The gateways that propagate routes to the table: of those turned on for it, the ones attached to its VPC. */
    List<String> propagating(RouteTable table) {
        return table.getPropagatingVgws().stream().filter(id -> gateways.get(key(table.getRegion(), id))
                .filter(gateway -> table.getVpcId().equals(gateway.vpcId())).isPresent()).toList();
    }

    @Override
    public String resourceIdPrefix() {
        return "vgw";
    }

    @Override
    public void requireResource(String region, String resourceId) {
        if (require(region, resourceId).isDeleted()) {
            throw notFound(resourceId);
        }
    }

    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return false;
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return describe(region, List.of()).stream().anyMatch(gateway -> vpcId.equals(gateway.vpcId()));
    }

    @Override
    public List<VpcEncryptionBlocker> encryptionBlockers(String region, String vpcId) {
        return describe(region, List.of()).stream().filter(gateway -> vpcId.equals(gateway.vpcId()))
                .map(gateway -> new VpcEncryptionBlocker(gateway.vpnGatewayId(),
                        Ec2ResourceType.VPN_GATEWAY.typeName(), "Virtual private gateway attached to the VPC",
                        VpcEncryptionExclusion.VIRTUAL_PRIVATE_GATEWAY))
                .toList();
    }

    VpnGateway requireAvailable(String region, String vpnGatewayId) {
        VpnGateway gateway = require(region, vpnGatewayId);
        if (gateway.isDeleted()) {
            throw new AwsException("InvalidVpnGatewayState",
                    "The vpnGateway '" + vpnGatewayId + "' is not in the available state", 400);
        }
        return gateway;
    }

    static void requireIpsec(String type) {
        if (type == null || type.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter Type", 400);
        }
        if (!TYPE_IPSEC_1.equals(type)) {
            throw new AwsException("InvalidParameterValue",
                    "Value (" + type + ") for parameter type is invalid. Valid value: " + TYPE_IPSEC_1, 400);
        }
    }

    /** Tags what was just stored, as CreateTags requires the resource; a refused tag leaves nothing behind. */
    static void tagOrForget(Ec2Service ec2, String region, String id, List<Tag> tags, Runnable forget) {
        if (tags.isEmpty()) {
            return;
        }
        try {
            ec2.createTags(region, List.of(id), tags);
        } catch (RuntimeException refused) {
            forget.run();
            throw refused;
        }
    }

    private VpnGateway require(String region, String vpnGatewayId) {
        return gateways.get(key(region, vpnGatewayId)).orElseThrow(() -> notFound(vpnGatewayId));
    }

    private static AwsException notFound(String vpnGatewayId) {
        return new AwsException("InvalidVpnGatewayID.NotFound",
                "The vpnGateway ID '" + vpnGatewayId + "' does not exist", 400);
    }

    private static String key(String region, String vpnGatewayId) {
        return region + "::" + vpnGatewayId;
    }
}
