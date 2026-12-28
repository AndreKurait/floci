package io.floci.aws.services.route53;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.route53.model.AzAffinity;
import io.floci.aws.services.route53.model.ResourceRecordSet;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Chooses among records that each answer for a location, "from most specific to least specific"
 * (https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/routing-policy-azaffinity.html). Every record counts as
 * healthy, as every health check in Floci reports success.
 */
final class Route53AzAffinityRouting {

    private static final String ZONE = "AvailabilityZone";
    private static final String ZONE_GROUP = "AvailabilityZoneGroup";
    private static final String REGION = "Region";
    private static final String PARTITION = "Partition";
    private static final String GLOBAL = "Global";
    private static final AzAffinity EVERYWHERE = new AzAffinity(GLOBAL, "global");
    private static final String ZONE_GROUP_SEPARATOR = "-zg-";
    private static final int LONGEST_ID = 64;

    private Route53AzAffinityRouting() { }

    static boolean isRouted(ResourceRecordSet record) {
        return record.getAzAffinity() != null;
    }

    /**
     * The locations a query comes from, the most specific one first. A query from outside every VPC matches "only the
     * Global record".
     *
     * @param zoneName the Availability Zone of the client in {@code origin}, if it is known
     */
    static List<AzAffinity> locationsOf(ClientVpc origin, Optional<String> zoneName) {
        if (origin == null) {
            return List.of(EVERYWHERE);
        }
        return zoneName.map(name -> around(ZONE, AvailabilityZoneIds.forZoneName(origin.region(), name),
                origin.region())).orElseGet(() -> around(REGION, origin.region(), origin.region()));
    }

    /** {@code location} and the ones it is in, itself first. */
    static List<AzAffinity> areasOf(AzAffinity location) {
        String id = location.getLocationId();
        return switch (location.getLocationType()) {
            case ZONE -> regionOfZone(id).map(region -> around(ZONE, id, region))
                    .orElseGet(() -> List.of(location, EVERYWHERE));
            case ZONE_GROUP -> around(ZONE_GROUP, id, regionOfGroup(id));
            case REGION -> around(REGION, id, id);
            case PARTITION -> List.of(location, EVERYWHERE);
            default -> List.of(location);
        };
    }

    private static List<AzAffinity> around(String type, String id, String region) {
        List<AzAffinity> areas = new ArrayList<>();
        areas.add(new AzAffinity(type, id));
        if (ZONE.equals(type)) {
            areas.add(new AzAffinity(ZONE_GROUP, AvailabilityZoneIds.groupOf(region)));
        }
        if (!REGION.equals(type)) {
            areas.add(new AzAffinity(REGION, region));
        }
        areas.add(new AzAffinity(PARTITION, AwsPartitions.forRegionOrCommercial(region).id()));
        areas.add(EVERYWHERE);
        return areas;
    }

    /** The record of the first of {@code locations} that has one, or none: such a query gets no data. */
    static List<ResourceRecordSet> nearest(List<ResourceRecordSet> records, List<AzAffinity> locations) {
        return locations.stream().flatMap(location -> records.stream()
                .filter(record -> location.sameAs(record.getAzAffinity()))).limit(1).toList();
    }

    /** Whether {@code remaining} answers the clients of {@code gone}: "a remaining record for a larger area" does. */
    static boolean covers(ResourceRecordSet remaining, ResourceRecordSet gone) {
        return areasOf(gone.getAzAffinity()).stream().anyMatch(area -> area.sameAs(remaining.getAzAffinity()));
    }

    /**
     * Refuses a location that is none, and a record of another routing policy beside it. "You must also specify
     * SetIdentifier, and you can't specify another routing policy element, such as Weight, in the same resource record
     * set"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-route53-recordset.html).
     */
    static void requireValid(ResourceRecordSet record) {
        AzAffinity location = record.getAzAffinity();
        if (location == null) {
            return;
        }
        String type = location.getLocationType();
        String id = location.getLocationId();
        if (type == null || type.isBlank() || id == null || id.isBlank()) {
            throw invalid(record, "AZAffinity needs both LocationType and LocationId");
        }
        if (id.length() > LONGEST_ID || !isLocation(type, id)) {
            throw invalid(record, "'" + id + "' is not the ID of a location of the type " + type);
        }
        if (record.getSetIdentifier() == null || record.getSetIdentifier().isBlank()) {
            throw invalid(record, "Missing field 'SetIdentifier'");
        }
        if (Stream.of(record.getWeight(), record.getRegion(), record.getFailover(), record.getMultiValueAnswer(),
                record.getGeoLocation(), record.getCidrRoutingConfig()).anyMatch(element -> element != null)) {
            throw invalid(record, "AZAffinity can't be combined with another routing policy");
        }
    }

    private static boolean isLocation(String type, String id) {
        return switch (type) {
            case ZONE -> regionOfZone(id).isPresent();
            case ZONE_GROUP -> id.contains(ZONE_GROUP_SEPARATOR) && id.substring(id.indexOf(ZONE_GROUP_SEPARATOR)
                    + ZONE_GROUP_SEPARATOR.length()).matches("[1-9][0-9]*") && isRegion(regionOfGroup(id));
            case REGION -> isRegion(id);
            case PARTITION -> AwsPartitions.find(id).map(AwsPartition::id).filter(id::equals).isPresent();
            case GLOBAL -> EVERYWHERE.getLocationId().equals(id);
            default -> false;
        };
    }

    private static boolean isRegion(String id) {
        return AwsPartitions.allRegionIds().contains(id);
    }

    private static Optional<String> regionOfZone(String zoneId) {
        return AwsPartitions.allRegionIds().stream()
                .filter(region -> AvailabilityZoneIds.indexOf(region, zoneId) > 0).findFirst();
    }

    private static String regionOfGroup(String group) {
        int end = group.indexOf(ZONE_GROUP_SEPARATOR);
        return end < 0 ? group : group.substring(0, end);
    }

    private static AwsException invalid(ResourceRecordSet record, String reason) {
        return new AwsException("InvalidInput", "Invalid request: " + reason + " in Change with [Name="
                + record.getName() + ", Type=" + record.getType() + ", SetIdentifier=" + record.getSetIdentifier()
                + "]", 400);
    }
}
