package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.SubnetAddresses;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The static addresses that the {@code SubnetMappings} of a request give the zones of a Network Load Balancer. AWS's
 * answers are recorded for an Elastic IP that
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_set_subnets_allocation_id_not_found_fails.py">
 * does not exist</a> and one for an
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2__elbv2/check_elastic_ip_subnet_mapping_rejected_for_an_application_load_balancer.py">
 * Application Load Balancer</a>.
 */
final class ElbV2MappedAddresses {

    private static final Logger LOG = Logger.getLogger(ElbV2MappedAddresses.class);
    private static final String INVALID = "InvalidConfigurationRequest";

    private ElbV2MappedAddresses() {
    }

    /** The addresses the zones were given, by subnet, without the zones that have none. */
    static Map<String, SubnetAddresses> of(Collection<AvailabilityZone> zones) {
        Map<String, SubnetAddresses> given = new LinkedHashMap<>();
        for (AvailabilityZone zone : zones) {
            SubnetAddresses addresses = new SubnetAddresses(zone.getAllocationId(), zone.getPrivateIpv4Address(),
                    zone.getIpv6Address());
            if (!addresses.isEmpty()) {
                given.put(zone.getSubnetId(), addresses);
            }
        }
        return given;
    }

    /**
     * Gives the {@code zones} a load balancer is to have the {@code requested} addresses, or refuses all of them. One
     * that the load balancer has already is not asked for again, nor is the one that its node in a subnet is served at
     * ({@code nodeAddress}). Called with EC2's addresses held.
     */
    static void give(Ec2Service ec2, LoadBalancer balancer, List<AvailabilityZone> zones,
                     Map<String, SubnetAddresses> requested, Collection<LoadBalancer> balancers,
                     Function<String, Optional<String>> nodeAddress) {
        // AWS answers this before it looks the address up, with a text that is not recorded.
        List<String> allocations = requested.values().stream().map(SubnetAddresses::allocationId)
                .filter(Objects::nonNull).toList();
        if (new HashSet<>(allocations).size() < allocations.size()) {
            throw new AwsException("ValidationError",
                    "The same Elastic IP address cannot be specified for more than one subnet", 400);
        }
        Map<String, AvailabilityZone> before = balancer.getAvailabilityZones().stream()
                .collect(Collectors.toMap(AvailabilityZone::getSubnetId, zone -> zone, (first, second) -> first));
        for (AvailabilityZone zone : zones) {
            SubnetAddresses addresses = requested.getOrDefault(zone.getSubnetId(), SubnetAddresses.NONE);
            AvailabilityZone had = before.getOrDefault(zone.getSubnetId(), new AvailabilityZone());
            if (addresses.allocationId() != null) {
                giveElasticIp(ec2, balancer, zone, addresses.allocationId());
            }
            if (addresses.privateIpv4Address() != null) {
                String own = nodeAddress.apply(zone.getSubnetId()).filter(addresses.privateIpv4Address()::equals)
                        .orElse(had.getPrivateIpv4Address());
                zone.setPrivateIpv4Address(free(balancer, balancers, zone.getSubnetId(),
                        () -> ec2.requireFreePrivateIp(balancer.getRegion(), zone.getSubnetId(),
                                addresses.privateIpv4Address(), own)));
            }
            if (addresses.ipv6Address() != null) {
                zone.setIpv6Address(free(balancer, balancers, zone.getSubnetId(),
                        () -> ec2.requireFreeIpv6Address(balancer.getRegion(), zone.getSubnetId(),
                                addresses.ipv6Address(), had.getIpv6Address())));
            }
        }
    }

    /**
     * Refuses the addresses a request names for a load balancer of a type, scheme or {@code ipAddressType} that has
     * none. Those it keeps are not asked about: one set to ipv4 still has its IPv6 address on record.
     */
    static void requireSupported(LoadBalancer balancer, String ipAddressType, Collection<SubnetAddresses> requested) {
        boolean elastic = requested.stream().anyMatch(addresses -> addresses.allocationId() != null);
        boolean network = "network".equals(balancer.getType());
        boolean internal = "internal".equals(balancer.getScheme());
        if (elastic && !network) {
            throw new AwsException(INVALID, "Elastic IPs are not supported for load balancers with type '"
                    + balancer.getType() + "'", 400);
        }
        if (elastic && internal) {
            throw new AwsException(INVALID, "Elastic IPs are not supported for load balancers with scheme 'internal'",
                    400);
        }
        if (requested.stream().anyMatch(addresses -> addresses.privateIpv4Address() != null)
                && !(network && internal)) {
            throw new AwsException(INVALID, "You can only specify private IPv4 addresses for Network Load Balancers"
                    + " with scheme 'internal'.", 400);
        }
        // AWS documents the address for a dualstack Network Load Balancer only, without its refusal.
        if (requested.stream().anyMatch(addresses -> addresses.ipv6Address() != null)
                && !(network && "dualstack".equals(ipAddressType))) {
            throw new AwsException(INVALID, "You can only specify IPv6 addresses for Network Load Balancers with IP"
                    + " address type 'dualstack'.", 400);
        }
    }

