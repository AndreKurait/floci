package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.SweepScheduler;
import io.floci.aws.core.common.SweepWorker;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Has the EC2 Fleets replace the Spot Instances that ended, expire, and try again what failed. */
@ApplicationScoped
public class Ec2FleetScheduler extends SweepScheduler {
    private static final long SWEEP_INTERVAL_SECONDS = 10;

    @Inject
    public Ec2FleetScheduler(Ec2FleetService fleets, EmulatorConfig config) {
        super(new SweepWorker("ec2-fleets", config.services().ec2().enabled(), SWEEP_INTERVAL_SECONDS, false,
                ignored -> fleets.sweep()));
    }
}
