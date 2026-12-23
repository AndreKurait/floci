package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ControlPlaneScalingConfig;
import io.floci.aws.services.eks.model.KubeApiServerConfig;
import io.floci.aws.services.eks.model.KubeApiServerConfig.ServiceNodePortRange;
import io.floci.aws.services.eks.model.KubeControllerManagerConfig;
import io.floci.aws.services.eks.model.KubeSchedulerConfig;
import io.floci.aws.services.eks.model.KubeSchedulerConfig.ResourceWeight;
import io.floci.aws.services.eks.model.KubeSchedulerConfig.ScoringStrategy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The settings of the Kubernetes API server, scheduler and controller manager that EKS lets a cluster change, with the
 * ranges and rules of its user guide's "Advanced Kubernetes control plane configuration". As a request, a component it
 * names no setting of is null; {@link #of} gives a cluster's own, complete.
 */
record EksControlPlaneComponents(KubeApiServerConfig apiServer, KubeSchedulerConfig scheduler,
                                 KubeControllerManagerConfig controllerManager) {

    /** The update EKS records for a change of any of them. */
    static final String UPDATE_TYPE = "ControlPlaneComponentConfigUpdate";

    private static final int MIN_K8S_MINOR = 31;
    private static final int LOWEST_NODE_PORT = 10260;
    private static final int HIGHEST_NODE_PORT = 32767;
    private static final Set<String> SCORED_RESOURCES =
            Set.of("cpu", "memory", "nvidia.com/gpu", "aws.amazon.com/neuron", "aws.amazon.com/neuroncore");
    /** A duration as Kubernetes writes it, such as 10m, 1h or 1m30s. */
    private static final Pattern DURATION =
            Pattern.compile("(?=\\d)(?:(\\d{1,6})h)?(?:(\\d{1,6})m)?(?:(\\d{1,6})s)?");

    /** What a request names, each component null when it names no setting of it. */
    static EksControlPlaneComponents requested(KubeApiServerConfig apiServer, KubeSchedulerConfig scheduler,
                                               KubeControllerManagerConfig controllerManager) {
        return new EksControlPlaneComponents(KubeApiServerConfig.named(apiServer), KubeSchedulerConfig.named(scheduler),
                KubeControllerManagerConfig.named(controllerManager));
    }

    /** The cluster's own settings, with EKS's default for each it never set. */
    static EksControlPlaneComponents of(Cluster cluster) {
        return new EksControlPlaneComponents(KubeApiServerConfig.of(cluster.getKubeApiServerConfig()),
                KubeSchedulerConfig.of(cluster.getKubeSchedulerConfig()),
                KubeControllerManagerConfig.of(cluster.getKubeControllerManagerConfig()));
    }

    /** Whether EKS has these settings for the cluster: it does from Kubernetes 1.31, and reports them then. */
    static boolean supportedBy(Cluster cluster) {
        // A cluster that names no version runs Floci's default image, which takes them.
        return !cluster.isExplicitVersion() || EksClusterVersions.minor(cluster.getVersion()) >= MIN_K8S_MINOR;
    }

    boolean isEmpty() {
        return apiServer == null && scheduler == null && controllerManager == null;
    }

    EksControlPlaneComponents with(EksControlPlaneComponents request) {
        return new EksControlPlaneComponents(apiServer.with(request.apiServer()), scheduler.with(request.scheduler()),
                controllerManager.with(request.controllerManager()));
    }

    /** Stores the components this request names in {@code cluster}, over the settings it has. */
    void applyTo(Cluster cluster) {
        EksControlPlaneComponents merged = of(cluster).with(this);
        if (apiServer != null) {
            cluster.setKubeApiServerConfig(merged.apiServer());
        }
        if (scheduler != null) {
            cluster.setKubeSchedulerConfig(merged.scheduler());
        }
        if (controllerManager != null) {
            cluster.setKubeControllerManagerConfig(merged.controllerManager());
        }
    }

    /**
     * Checks this request as EKS does for a cluster on the control plane tier {@code tier}, which the same request
     * moves to {@code nextTier}. The controller manager's settings need a provisioned tier, and a cluster goes back to
     * the standard one only with both at their defaults.
     */
    void requireValid(Cluster cluster, String tier, String nextTier) {
        if (!isEmpty() && !supportedBy(cluster)) {
            throw invalid("kubeApiServerConfig, kubeSchedulerConfig and kubeControllerManagerConfig require "
                    + "Kubernetes version 1." + MIN_K8S_MINOR + " or later");
        }
        EksControlPlaneComponents next = of(cluster).with(this);
        if (apiServer != null) {
            requireDuration("kubeApiServerConfig.eventTtl", next.apiServer().eventTtl(), "10m", "60m");
            ServiceNodePortRange range = next.apiServer().serviceNodePortRange();
            requireBetween("kubeApiServerConfig.serviceNodePortRange.minPort", range.minPort(), LOWEST_NODE_PORT,
                    HIGHEST_NODE_PORT);
            requireBetween("kubeApiServerConfig.serviceNodePortRange.maxPort", range.maxPort(), LOWEST_NODE_PORT,
                    HIGHEST_NODE_PORT);
            if (range.minPort() > range.maxPort()) {
                throw invalid("kubeApiServerConfig.serviceNodePortRange.minPort must be less than or equal to maxPort");
            }
        }
        if (scheduler != null) {
            requireStrategy(KubeSchedulerConfig.strategyOf(next.scheduler()));
        }
        boolean standard = ControlPlaneScalingConfig.STANDARD.equals(nextTier);
        if (controllerManager != null) {
            if (standard && ControlPlaneScalingConfig.STANDARD.equals(tier)) {
                throw invalid("kubeControllerManagerConfig requires a Provisioned Control Plane scaling tier");
            }
            requireDuration("kubeControllerManagerConfig.horizontalPodAutoscalerControllerConfig."
                    + "horizontalPodAutoscalerSyncPeriod", next.controllerManager().syncPeriod(), "10s", "15s");
            requireBetween("kubeControllerManagerConfig.podGcControllerConfig.terminatedPodGcThreshold",
                    next.controllerManager().gcThreshold(), 10000, 12500);
        }
        if (standard && !next.controllerManagerArgs().isEmpty()) {
            throw invalid("Set horizontalPodAutoscalerSyncPeriod and terminatedPodGcThreshold back to their defaults, "
                    + "15s and 12500, before the control plane scaling tier is changed to standard");
        }
    }

    /**
     * The k3s server arguments of a cluster's own settings: only for those that differ from Kubernetes' defaults, which
     * are EKS's, so a cluster that sets none starts as it would without them.
     */
    List<String> serverArgs() {
        List<String> args = new ArrayList<>();
        if (seconds(apiServer.eventTtl()) != seconds(KubeApiServerConfig.DEFAULT.eventTtl())) {
            args.add("--kube-apiserver-arg=event-ttl=" + apiServer.eventTtl());
        }
        ServiceNodePortRange range = apiServer.serviceNodePortRange();
        if (!KubeApiServerConfig.DEFAULT.serviceNodePortRange().equals(range)) {
            args.add("--service-node-port-range=" + range.minPort() + "-" + range.maxPort());
        }
        args.addAll(controllerManagerArgs());
        if (schedulerConfig().isPresent()) {
            args.add("--kube-scheduler-arg=config=" + EksClusterManager.SCHEDULER_CONFIG_PATH);
        }
        return args;
    }

    private List<String> controllerManagerArgs() {
        List<String> args = new ArrayList<>();
        KubeControllerManagerConfig defaults = KubeControllerManagerConfig.DEFAULT;
        if (seconds(controllerManager.syncPeriod()) != seconds(defaults.syncPeriod())) {
            args.add("--kube-controller-manager-arg=horizontal-pod-autoscaler-sync-period="
                    + controllerManager.syncPeriod());
        }
        if (!defaults.gcThreshold().equals(controllerManager.gcThreshold())) {
            args.add("--kube-controller-manager-arg=terminated-pod-gc-threshold=" + controllerManager.gcThreshold());
        }
        return args;
    }

    /**
     * The scheduler's configuration file, or empty for its default scoring. A scheduler given a file ignores its
     * kubeconfig flag, so the file names the one k3s writes.
     */
    Optional<String> schedulerConfig() {
        ScoringStrategy strategy = KubeSchedulerConfig.strategyOf(scheduler);
        boolean weighted = strategy.resources() != null && !strategy.resources().isEmpty();
        if (!weighted && KubeSchedulerConfig.LEAST_ALLOCATED.equals(strategy.type())) {
            return Optional.empty();
        }
        StringBuilder file = new StringBuilder("""
                apiVersion: kubescheduler.config.k8s.io/v1
                kind: KubeSchedulerConfiguration
                clientConnection:
                  kubeconfig: %s/server/cred/scheduler.kubeconfig
                leaderElection:
                  leaderElect: false
                profiles:
                  - schedulerName: default-scheduler
                    pluginConfig:
                      - name: NodeResourcesFit
                        args:
                          apiVersion: kubescheduler.config.k8s.io/v1
                          kind: NodeResourcesFitArgs
                          scoringStrategy:
                            type: %s
                """.formatted(EksClusterManager.K3S_DATA_DIR, strategy.type()));
        if (weighted) {
            file.append("            resources:\n");
            for (ResourceWeight resource : strategy.resources()) {
                file.append("              - name: ").append(resource.name()).append('\n')
                        .append("                weight: ").append(resource.weight()).append('\n');
            }
        }
        return Optional.of(file.toString());
    }

    /**
     * What a node started with these settings is labelled with, so one started with others is recognized; empty for the
     * defaults, as a node from before the label ran them.
     */
    String label() {
        List<String> parts = new ArrayList<>(serverArgs());
        if (schedulerConfig().isPresent()) {
            ScoringStrategy strategy = KubeSchedulerConfig.strategyOf(scheduler);
            parts.add(strategy.type());
            if (strategy.resources() != null) {
                strategy.resources().forEach(resource -> parts.add(resource.name() + "=" + resource.weight()));
            }
        }
        return String.join(" ", parts);
    }

    private static void requireStrategy(ScoringStrategy strategy) {
        if (!KubeSchedulerConfig.LEAST_ALLOCATED.equals(strategy.type())
                && !KubeSchedulerConfig.MOST_ALLOCATED.equals(strategy.type())) {
            throw invalid("The specified parameter kubeSchedulerConfig.nodeResourcesFit.scoringStrategy.type is not "
                    + "valid: " + strategy.type());
        }
        if (strategy.resources() == null) {
            return;
        }
        for (ResourceWeight resource : strategy.resources()) {
            if (resource == null || resource.name() == null || !SCORED_RESOURCES.contains(resource.name())) {
                throw invalid("The specified parameter kubeSchedulerConfig.nodeResourcesFit.scoringStrategy.resources "
                        + "is not valid: " + (resource == null ? null : resource.name()));
            }
            requireBetween("kubeSchedulerConfig.nodeResourcesFit.scoringStrategy.resources weight", resource.weight(),
                    1, 100);
        }
    }

    private static void requireBetween(String name, Integer value, int min, int max) {
        if (value == null || value < min || value > max) {
            throw invalid("The specified parameter " + name + " is not valid: " + value + ". It must be between " + min
                    + " and " + max);
        }
    }

    private static void requireDuration(String name, String value, String min, String max) {
        long seconds = seconds(value);
        if (seconds < seconds(min) || seconds > seconds(max)) {
            throw invalid("The specified parameter " + name + " is not valid: " + value + ". It must be between " + min
                    + " and " + max);
        }
    }

    /** The seconds of a duration, or -1 when {@code value} is none. */
    private static long seconds(String value) {
        Matcher matcher = DURATION.matcher(value);
        if (!matcher.matches()) {
            return -1;
        }
        return part(matcher, 1) * 3600 + part(matcher, 2) * 60 + part(matcher, 3);
    }

    private static long part(Matcher matcher, int group) {
        return matcher.group(group) == null ? 0 : Long.parseLong(matcher.group(group));
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