    /**
     * Takes from the {@code zones} that a load balancer goes back to after a failed change the addresses that were
     * released or given to another resource since it left them. Those of a subnet in {@code served} are still on its
     * own interface. Called with EC2's addresses held and while the load balancer has the zones of the change.
     */
    static void dropTaken(Ec2Service ec2, LoadBalancer balancer, List<AvailabilityZone> zones, Set<String> served,
                          Collection<LoadBalancer> balancers) {
        String region = balancer.getRegion();
        for (AvailabilityZone zone : zones) {
            String subnetId = zone.getSubnetId();
            String allocationId = zone.getAllocationId();
            if (allocationId != null && !isFree(balancer, zone, allocationId,
                    () -> requireElasticIp(ec2, balancer, allocationId))) {
                zone.setAllocationId(null);
                zone.setIpAddress(null);
                zone.setAssociationId(null);
            }
            if (served.contains(subnetId)) {
                continue;
            }
            String ipv4 = zone.getPrivateIpv4Address();
            if (ipv4 != null && !isFree(balancer, zone, ipv4, () -> free(balancer, balancers, subnetId,
                    () -> ec2.requireFreePrivateIp(region, subnetId, ipv4, null)))) {
                zone.setPrivateIpv4Address(null);
            }
            String ipv6 = zone.getIpv6Address();
            if (ipv6 != null && !isFree(balancer, zone, ipv6, () -> free(balancer, balancers, subnetId,
                    () -> ec2.requireFreeIpv6Address(region, subnetId, ipv6, null)))) {
                zone.setIpv6Address(null);
            }
        }
    }

    private static boolean isFree(LoadBalancer balancer, AvailabilityZone zone, String address,
                                  Supplier<String> request) {
        try {
            request.get();
            return true;
        } catch (AwsException refusal) {
            LOG.warnv("Load balancer {0} goes back to subnet {1} without {2}, which it can no longer have: {3}",
                    balancer.getLoadBalancerArn(), zone.getSubnetId(), address, refusal.getMessage());
            return false;
        }
    }

    private static void giveElasticIp(Ec2Service ec2, LoadBalancer balancer, AvailabilityZone zone,
                                      String allocationId) {
        String publicIp = requireElasticIp(ec2, balancer, allocationId);
        zone.setAllocationId(allocationId);
        zone.setIpAddress(publicIp);
        zone.setAssociationId(balancer.getAvailabilityZones().stream()
                .filter(had -> allocationId.equals(had.getAllocationId())
                        && zone.getSubnetId().equals(had.getSubnetId()))
                .map(AvailabilityZone::getAssociationId).findFirst().orElseGet(ElbV2MappedAddresses::associationId));
    }

    /** The public address of an Elastic IP that is the load balancer's already or that nothing uses. */
    private static String requireElasticIp(Ec2Service ec2, LoadBalancer balancer, String allocationId) {
        String region = balancer.getRegion();
        String publicIp = ec2.describeAddresses(region, List.of(allocationId), Map.of()).stream().findFirst()
                .orElseThrow(() -> new AwsException("AllocationIdNotFound", "The allocation ID '" + allocationId
                        + "' does not exist (Service: AmazonEC2; Status Code: 400; Error Code:"
                        + " InvalidAllocationID.NotFound; Request ID: " + UUID.randomUUID() + "; Proxy: null)", 400))
                .getPublicIp();
        Set<String> own = balancer.getAvailabilityZones().stream().map(AvailabilityZone::getAllocationId)
                .collect(Collectors.toSet());
        if (!own.contains(allocationId) && ec2.isElasticIpTaken(region, allocationId)) {
            throw new AwsException("ResourceInUse", "The allocation IDs are not available for use", 400);
        }
        return publicIp;
    }

    /**
     * An address that EC2 and the other load balancers do not use, in the form EC2 writes it. Neither page names the
     * error for one that cannot be given, so EC2's reason comes with the code each has for such a request.
     */
    private static String free(LoadBalancer balancer, Collection<LoadBalancer> balancers, String subnetId,
                               Supplier<String> request) {
        String address;
        try {
            address = request.get();
        } catch (AwsException refusal) {
            throw new AwsException("InvalidIPAddress.InUse".equals(refusal.getErrorCode()) ? "ResourceInUse" : INVALID,
                    refusal.getMessage(), 400);
        }
        boolean taken = balancers.stream().filter(other -> other != balancer)
                .flatMap(other -> other.getAvailabilityZones().stream())
                .filter(zone -> subnetId.equals(zone.getSubnetId()))
                .anyMatch(zone -> address.equals(zone.getPrivateIpv4Address())
                        || address.equals(zone.getIpv6Address()));
        if (taken) {
            throw new AwsException("ResourceInUse", "Address " + address + " is in use.", 400);
        }
        return address;
    }

    private static String associationId() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        return "eipassoc-%016x%x".formatted(random.nextLong(), random.nextInt(16));
    }
}
