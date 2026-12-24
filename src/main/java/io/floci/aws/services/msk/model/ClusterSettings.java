package io.floci.aws.services.msk.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** What an update can change of a provisioned cluster once it is there. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ClusterSettings(BrokerSoftwareInfo currentBrokerSoftwareInfo, Integer numberOfBrokerNodes,
                              BrokerNodeGroupInfo brokerNodeGroupInfo, EncryptionInfo encryptionInfo,
                              ClientAuthentication clientAuthentication, String enhancedMonitoring,
                              LoggingInfo loggingInfo, OpenMonitoring openMonitoring, String storageMode,
                              Rebalancing rebalancing) {

    public static ClusterSettings of(MskCluster cluster) {
        return new ClusterSettings(cluster.getCurrentBrokerSoftwareInfo(), cluster.getNumberOfBrokerNodes(),
                cluster.getBrokerNodeGroupInfo(), cluster.getEncryptionInfo(), cluster.getClientAuthentication(),
                cluster.getEnhancedMonitoring(), cluster.getLoggingInfo(), cluster.getOpenMonitoring(),
                cluster.getStorageMode(), cluster.getRebalancing());
    }

    public void applyTo(MskCluster cluster) {
        cluster.setCurrentBrokerSoftwareInfo(currentBrokerSoftwareInfo);
        cluster.setNumberOfBrokerNodes(numberOfBrokerNodes);
        cluster.setBrokerNodeGroupInfo(brokerNodeGroupInfo);
        cluster.setEncryptionInfo(encryptionInfo);
        cluster.setClientAuthentication(clientAuthentication);
        cluster.setEnhancedMonitoring(enhancedMonitoring);
        cluster.setLoggingInfo(loggingInfo);
        cluster.setOpenMonitoring(openMonitoring);
        cluster.setStorageMode(storageMode);
        cluster.setRebalancing(rebalancing);
    }

    /** The settings as a CreateCluster request, which they have to pass the checks of. */
    public CreateClusterRequest asRequest(String clusterName) {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName(clusterName);
        request.setNumberOfBrokerNodes(numberOfBrokerNodes);
        request.setBrokerNodeGroupInfo(brokerNodeGroupInfo);
        request.setEncryptionInfo(encryptionInfo);
        request.setEnhancedMonitoring(enhancedMonitoring);
        request.setStorageMode(storageMode);
        request.setRebalancing(rebalancing);
        ConfigurationInfo configuration = new ConfigurationInfo();
        configuration.setArn(currentBrokerSoftwareInfo.getConfigurationArn());
        configuration.setRevision(currentBrokerSoftwareInfo.getConfigurationRevision());
        request.setConfigurationInfo(configuration);
        return request;
    }
}
