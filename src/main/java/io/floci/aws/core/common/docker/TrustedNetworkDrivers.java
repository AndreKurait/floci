package io.floci.aws.core.common.docker;

import java.util.Set;

/**
 * The Docker network drivers, besides bridge, whose networks Floci made are trusted as a bridge's are: the driver
 * Floci's EC2 VPC networks are made with, say. The AWS service that makes those networks implements it, so the
 * Docker helpers that admit peers by network never read that service's configuration themselves.
 */
public interface TrustedNetworkDrivers {

    /** None besides bridge: for callers outside CDI and services that make no networks of another driver. */
    TrustedNetworkDrivers NONE = Set::of;

    /** The driver names; never {@code null}. */
    Set<String> drivers();
}
