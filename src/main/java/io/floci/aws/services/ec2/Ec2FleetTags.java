package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Tag;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;
import java.util.Set;

/**
 * The tags a CreateFleet request gives the fleet and what its launches make, each by its resource type, as AWS reads
 * its {@code TagSpecification.N}: "If the fleet type is {@code instant}, specify a resource type of {@code fleet} to
 * tag the fleet, {@code instance} to tag the instances at launch, {@code volume} to tag the volumes at launch, or
 * {@code network-interface} to tag the network interfaces at launch. If the fleet type is {@code maintain} or
 * {@code request}, specify a resource type of {@code fleet} to tag the fleet."
 */
public record Ec2FleetTags(List<Tag> fleet, List<Tag> instances, List<Tag> volumes, List<Tag> networkInterfaces) {

    /** Those of a launch the fleet makes on its own, which has its launch template's alone. */
    static final Ec2FleetTags NONE = new Ec2FleetTags(List.of(), List.of(), List.of(), List.of());

    private static final String FLEET = "fleet";
    private static final Set<String> INSTANT = Set.of(FLEET, Ec2ResourceType.INSTANCE.typeName(),
            Ec2ResourceType.VOLUME.typeName(), Ec2ResourceType.NETWORK_INTERFACE.typeName());

    /** Those of {@code request}, or the error EC2 gives for a tag it could not put on a new resource. */
    public static Ec2FleetTags of(MultivaluedMap<String, String> request) {
        Set<String> taggable = Ec2FleetRequest.INSTANT.equals(Ec2FleetRequest.type(request)) ? INSTANT
                : Set.of(FLEET);
        return new Ec2FleetTags(Ec2QueryHandler.parseTagsForResource(request, FLEET, taggable),
                Ec2QueryHandler.parseTagsForResource(request, Ec2ResourceType.INSTANCE.typeName(), taggable),
                Ec2QueryHandler.parseTagsForResource(request, Ec2ResourceType.VOLUME.typeName(), taggable),
                Ec2QueryHandler.parseTagsForResource(request, Ec2ResourceType.NETWORK_INTERFACE.typeName(), taggable));
    }
}
