package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.KubeApiServerConfig;
import io.floci.aws.services.eks.model.KubeApiServerConfig.ServiceNodePortRange;
import io.floci.aws.services.eks.model.KubeControllerManagerConfig;
import io.floci.aws.services.eks.model.KubeSchedulerConfig;
import io.floci.aws.services.eks.model.KubeSchedulerConfig.ResourceWeight;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EksControlPlaneComponentsTest {

    private static final KubeControllerManagerConfig FASTER = KubeControllerManagerConfig.settings("10s", 10000);

    // Catches: a setting that never reaches k3s, and a flag for a setting that has its default.
    @Test
    void onlySettingsThatDifferFromTheDefaultsBecomeServerArguments() {
        Cluster cluster = new Cluster();
        assertEquals(List.of(), EksControlPlaneComponents.of(cluster).serverArgs());
        assertEquals("", EksControlPlaneComponents.of(cluster).label());

        request(new KubeApiServerConfig("1h", new ServiceNodePortRange(30000, null)),
                KubeSchedulerConfig.scoring("LeastAllocated", null), KubeControllerManagerConfig.DEFAULT)
                .applyTo(cluster);
        assertEquals(List.of(), EksControlPlaneComponents.of(cluster).serverArgs());

        request(new KubeApiServerConfig("10m", new ServiceNodePortRange(20000, null)),
                KubeSchedulerConfig.scoring("MostAllocated", null), FASTER).applyTo(cluster);
        assertEquals(List.of("--kube-apiserver-arg=event-ttl=10m", "--service-node-port-range=20000-32767",
                        "--kube-controller-manager-arg=horizontal-pod-autoscaler-sync-period=10s",
                        "--kube-controller-manager-arg=terminated-pod-gc-threshold=10000",
                        "--kube-scheduler-arg=config=/etc/floci-kube-scheduler.yaml"),
                EksControlPlaneComponents.of(cluster).serverArgs());
    }

    // Catches: an update that resets what it does not name.
    @Test
    void aRequestKeepsWhatItDoesNotName() {
        Cluster cluster = new Cluster();
        request(new KubeApiServerConfig("20m", null), KubeSchedulerConfig.scoring(null,
                List.of(new ResourceWeight("cpu", 5))), KubeControllerManagerConfig.settings("12s", null))
                .applyTo(cluster);
        request(new KubeApiServerConfig(null, new ServiceNodePortRange(null, 31000)),
                KubeSchedulerConfig.scoring("MostAllocated", null), KubeControllerManagerConfig.settings(null, 11000))
                .applyTo(cluster);

        assertEquals(new KubeApiServerConfig("20m", new ServiceNodePortRange(30000, 31000)),
                cluster.getKubeApiServerConfig());
        assertEquals(KubeSchedulerConfig.scoring("MostAllocated", List.of(new ResourceWeight("cpu", 5))),
                cluster.getKubeSchedulerConfig());
        assertEquals(KubeControllerManagerConfig.settings("12s", 11000), cluster.getKubeControllerManagerConfig());
    }

    // Catches: a scheduler file kube-scheduler can't use: without a kubeconfig, or with the wrong weights.
    @Test
    void theSchedulerFileNamesItsKubeconfigStrategyAndWeights() {
        Cluster cluster = new Cluster();
        request(null, KubeSchedulerConfig.scoring("MostAllocated",
                List.of(new ResourceWeight("nvidia.com/gpu", 10), new ResourceWeight("cpu", 1))), null)
                .applyTo(cluster);

        assertEquals("""
                apiVersion: kubescheduler.config.k8s.io/v1
                kind: KubeSchedulerConfiguration
                clientConnection:
                  kubeconfig: /var/lib/rancher/k3s/server/cred/scheduler.kubeconfig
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
                            type: MostAllocated
                            resources:
                              - name: nvidia.com/gpu
                                weight: 10
                              - name: cpu
                                weight: 1
                """, EksControlPlaneComponents.of(cluster).schedulerConfig().orElseThrow());
        assertEquals("--kube-scheduler-arg=config=/etc/floci-kube-scheduler.yaml MostAllocated nvidia.com/gpu=10 cpu=1",
                EksControlPlaneComponents.of(cluster).label());
    }

    // Catches: a value outside the ranges of the EKS user guide that is stored, or handed to k3s, which then ends.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"kubeApiServerConfig\":{\"eventTtl\":\"9m\"}}|eventTtl",
            "{\"kubeApiServerConfig\":{\"eventTtl\":\"61m\"}}|eventTtl",
            "{\"kubeApiServerConfig\":{\"eventTtl\":\"30\"}}|eventTtl",
            "{\"kubeApiServerConfig\":{\"eventTtl\":\"30m --v=9\"}}|eventTtl",
            "{\"kubeApiServerConfig\":{\"serviceNodePortRange\":{\"minPort\":10259}}}|minPort",
            "{\"kubeApiServerConfig\":{\"serviceNodePortRange\":{\"maxPort\":32768}}}|maxPort",
            "{\"kubeApiServerConfig\":{\"serviceNodePortRange\":{\"maxPort\":29999}}}|less than or equal",
            "{\"kubeSchedulerConfig\":{\"nodeResourcesFit\":{\"scoringStrategy\":"
                    + "{\"type\":\"RequestedToCapacityRatio\"}}}}|type",
            "{\"kubeSchedulerConfig\":{\"nodeResourcesFit\":{\"scoringStrategy\":"
                    + "{\"resources\":[{\"name\":\"disk\",\"weight\":1}]}}}}|disk",
            "{\"kubeSchedulerConfig\":{\"nodeResourcesFit\":{\"scoringStrategy\":"
                    + "{\"resources\":[{\"name\":\"cpu\",\"weight\":101}]}}}}|weight",
            "{\"kubeSchedulerConfig\":{\"nodeResourcesFit\":{\"scoringStrategy\":"
                    + "{\"resources\":[{\"name\":\"cpu\"}]}}}}|weight",
            "{\"kubeControllerManagerConfig\":{\"horizontalPodAutoscalerControllerConfig\":"
                    + "{\"horizontalPodAutoscalerSyncPeriod\":\"9s\"}}}|horizontalPodAutoscalerSyncPeriod",
            "{\"kubeControllerManagerConfig\":{\"podGcControllerConfig\":{\"terminatedPodGcThreshold\":12501}}}"
                    + "|terminatedPodGcThreshold"
    })
    void aValueOutsideItsRangeIsRefused(String body, String reason) {
        Cluster named = JacksonConfig.jsonMapper().readValue(body, Cluster.class);

        assertRefused(EksControlPlaneComponents.requested(named.getKubeApiServerConfig(),
                named.getKubeSchedulerConfig(), named.getKubeControllerManagerConfig()), "tier-xl", "tier-xl", reason);
    }

    // Catches: controller manager settings on a standard control plane, and a way back to it that keeps them.
    @Test
    void theControllerManagerSettingsNeedAProvisionedControlPlane() {
        EksControlPlaneComponents faster = request(null, null, FASTER);
        EksControlPlaneComponents defaults = request(null, null, KubeControllerManagerConfig.DEFAULT);
        assertRefused(faster, "standard", "standard", "Provisioned Control Plane");
        assertRefused(defaults, "standard", "standard", "Provisioned Control Plane");
        assertDoesNotThrow(() -> faster.requireValid(new Cluster(), "standard", "tier-xl"));

        Cluster tuned = new Cluster();
        faster.applyTo(tuned);
        AwsException e = assertThrows(AwsException.class,
                () -> request(null, null, null).requireValid(tuned, "tier-xl", "standard"));
        assertTrue(e.getMessage().contains("back to their defaults"), e.getMessage());
        assertDoesNotThrow(() -> defaults.requireValid(tuned, "tier-xl", "standard"));
    }

    // Catches: settings taken for a Kubernetes version EKS has none for, or refused for a cluster naming no version.
    @Test
    void theSettingsNeedKubernetes131() {
        EksControlPlaneComponents shorter = request(new KubeApiServerConfig("30m", null), null, null);
        Cluster cluster = new Cluster();
        cluster.setVersion("1.29");
        assertDoesNotThrow(() -> shorter.requireValid(cluster, "standard", "standard"));

        cluster.setExplicitVersion(true);
        AwsException e = assertThrows(AwsException.class,
                () -> shorter.requireValid(cluster, "standard", "standard"));
        assertTrue(e.getMessage().contains("1.31"), e.getMessage());
        assertDoesNotThrow(() -> request(null, null, null).requireValid(cluster, "standard", "standard"));
        cluster.setVersion("1.31");
        assertDoesNotThrow(() -> shorter.requireValid(cluster, "standard", "standard"));
    }

    private static EksControlPlaneComponents request(KubeApiServerConfig apiServer, KubeSchedulerConfig scheduler,
                                                     KubeControllerManagerConfig controllerManager) {
        return EksControlPlaneComponents.requested(apiServer, scheduler, controllerManager);
    }

    private static void assertRefused(EksControlPlaneComponents request, String tier, String nextTier, String reason) {
        AwsException e = assertThrows(AwsException.class, () -> request.requireValid(new Cluster(), tier, nextTier));
        assertEquals("InvalidParameterException", e.getErrorCode());
        assertTrue(e.getMessage().contains(reason), e.getMessage());
    }
}
