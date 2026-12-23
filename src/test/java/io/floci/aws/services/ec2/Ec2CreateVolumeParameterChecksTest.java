package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;

/**
 * CreateVolume's own checks of its parameters, sent through the Query handler: a Size of zero with no snapshot and
 * an Iops of zero are refused before anything else is read.
 */
class Ec2CreateVolumeParameterChecksTest {

    private final Ec2QueryHandler handler = queryHandler(mockModeService());

    @Test
    void aSizeOfZeroIsRefused() {
        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "0"),
                "InvalidParameterValue", "The volume size is invalid for gp2 volumes: 0 GiB. gp2 volumes must be "
                        + "at least 1 GiB in size. Please specify a volume size above the minimum limit.");
    }

    @Test
    void iopsOfZeroIsRefused() {
        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "8",
                "VolumeType", "gp3", "Iops", "0"), "InvalidParameterValue",
                "Volume iops of 0 is too low; minimum is 100.");
    }
}
