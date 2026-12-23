package io.floci.aws.services.batch;

import java.util.List;

/**
 * The subnet the containers of a job run in.
 *
 * @param id   the subnet, or null for none
 * @param told whether that is known; when it is not, the job may have belonged in one
 */
public record JobSubnet(String id, boolean told) {

    public static final JobSubnet NONE = new JobSubnet(null, true);
    /** The queue of the job, or a compute environment of it, is no longer there to name its subnet. */
    public static final JobSubnet UNKNOWN = new JobSubnet(null, false);

    public static JobSubnet in(String id) {
        return new JobSubnet(id, true);
    }

    List<String> ids() {
        return id == null ? List.of() : List.of(id);
    }
}
