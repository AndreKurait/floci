package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;

import java.util.ArrayList;
import java.util.List;

/**
 * Refuses to start Floci with an invalid {@code floci.services.eks.endpoint-host}, or, with the VPC pod network on, a
 * {@code floci.services.eks.vpc-pod-prefixes} out of range, or an agentless control plane combined with a setting that
 * needs the node it does not have. Checked once here, before persisted clusters are restored, so a typo stops the boot
 * instead of failing every cluster on restore. Metadata-only EKS (disabled or mock) never uses the settings, so they are
 * not checked there.
 */
@ApplicationScoped
public class EksStartupValidator {

    /** A node needs a prefix for its pods, and sixteen /28 prefixes already fill a /24 subnet. */
    static final int MAX_VPC_POD_PREFIXES = 16;

    private final EmulatorConfig config;

    @Inject
    public EksStartupValidator(EmulatorConfig config) {
        this.config = config;
    }

    void onStart(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent ignored) {
        if (config.services().eks().enabled() && !config.services().eks().mock()) {
            EksClusterManager.endpointHostFrom(config.services().eks().endpointHost());
            requireVpcPodPrefixes(config.services().eks());
            requireAgentlessCompatible(config.services().eks());
        }
    }

    /**
     * An agentless control plane has no node: no pod runs on it, its node network and link-local metadata cannot be
     * configured, and its API server is reached on its Docker network rather than through a published host port.
     */
    static void requireAgentlessCompatible(EmulatorConfig.EksServiceConfig eks) {
        if (!eks.agentlessControlPlane()) {
            return;
        }
        List<String> conflicts = new ArrayList<>();
        if (eks.controlPlaneRunsPodsWithoutNodes()) {
            conflicts.add("control-plane-runs-pods-without-nodes must be false");
        }
        if (!EksClusterManager.ENDPOINT_MODE_NETWORK.equalsIgnoreCase(eks.endpointMode())) {
            conflicts.add("endpoint-mode must be network");
        }
        if (eks.vpcPodNetwork()) {
            conflicts.add("vpc-pod-network must be false");
        }
        if (eks.imds()) {
            conflicts.add("imds must be false");
        }
        if (eks.imdsPodNetwork()) {
            conflicts.add("imds-pod-network must be false");
        }
        if (!conflicts.isEmpty()) {
            throw new IllegalArgumentException("floci.services.eks.agentless-control-plane requires: "
                    + String.join(", ", conflicts));
        }
    }

    static void requireVpcPodPrefixes(EmulatorConfig.EksServiceConfig eks) {
        int prefixes = eks.vpcPodPrefixes();
        if (eks.vpcPodNetwork() && (prefixes < 1 || prefixes > MAX_VPC_POD_PREFIXES)) {
            throw new IllegalArgumentException("floci.services.eks.vpc-pod-prefixes must be between 1 and "
                    + MAX_VPC_POD_PREFIXES + " with floci.services.eks.vpc-pod-network on, not " + prefixes);
        }
    }
}
