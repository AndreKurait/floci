package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.SubnetCidrReservation;
import io.floci.aws.services.ec2.model.Tag;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Creates, lists and deletes the CIDR reservations of subnets. They are kept with their subnet and end with it;
 * {@link ReservedSubnetAddresses} says what they keep from being assigned.
 */
public final class Ec2SubnetCidrReservations {

    static final String ID_PREFIX = "scr-";

    private static final Set<String> TYPES = Set.of(ReservedSubnetAddresses.PREFIX, ReservedSubnetAddresses.EXPLICIT);
    private static final Set<String> FILTERS = Set.of("reservationType", "subnet-id", "tag-key");
    private static final int MIN_PAGE = 5;
    private static final int MAX_PAGE = 1000;

    private final Ec2Service ec2;

    public Ec2SubnetCidrReservations(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    /**
     * Reserves {@code cidr} in the subnet. "The IP address range can include addresses that are already in use", and
     * "when you reserve multiple CIDR ranges within the same VPC, the CIDR ranges can't overlap":
     * https://docs.aws.amazon.com/vpc/latest/userguide/subnet-cidr-reservation.html. No reference names the error for
     * a range the subnet can't reserve.
     *
     * @param replacedId the reservation a stack replaces by this one, and deletes after it; the two may overlap
     */
    public SubnetCidrReservation create(String region, String subnetId, String cidr, String type, String description,
                                        List<Tag> tags, boolean dryRun, String replacedId) {
        if (type == null || !TYPES.contains(type)) {
            throw invalid("Value (" + type + ") for parameter reservationType is invalid. "
                    + "Valid values are prefix and explicit.");
        }
        String range = CidrCanonicalizer.canonicalize(cidr)
                .orElseThrow(() -> invalid("Value (" + cidr + ") for parameter cidr is invalid. "
                        + "This is not a valid CIDR block."));
        Ec2Service.validateNewResourceTags(tags);
        return ec2.changeCidrReservations(region, subnetId, subnet -> {
            if (Ec2Service.cidrBlocksOf(subnet).stream()
                    .noneMatch(block -> CidrCanonicalizer.containsBlock(block, range))) {
                throw invalid("The CIDR '" + range + "' is not in the range of the subnet '" + subnetId + "'.");
            }
            if (subnet.getCidrReservations().stream()
                    .filter(held -> !held.subnetCidrReservationId().equals(replacedId))
                    .anyMatch(held -> CidrCanonicalizer.containsBlock(held.cidr(), range)
                            || CidrCanonicalizer.containsBlock(range, held.cidr()))) {
                throw invalid("The CIDR '" + range + "' overlaps another CIDR reservation of the subnet '"
                        + subnetId + "'.");
            }
            if (dryRun) {
                throw Ec2Service.dryRunOperation();
            }
            SubnetCidrReservation made = new SubnetCidrReservation(ID_PREFIX + Ec2Ids.randomHex(17), subnetId,
                    range, type, description, subnet.getOwnerId());
            List<SubnetCidrReservation> all = new ArrayList<>(subnet.getCidrReservations());
            all.add(made);
            subnet.setCidrReservations(all);
            ec2.putTags(region, made.subnetCidrReservationId(), new ArrayList<>(tags));
            return made;
        });
    }

    /** A deleted reservation, with the tags it had. */
    public record Deleted(SubnetCidrReservation reservation, List<Tag> tags) {
    }

    public Deleted delete(String region, String reservationId, boolean dryRun) {
        String subnetId = ec2.requireSubnetOfReservation(region, reservationId).getSubnetId();
        if (dryRun) {
            throw Ec2Service.dryRunOperation();
        }
        return ec2.changeCidrReservations(region, subnetId, subnet -> {
            SubnetCidrReservation held = subnet.getCidrReservations().stream()
                    .filter(reservation -> reservation.subnetCidrReservationId().equals(reservationId)).findFirst()
                    .orElseThrow(() -> Ec2Service.reservationNotFound(reservationId));
            subnet.setCidrReservations(new ArrayList<>(subnet.getCidrReservations().stream()
                    .filter(reservation -> reservation != held).toList()));
            List<Tag> tags = ec2.resourceTags(region, reservationId);
            ec2.removeTags(region, reservationId);
            return new Deleted(held, tags);
        });
    }

    /** A page of a subnet's reservations, those of IPv4 ranges first. */
    public record Page(List<SubnetCidrReservation> ipv4, List<SubnetCidrReservation> ipv6, String nextToken) {
    }

    public Page list(String region, String subnetId, List<Map.Entry<String, List<String>>> filters,
                     Integer maxResults, String nextToken) {
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), FILTERS);
        if (maxResults != null && (maxResults < MIN_PAGE || maxResults > MAX_PAGE)) {
            throw invalid("Value (" + maxResults + ") for parameter MaxResults is invalid. Expecting a value between "
                    + MIN_PAGE + " and " + MAX_PAGE + ".");
        }
        List<SubnetCidrReservation> held = ec2.requireSubnet(region, subnetId).getCidrReservations();
        List<SubnetCidrReservation> matching = new ArrayList<>();
        for (boolean ipv6 : new boolean[] {false, true}) {
            held.stream().filter(reservation -> isIpv6(reservation) == ipv6)
                    .filter(reservation -> filters.stream().allMatch(filter -> matches(region, reservation, filter)))
                    .forEach(matching::add);
        }
        int from = Math.min(ec2.decodeToken(nextToken), matching.size());
        int to = Math.min(from + (maxResults == null ? MAX_PAGE : maxResults), matching.size());
        List<SubnetCidrReservation> page = matching.subList(from, to);
        return new Page(page.stream().filter(reservation -> !isIpv6(reservation)).toList(),
                page.stream().filter(Ec2SubnetCidrReservations::isIpv6).toList(),
                to < matching.size() ? ec2.encodeToken(to) : null);
    }

    private boolean matches(String region, SubnetCidrReservation reservation,
                            Map.Entry<String, List<String>> filter) {
        return switch (filter.getKey()) {
            case "reservationType" -> Ec2Service.matchesFilterValue(filter.getValue(), reservation.reservationType());
            case "subnet-id" -> Ec2Service.matchesFilterValue(filter.getValue(), reservation.subnetId());
            default -> Ec2Service.matchesTagFilter(ec2.resourceTags(region, reservation.subnetCidrReservationId()),
                    filter.getKey(), filter.getValue(), Ec2Service::matchesFilterValue);
        };
    }

    private static boolean isIpv6(SubnetCidrReservation reservation) {
        return reservation.cidr().contains(":");
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }
}
