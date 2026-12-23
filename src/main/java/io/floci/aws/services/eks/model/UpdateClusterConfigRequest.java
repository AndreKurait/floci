package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The members of UpdateClusterConfig that floci applies. The REST controller refuses any other member.
 * {@code computeConfig}, {@code storageConfig} and {@code kubernetesNetworkConfig} turn EKS Auto Mode on or off
 * together, and of {@code kubernetesNetworkConfig} only {@code elasticLoadBalancing} is applied.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record UpdateClusterConfigRequest(
        ResourcesVpcConfig resourcesVpcConfig,
        Logging logging,
        AccessConfig accessConfig,
        UpgradePolicy upgradePolicy,
        String clientRequestToken,
        ComputeConfig computeConfig,
        StorageConfig storageConfig,
        KubernetesNetworkConfig kubernetesNetworkConfig,
        Boolean deletionProtection,
        ZonalShiftConfig zonalShiftConfig,
        RemoteNetworkConfig remoteNetworkConfig,
        ControlPlaneScalingConfig controlPlaneScalingConfig,
        KubeApiServerConfig kubeApiServerConfig,
        KubeSchedulerConfig kubeSchedulerConfig,
        KubeControllerManagerConfig kubeControllerManagerConfig
) {

    /** As above, with no EKS Auto Mode change. */
    public UpdateClusterConfigRequest(ResourcesVpcConfig resourcesVpcConfig, Logging logging,
                                      AccessConfig accessConfig, UpgradePolicy upgradePolicy,
                                      String clientRequestToken) {
        this(resourcesVpcConfig, logging, accessConfig, upgradePolicy, clientRequestToken, null, null, null);
    }

    /** As above, with the EKS Auto Mode members and none of those after them. */
    public UpdateClusterConfigRequest(ResourcesVpcConfig resourcesVpcConfig, Logging logging,
                                      AccessConfig accessConfig, UpgradePolicy upgradePolicy,
                                      String clientRequestToken, ComputeConfig computeConfig,
                                      StorageConfig storageConfig, KubernetesNetworkConfig kubernetesNetworkConfig) {
        this(resourcesVpcConfig, logging, accessConfig, upgradePolicy, clientRequestToken, computeConfig,
                storageConfig, kubernetesNetworkConfig, null, null, null, null);
    }

    /** As above, with none of the Kubernetes control plane settings. */
    public UpdateClusterConfigRequest(ResourcesVpcConfig resourcesVpcConfig, Logging logging,
                                      AccessConfig accessConfig, UpgradePolicy upgradePolicy,
                                      String clientRequestToken, ComputeConfig computeConfig,
                                      StorageConfig storageConfig, KubernetesNetworkConfig kubernetesNetworkConfig,
                                      Boolean deletionProtection, ZonalShiftConfig zonalShiftConfig,
                                      RemoteNetworkConfig remoteNetworkConfig,
                                      ControlPlaneScalingConfig controlPlaneScalingConfig) {
        this(resourcesVpcConfig, logging, accessConfig, upgradePolicy, clientRequestToken, computeConfig,
                storageConfig, kubernetesNetworkConfig, deletionProtection, zonalShiftConfig, remoteNetworkConfig,
                controlPlaneScalingConfig, null, null, null);
    }

    /** This request with another {@code resourcesVpcConfig}. */
    public UpdateClusterConfigRequest withResourcesVpcConfig(ResourcesVpcConfig vpc) {
        return new UpdateClusterConfigRequest(vpc, logging, accessConfig, upgradePolicy, clientRequestToken,
                computeConfig, storageConfig, kubernetesNetworkConfig, deletionProtection, zonalShiftConfig,
                remoteNetworkConfig, controlPlaneScalingConfig, kubeApiServerConfig, kubeSchedulerConfig,
                kubeControllerManagerConfig);
    }

    /** Whether the request names no member but its token. */
    public boolean namesNoSetting() {
        return resourcesVpcConfig == null && logging == null && accessConfig == null && upgradePolicy == null
                && !changesAutoMode() && deletionProtection == null && zonalShiftConfig == null
                && remoteNetworkConfig == null && controlPlaneScalingConfig == null && kubeApiServerConfig == null
                && kubeSchedulerConfig == null && kubeControllerManagerConfig == null;
    }

    /** Whether the request names any of the EKS Auto Mode members. */
    public boolean changesAutoMode() {
        return computeConfig != null || storageConfig != null || kubernetesNetworkConfig != null;
    }
}
