package io.floci.aws.services.route53;

import io.floci.aws.services.route53.model.CidrRoutingConfig;
import io.floci.aws.services.route53.model.ResourceRecordSet;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;

/** Shared selection for supported simple, weighted and IP-based public records. */
final class Route53RecordSelection {
    /** The location of the record that answers a client in no other record's location. */
    private static final String DEFAULT_LOCATION = "*";

    private Route53RecordSelection() {}

    /** @param clientLocation the location of the client in the CIDR collection with the given ID, if it is in one */
    static List<ResourceRecordSet> select(List<ResourceRecordSet> records, String type,
                                          LongUnaryOperator weightedDraw,
                                          Function<String, Optional<String>> clientLocation) {
        List<ResourceRecordSet> matching = records.stream().filter(record -> type.equals(record.getType())).toList();
        Optional<CidrRoutingConfig> routing = matching.stream().map(ResourceRecordSet::getCidrRoutingConfig)
                .filter(Objects::nonNull).findFirst();
        if (routing.isPresent()) {
            return ofLocation(matching, routing.get().getCollectionId(), clientLocation);
        }
        Set<String> identifiers = new HashSet<>();
        long totalWeight = 0;
        for (ResourceRecordSet record : matching) {
            if (record.getRegion() != null || record.getFailover() != null || record.getHealthCheckId() != null
                    || record.getGeoLocation() != null
                    || record.getAliasTarget() != null && record.getAliasTarget().isEvaluateTargetHealth()
                            && (matching.size() != 1 || record.getWeight() != null
                            || record.getSetIdentifier() != null || Boolean.TRUE.equals(record.getMultiValueAnswer()))) {
                throw new IllegalArgumentException("Unsupported public DNS routing policy");
            }
            Long weight = record.getWeight();
            if (weight == null) {
                if (record.getSetIdentifier() != null && !record.getSetIdentifier().isBlank()) {
                    throw new IllegalArgumentException("Unsupported public DNS routing identifier");
                }
            } else {
                String identifier = record.getSetIdentifier();
                if (weight < 0 || weight > 255 || identifier == null || identifier.isBlank()
                        || !identifiers.add(identifier)) {
                    throw new IllegalArgumentException("Invalid weighted DNS record");
                }
                totalWeight += weight;
            }
        }
        if (identifiers.isEmpty()) {
            return matching;
        }
        if (identifiers.size() != matching.size()) {
            throw new IllegalArgumentException("Mixed simple and weighted DNS records");
        }
        // Zero-weight records participate only when the entire group has weight zero.
        long draw = weightedDraw.applyAsLong(totalWeight == 0 ? matching.size() : totalWeight);
        if (totalWeight == 0) {
            return List.of(matching.get(Math.toIntExact(draw)));
        }
        for (ResourceRecordSet record : matching) {
            if (draw < record.getWeight()) {
                return List.of(record);
            }
            draw -= record.getWeight();
        }
        throw new IllegalArgumentException("Weighted DNS selection is outside the group");
    }

    /**
     * The record of the client's location, or else the default one: "Route 53 will answer with the record for the
     * default ("*") location" (https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/routing-policy-ipbased.html).
     */
    private static List<ResourceRecordSet> ofLocation(List<ResourceRecordSet> matching, String collection,
                                                      Function<String, Optional<String>> clientLocation) {
        Set<String> identifiers = new HashSet<>();
        Map<String, ResourceRecordSet> locations = new HashMap<>();
        for (ResourceRecordSet record : matching) {
            CidrRoutingConfig routing = record.getCidrRoutingConfig();
            String identifier = record.getSetIdentifier();
            if (routing == null || !Objects.equals(collection, routing.getCollectionId())
                    || identifier == null || identifier.isBlank() || !identifiers.add(identifier)
                    || record.getWeight() != null || record.getRegion() != null || record.getFailover() != null
                    || record.getHealthCheckId() != null || record.getGeoLocation() != null
                    || Boolean.TRUE.equals(record.getMultiValueAnswer())
                    || record.getAliasTarget() != null && record.getAliasTarget().isEvaluateTargetHealth()
                    || locations.put(routing.getLocationName(), record) != null) {
                throw new IllegalArgumentException("Unsupported IP-based DNS record");
            }
        }
        ResourceRecordSet selected = clientLocation.apply(collection).map(locations::get)
                .orElse(locations.get(DEFAULT_LOCATION));
        return selected == null ? List.of() : List.of(selected);
    }
}
