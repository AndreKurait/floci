package io.floci.aws.core.common.docker;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every method that lists containers, volumes, networks or images, by what it removes of them. A Floci started on the
 * port of another one finds what that one's state directory keeps too. So a new listing needs its line here: what
 * removes a thing because no record names it asks {@link FlociOwnership#keptByAnotherState} first and is one of
 * {@link #ASKING}, unless what it removes holds nothing a later run needs.
 *
 * <p>RDS, DocumentDB, Neptune, Redshift, OpenSearch, ElastiCache, MemoryDB, MSK, Amazon MQ, EKS and SageMaker list
 * nothing to clean up: each removes the volumes and containers its own records or the calls it answers name.
 */
class DockerSweepsInventoryTest {

    private static final Path SOURCES = Path.of("src/main/java/io/floci/aws");
    private static final Pattern LISTING = Pattern.compile("\\blist(?:Containers|Volumes|Networks|Images)Cmd\\("
            + "|\\bFlociOwnership\\.list\\w*\\("
            + "|\\bnew (?:ContainerReconciler|RunLabelledContainers|AccountContainers)\\(");
    private static final Pattern METHOD = Pattern.compile("^ {4}(?![ */@}])[^=;]*?\\b(\\w+)\\(");

    /** Removes what no record names, but nothing that another state directory keeps. */
    private static final Set<String> ASKING = Set.of(
            "Ec2ContainerManager.reconcileOrphanedContainers", "Ec2SystemdV1Runtime.reconcileOrphans",
            "EmrBootstrapRunner.images", "EmrClusterStorage.removeAllBut", "EmrClusterStorage.removeHistoriesBut",
            "EmrServerlessHistories.removeAllBut", "VpcNetworkManager.holdsInstanceOfAnotherState",
            "VpcNetworkManager.listVpcNetworks");

    /** Removes what an earlier run left that ended with it: helpers, relays, workers and jobs, which hold no data. */
    private static final Set<String> ENDED_WITH_THEIR_RUN = Set.of(
            "AmplifyUiCodeGenerator.AmplifyUiCodeGenerator", "BackendNetworks.stopManagedContainers",
            "BatchDockerRunner.BatchDockerRunner", "BuildContainers.BuildContainers",
            "CodeArtifactContainerRuns.CodeArtifactContainerRuns", "CodeBuildRunner.CodeBuildRunner",
            "ContainerLifecycleManager.removeNeverStartedContainers", "ContainerReconciler.reconcile",
            "DockerGlueScriptRunner.DockerGlueScriptRunner", "EcsContainerManager.EcsContainerManager",
            "EcsContainerManager.removeLeftoverTaskVolumes", "EcsCredentialsProxy.reapSurvivingProxies",
            "ElbClassicFrontendManager.recoverOrphans", "ElbV2VpcNetworkManager.helpers",
            "EmrClusterStorage.removeHistoryContainers", "EmrClusterStorage.removeLeft",
            "EmrReleaseImages.removeReplaced", "EmrServerlessHistories.listServers",
            "EmrServerlessSparkRunner.removeLeftoverDrivers", "LambdaContainerReconciler.LambdaContainerReconciler",
            "LambdaVpcNetworkManager.recoverOrphans", "RunLabelledContainers.RunLabelledContainers",
            "ScraperCollectorManager.ScraperCollectorManager",
            "SecurityGroupFirewallManager.quarantineSurvivingNamespaces", "SiteServers.SiteServers",
            "TransitGatewayPeeringLinks.retainOnly", "VpcAddressRelays.ownRelays", "VpcAwsApiBridge.retireOrphans",
            "VpcRouters.retainOnly");

    /** Removes what the caller names: a container, an instance, a gateway, a cluster, or the account that is closed. */
    private static final Set<String> NAMED_BY_THE_CALLER = Set.of(
            "AccountContainers.containers", "AccountContainers.listNetworks", "AccountContainers.listVolumes",
            "AccountContainers.resourceIds", "AccountContainers.volumes", "BatchDockerRunner.purgeAccount",
            "ContainerLifecycleManager.retryTrustSeedCleanup", "DockerGlueScriptRunner.purgeAccount",
            "Ec2ContainerManager.removeOrphanedNetworkHelpers", "Ec2GuestVmVolumes.helpersOf",
            "Ec2PortForwardManager.unpublishAll", "Ec2VolumeBlockDeviceManager.managedVolumeIds",
            "EcsCredentialsProxy.removeStaleContainerNamed", "EmrBootstrapRunner.purgeAccount",
            "EmrClusterStorage.nodeContainers", "EmrClusterStorage.nodeVolumes", "EmrClusterStorage.purgeAccount",
            "EmrMetadataRelays.purgeAccount", "EmrServerlessHistories.purgeAccount",
            "EmrServerlessSparkRunner.purgeAccount", "SageMakerEndpointManager.purgeAccount",
            "SageMakerTrainingRunner.purgeAccount", "ScraperCollectorManager.purgeAccount",
            "SecurityGroupFirewallManager.removeNamespaceWorkloads",
            "SecurityGroupFirewallManager.stopNamespaceWorkloads",
            "TimestreamInfluxDbContainerManager.removeContainers", "VpcRoutingManager.removeLeftoverNats");

    /** Removes nothing it lists. */
    private static final Set<String> READING = Set.of(
            "BridgeGatewayRelay.refreshSubnets", "ContainerLifecycleManager.findByNameStrict",
            "CurrentContainerNetworkResolver.backendNetworkKeys", "Ec2GuestVmVolumes.requireUnused",
            "Ec2MetadataServer.Ec2MetadataServer", "Ec2OwnUsage.endUnlessNeeded",
            "Ec2StatusCheckPublisher.containersByState", "EcsInstanceDockerView.idOf", "EcsInstanceDockerView.list",
            "EmrClusterStorage.otherRunningHdfs", "FlociOwnership.listContainers", "FlociOwnership.listNetworks",
            "FlociOwnership.listVolumes", "HostListenerAddresses.HostListenerAddresses",
            "ImageCacheService.imageWithDigest", "MetadataHosts.at", "NetworkNamespaceLease.requireUnused",
            "PortAllocator.publishedHostPorts", "SecurityGroupFirewallManager.observeDnsOrigins",
            "SecurityGroupFirewallManager.running", "StateDirectoryId.volumes",
            "TransitGatewayPeeringLinks.ensureNetwork", "VpcNetworkManager.addressesOfOtherStates",
            "VpcNetworkManager.dockerNetworkSubnets", "VpcRoutingManager.validateNativePublicInterfaces");

    // Catches: a new sweep that removes what the state directory of another Floci on this port keeps.
    @Test
    void everyListingSaysWhatItRemoves() throws IOException {
        Set<String> known = new TreeSet<>();
        for (Set<String> kind : List.of(ASKING, ENDED_WITH_THEIR_RUN, NAMED_BY_THE_CALLER, READING)) {
            for (String method : kind) {
                assertTrue(known.add(method), method + " has two lines");
            }
        }

        assertEquals(known, listings().keySet());
    }

    @Test
    void whatIsSaidToAskDoesAsk() throws IOException {
        Map<String, Path> listings = listings();
        for (String method : ASKING) {
            assertTrue(Files.readString(listings.get(method)).contains("FlociOwnership.keptByAnotherState("), method);
        }
    }

    /** The file of each method, named with its class, that lists something of Docker. */
    private static Map<String, Path> listings() throws IOException {
        Map<String, Path> found = new TreeMap<>();
        List<Path> files;
        try (Stream<Path> tree = Files.walk(SOURCES)) {
            files = tree.filter(path -> path.toString().endsWith(".java")).toList();
        }
        for (Path file : files) {
            String type = file.getFileName().toString().replace(".java", "");
            String method = "";
            for (String line : Files.readAllLines(file)) {
                Matcher declared = METHOD.matcher(line);
                if (declared.find()) {
                    method = declared.group(1);
                }
                String code = line.strip();
                if (!code.startsWith("*") && !code.startsWith("/") && LISTING.matcher(line).find()) {
                    found.put(type + "." + method, file);
                }
            }
        }
        return found;
    }
}
