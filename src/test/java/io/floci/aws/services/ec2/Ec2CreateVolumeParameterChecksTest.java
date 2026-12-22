package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;

/**
 * CreateVolume's own checks of its parameters, sent through the Query handler: a Size or Iops given must be greater
 * than zero, refused before anything else is read.
 */
class Ec2CreateVolumeParameterChecksTest {

    private final Ec2QueryHandler handler = queryHandler(mockModeService());

    @Test
    void aSizeOfZeroIsRefused() {
        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "0"),
                "InvalidParameterValue", "Size must be greater than zero.");
    }

    @Test
    void iopsOfZeroIsRefused() {
        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "8",
                "VolumeType", "gp3", "Iops", "0"), "InvalidParameterValue", "Iops must be greater than zero.");
    }
}
