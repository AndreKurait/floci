package io.floci.aws.services.ec2.net;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.TrustedNetworkDrivers;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Set;

/** The driver EC2's VPC networks are made with, whose networks Floci made are trusted as a bridge's are. */
@ApplicationScoped
public class VpcNetworkDrivers implements TrustedNetworkDrivers {

    private final EmulatorConfig config;

    @Inject
    public VpcNetworkDrivers(EmulatorConfig config) {
        this.config = config;
    }

    @Override
    public Set<String> drivers() {
        try {
            String driver = config.services().ec2().vpcNetworks().driver();
            return driver == null || driver.isBlank() ? Set.of() : Set.of(driver);
        } catch (RuntimeException e) {
            return Set.of();
        }
    }
}
