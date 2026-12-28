package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.Set;

/**
 * Where a request places an instance: its tenancy, the Dedicated Host it runs on and its affinity for that, and the
 * placement group it is in with the partition of the group. A member the request leaves out is null.
 */
public record InstancePlacementRequest(String tenancy, String hostId, String affinity, String groupName,
                                       String groupId, Integer partitionNumber) {

    private static final Set<String> TENANCIES = Set.of("default", "dedicated", "host");
    private static final Set<String> AFFINITIES = Set.of("default", "host");
    private static final String LAUNCH = "Placement.";

    /** The group of that name alone, null for no name. */
    public static InstancePlacementRequest inGroup(String groupName) {
        return groupName == null ? null : new InstancePlacementRequest(null, null, null, groupName, null, null);
    }

    /**
     * The placement of a launch: the request's own, in the group {@code taken}, what the launch takes from its launch
     * template, null for none, gives where the request names none ({@link Ec2LaunchTemplateInputs#taken}).
     */
    public static InstancePlacementRequest ofLaunch(MultivaluedMap<String, String> request,
                                                    LaunchTemplateData taken) {
        Integer partition = Ec2QueryProtocol.intParam(request, LAUNCH + "PartitionNumber");
        LaunchTemplateData.Placement template = taken == null ? null : taken.getPlacement();
        return new InstancePlacementRequest(set(request.getFirst(LAUNCH + "Tenancy")),
                set(request.getFirst(LAUNCH + "HostId")), set(request.getFirst(LAUNCH + "Affinity")),
                template == null ? set(request.getFirst(LAUNCH + "GroupName")) : set(template.getGroupName()),
                template == null ? set(request.getFirst(LAUNCH + "GroupId")) : set(template.getGroupId()),
                partition == null && template != null ? template.getPartitionNumber() : partition);
    }

    private static String set(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    boolean namesGroup() {
        return set(groupName) != null || set(groupId) != null;
    }

    /** Whether a launched instance is given any of it once it is there: its group, its affinity. */
    boolean followsLaunch() {
        return namesGroup() || affinity != null;
    }

    /** The tenancy of an instance a launch makes: that of a host where it names one and no tenancy. */
    String launchTenancy() {
        return tenancy != null ? tenancy : hostId != null ? "host" : "default";
    }

    /** Refuses what no launch may ask for, whichever host and group it names. */
    void validateLaunch() {
        requireLaunchTenancy(tenancy);
        if (affinity != null && !AFFINITIES.contains(affinity)) {
            throw new AwsException("InvalidParameterValue",
                    "Value (" + affinity + ") for parameter affinity is invalid.", 400);
        }
        if ("host".equals(affinity) && !"host".equals(launchTenancy())) {
            throw new AwsException("InvalidParameterCombination",
                    "An affinity of 'host' can only be given to an instance that has a tenancy of 'host'.", 400);
        }
        requireGroupOfPartition();
    }

    static void requireLaunchTenancy(String tenancy) {
        if (tenancy != null && !tenancy.isBlank() && !TENANCIES.contains(tenancy)) {
            throw new AwsException("InvalidParameterValue",
                    "Value (" + tenancy + ") for parameter tenancy is invalid.", 400);
        }
    }

    private void requireGroupOfPartition() {
        if (partitionNumber != null && !namesGroup()) {
            throw new AwsException("InvalidParameterCombination",
                    "PartitionNumber can only be given with a placement group.", 400);
        }
    }
}
