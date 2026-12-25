package io.floci.aws.services.batch;

import java.util.List;

/**
 * The subnet the containers of a job run in, and their security groups there.
 *
 * @param id               the subnet, or null for none
 * @param told             whether that is known; when it is not, the job may have belonged in one
 * @param securityGroupIds the groups the compute environment names, none when it leaves them to a launch template
 */
public record JobSubnet(String id, boolean told, List<String> securityGroupIds) {

    public static final JobSubnet NONE = new JobSubnet(null, true, List.of());
    /** The queue of the job, or a compute environment of it, is no longer there to name its subnet. */
    public static final JobSubnet UNKNOWN = new JobSubnet(null, false, List.of());

    public static JobSubnet in(String id, List<String> securityGroupIds) {
        return new JobSubnet(id, true, securityGroupIds);
    }

    List<String> ids() {
        return id == null ? List.of() : List.of(id);
    }
}
