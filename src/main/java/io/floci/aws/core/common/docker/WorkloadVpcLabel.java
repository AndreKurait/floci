package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerVpcSource.Told;
import io.floci.core.docker.FlociLabels;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The label that tells which VPC a container's workload is in. The networks a container is on do not always tell: a
 * function in a VPC may be on the network Floci's containers share alone. It stays with the container, so it also tells
 * after a restart of Floci.
 *
 * <p>Floci sets it on every container it makes, over an image's or a task definition's own. Its value names the Floci
 * it is of as well, since another one on the same Docker daemon may have a VPC of the same account, Region and id.
 */
final class WorkloadVpcLabel {

    static final String KEY = FlociLabels.key("vpc");
    /** The value for a workload in no VPC. */
    static final String NONE = "none";
    /** The value for one whose VPC the service that launched it did not tell, or could not. */
    static final String UNTOLD = "untold";

    private WorkloadVpcLabel() {}

    /** The value for a workload in {@code vpc}, null for one in no VPC. */
    static String of(EmulatorConfig config, VpcNetworkOwner vpc) {
        if (vpc == null) {
            return NONE;
        }
        return vpc.told() ? String.join("/", vpc.accountId(), vpc.region(), vpc.vpcId()) + "@"
                + ContainerStorageHelper.ownerIdentity(config) : UNTOLD;
    }

    /**
     * What {@code labels} tell. A container Floci did not make is in no VPC as far as they go; one it made is in the
     * VPC they name, or none, and they tell nothing when they leave it out, as an older Floci did, or name another
     * Floci's. One it made before its API port changed names the old port, and still tells its VPC.
     */
    static Optional<Told> read(EmulatorConfig config, Map<String, String> labels) {
        String value = labels.get(KEY);
        if (value == null) {
            return labels.containsKey(FlociLabels.MANAGED) ? Optional.empty() : Optional.of(Told.NO_VPC);
        }
        if (NONE.equals(value)) {
            return Optional.of(Told.NO_VPC);
        }
        int at = value.indexOf('@');
        String[] vpc = at < 0 ? new String[0] : value.substring(0, at).split("/", -1);
        Map<String, String> owner = new HashMap<>(labels);
        owner.put(ContainerStorageHelper.OWNER_LABEL, value.substring(at + 1));
        if (vpc.length != 3 || !FlociOwnership.owns(config, owner)) {
            return Optional.empty();
        }
        return Optional.of(new Told(new VpcNetworkOwner(vpc[0], vpc[1], vpc[2]))).filter(told -> told.vpc().told());
    }
}
