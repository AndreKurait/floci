package io.floci.aws.services.aps;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.RedpandaManager;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// The agent's listen address reads as a loopback port to ParallelLocksInventoryTest; the class opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ScraperCollectorManagerTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String WORKSPACE = "arn:aws:aps:eu-west-1:000000000000:workspace/ws-1";
    private static final String CLUSTER_ARN = "arn:aws:eks:eu-west-1:000000000000:cluster/c-1";
    private static final String FLOCI = "http://floci:4566";
    private static final Instant MINTED = Instant.parse("2026-12-21T08:00:00Z");
    private static final long SESSION_SECONDS = 21600;

    @Test
    void theConfigurationWritesToTheWorkspaceOnFlociSignedInItsRegion() {
        String configuration = configuration("global:\n  scrape_interval: 30s\nscrape_configs:\n"
                + "  - job_name: pod_exporter\n    kubernetes_sd_configs:\n      - role: pod\n").orElseThrow();

        assertEquals("global:\n  scrape_interval: 30s\nscrape_configs:\n- job_name: pod_exporter\n"
                + "  kubernetes_sd_configs:\n  - role: pod\nremote_write:\n"
                + "- url: http://floci:4566/workspaces/ws-1/api/v1/remote_write\n  sigv4:\n    region: eu-west-1\n",
                configuration);
    }

    @Test
    void aRemoteWriteTheConfigurationHasIsReplaced() {
        String configuration = configuration("remote_write:\n  - url: http://elsewhere/write\n"
                + "scrape_configs: []\n").orElseThrow();

        assertFalse(configuration.contains("elsewhere"), configuration);
        assertTrue(configuration.startsWith("scrape_configs: []\nremote_write:\n"), configuration);
    }

    @Test
    void aCollectorActsOnlyInItsScrapersAccount() {
        String role = "arn:aws:iam::000000000000:role/writer";
        assertEquals(Optional.empty(),
                ScraperCollectorManager.otherAccount("000000000000", "workspace", WORKSPACE, role, null));

        String otherWorkspace = WORKSPACE.replace("000000000000", "111111111111");
        assertEquals(Optional.of("The workspace " + otherWorkspace + " is not in account 000000000000: Floci does"
                + " not run cross-account scrapers yet."),
                ScraperCollectorManager.otherAccount("000000000000", "workspace", otherWorkspace, null, null));
        String otherDataset = "arn:aws:cloudwatch:eu-west-1:111111111111:dataset/default";
        assertEquals(Optional.of("The dataset " + otherDataset + " is not in account 000000000000: Floci does"
                + " not run cross-account scrapers yet."),
                ScraperCollectorManager.otherAccount("000000000000", "dataset", otherDataset, null, null));
        String otherRole = role.replace("000000000000", "111111111111");
        assertEquals(Optional.of("The role " + otherRole + " is not in account 000000000000: Floci does not run"
                + " cross-account scrapers yet."),
                ScraperCollectorManager.otherAccount("000000000000", "workspace", WORKSPACE, role, otherRole));
    }

    @Test
    void aConfigurationThatIsNoMappingIsRefused() {
        assertEquals(Optional.empty(), configuration("- just\n- a list\n"));
        assertEquals(Optional.empty(), configuration("global: [unclosed\n"));
    }

    @Test
    void theSessionFileIsWhatACredentialProcessPrints() {
        SessionCredential session = new SessionCredential("ASIAEXAMPLE", "secret", "token",
                "arn:aws:iam::000000000000:role/r", Instant.parse("2026-12-20T08:00:00Z"), null, "000000000000");

        JsonNode file = JSON.readTree(ScraperCollectorManager.credentialsFile(session));

        assertEquals(1, file.path("Version").asInt());
        assertEquals("ASIAEXAMPLE", file.path("AccessKeyId").asString());
        assertEquals("secret", file.path("SecretAccessKey").asString());
        assertEquals("token", file.path("SessionToken").asString());
        assertEquals("2026-12-20T08:00:00Z", file.path("Expiration").asString());
    }

    @Test
    void theWriterSessionMayOnlyRemoteWriteTheScrapersWorkspace() {
        JsonNode policy = JSON.readTree(ScraperCollectorManager.remoteWriteOnly(WORKSPACE));

        assertEquals("2012-10-17", policy.path("Version").asString());
        assertEquals(1, policy.path("Statement").size());
        JsonNode statement = policy.path("Statement").get(0);
        assertEquals("Allow", statement.path("Effect").asString());
        assertEquals("aps:RemoteWrite", statement.path("Action").asString());
        assertEquals(WORKSPACE, statement.path("Resource").asString());
        assertEquals(3, statement.size(), statement::toString);
    }

    @Test
    void aCloudWatchWriterSessionMayOnlyPutMetricData() {
        JsonNode policy = JSON.readTree(ScraperCollectorManager.writerPolicy(true, WORKSPACE));

        assertEquals("2012-10-17", policy.path("Version").asString());
        assertEquals(1, policy.path("Statement").size());
        JsonNode statement = policy.path("Statement").get(0);
        assertEquals("Allow", statement.path("Effect").asString());
        assertEquals("cloudwatch:PutMetricData", statement.path("Action").asString());
        assertEquals("*", statement.path("Resource").asString());
        assertEquals(3, statement.size(), statement::toString);
        assertEquals(ScraperCollectorManager.remoteWriteOnly(WORKSPACE),
                ScraperCollectorManager.writerPolicy(false, WORKSPACE));
    }

    @Test
    void theAgentIsOnFlocisSharedNetworkPublishesNothingAndListensOnItsLoopback() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("floci-shared"));
        when(config.services().aps().scraperImage()).thenReturn("prom/prometheus:test");
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder agent = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containers.newContainer("prom/prometheus:test")).thenReturn(agent);
        ScraperCollectorManager manager = containerManager(containers, config);

        manager.agentContainer("s-1", "000000000000", "eu-west-1", "10.0.1.20", false);

        // The shared network, for this release; the VPC network is joined once the container exists.
        verify(agent).withDockerNetwork(Optional.of("floci-shared"));
        verify(agent).withExtraHost(ScraperCollectorManager.API_SERVER_HOST, "10.0.1.20");
        verify(agent).withCmd(List.of("--agent", "--config.file=/" + ScraperCollectorManager.CONFIG_FILE,
                "--log.format=json", "--log.level=debug", "--web.listen-address=127.0.0.1:9090"));
        verify(agent, never()).withDynamicPort(anyInt());
        verify(agent, never()).withPortBinding(anyInt(), anyInt());
        verify(agent, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(agent, never()).withExposedPort(anyInt());
    }

    @Test
    void aCloudWatchCollectorIsOnFlocisSharedNetworkAndPublishesNothing() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("floci-shared"));
        when(config.services().aps().cloudwatchCollectorImage()).thenReturn("adot:test");
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder collector = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containers.newContainer("adot:test")).thenReturn(collector);
        ScraperCollectorManager manager = containerManager(containers, config);

        manager.agentContainer("s-1", "000000000000", "eu-west-1", "10.0.1.20", true);

        verify(collector).withDockerNetwork(Optional.of("floci-shared"));
        verify(collector).withExtraHost(ScraperCollectorManager.API_SERVER_HOST, "10.0.1.20");
        verify(collector).withCmd(List.of("--config=/" + CloudWatchCollector.CONFIG_FILE));
        // Its session comes from the container credentials endpoint or as keys, not the agent's credential_process.
        verify(collector, never()).withEnv(Mockito.eq("AWS_CONFIG_FILE"), anyString());
        verify(collector, never()).withDynamicPort(anyInt());
        verify(collector, never()).withPortBinding(anyInt(), anyInt());
        verify(collector, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(collector, never()).withExposedPort(anyInt());
    }

    // Catches: a VPC source's collector given the in-cluster API server's name and environment, or a port.
    @Test
    void aVpcSourcesAgentIsOnFlocisSharedNetworkWithoutTheApiServerAndListensOnItsLoopback() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("floci-shared"));
        when(config.services().aps().scraperImage()).thenReturn("prom/prometheus:test");
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder agent = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containers.newContainer("prom/prometheus:test")).thenReturn(agent);
        ScraperCollectorManager manager = containerManager(containers, config);

        manager.agentContainer("s-1", "000000000000", "eu-west-1", null, false);

        verify(agent).withDockerNetwork(Optional.of("floci-shared"));
        verify(agent, never()).withExtraHost(Mockito.eq(ScraperCollectorManager.API_SERVER_HOST), Mockito.any());
        verify(agent, never()).withEnv(Mockito.eq("KUBERNETES_SERVICE_HOST"), Mockito.any());
        verify(agent).withCmd(List.of("--agent", "--config.file=/" + ScraperCollectorManager.CONFIG_FILE,
                "--log.format=json", "--log.level=debug", "--web.listen-address=127.0.0.1:9090"));
        verify(agent, never()).withDynamicPort(anyInt());
        verify(agent, never()).withPortBinding(anyInt(), anyInt());
        verify(agent, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(agent, never()).withExposedPort(anyInt());
    }

    // Catches: a Kafka exporter that answers on every interface of its collector's namespace, Floci's shared network
    // and the VPC's among them, publishes a port, or is handed a session.
    @Test
    void theKafkaExporterSharesItsCollectorsNamespacePublishesNothingAndListensOnItsLoopback() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().aps().kafkaExporterImage()).thenReturn("kafka-exporter:test");
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder exporter = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containers.newContainer("kafka-exporter:test")).thenReturn(exporter);
        ScraperCollectorManager manager = containerManager(containers, config);
        JsonNode kafka = JSON.readTree("{\"clusterArn\": \"arn:aws:kafka:eu-west-1:000000000000:cluster/o/a-1\","
                + " \"topicFilter\": \"^orders$\"}");

        manager.exporterContainer("s-1", "000000000000", "eu-west-1", "c-1", "broker:9092", kafka);

        verify(exporter).withNetworkMode("container:c-1");
        verify(exporter).withCmd(List.of("--kafka.server=broker:9092", "--topic.filter=^orders$",
                "--group.filter=" + KafkaExporter.ALL, "--no-offset.show-all", "--web.listen-address=127.0.0.1:9308"));
        assertTrue(KafkaExporter.TARGET.endsWith(ScraperCollectorManager.EXPORTER_LISTEN_ADDRESS.substring(
                ScraperCollectorManager.EXPORTER_LISTEN_ADDRESS.indexOf(':'))), "the collector scrapes its port");
        verify(exporter, never()).withDockerNetwork(Mockito.any());
        verify(exporter, never()).withJoinedNetwork(anyString());
        verify(exporter, never()).withLinkLocalIp(anyString());
        verify(exporter, never()).withEnv(anyString(), anyString());
        verify(exporter, never()).withDynamicPort(anyInt());
        verify(exporter, never()).withPortBinding(anyInt(), anyInt());
        verify(exporter, never()).withPortBinding(anyInt(), anyInt(), anyString());
        verify(exporter, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(exporter, never()).withExposedPort(anyInt());
    }

    @Test
    void theAgentsLoadedLineSettlesTheStart() {
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();

        ScraperCollectorManager.watchLoad("{\"level\":\"INFO\",\"msg\":\"Loading configuration file\"}", loaded);
        assertFalse(loaded.isDone());
        ScraperCollectorManager.watchLoad("{\"level\":\"INFO\",\"msg\":\"Completed loading of configuration file\"}",
                loaded);

        assertEquals(Optional.empty(), loaded.join());
    }

    @Test
    void theAgentsRefusalIsTheReason() {
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();

        ScraperCollectorManager.watchLoad("not json", loaded);
        ScraperCollectorManager.watchLoad("{\"level\":\"ERROR\",\"msg\":\"Error loading config "
                + "(--config.file=/etc/floci/scraper.yml)\",\"err\":\"parsing YAML file: unknown field\"}", loaded);

        assertEquals(Optional.of("The scrape configuration is not valid: parsing YAML file: unknown field"),
                loaded.join());
    }

    private static Optional<String> configuration(String yaml) {
        Scraper scraper = new Scraper();
        scraper.setConfigurationBlob(Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return ScraperCollectorManager.configuration(scraper, WORKSPACE, FLOCI, false);
    }

    @Test
    void untilTheLeftoversAreGoneAStopRemovesTheScrapersCollectorByName() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenThrow(new IllegalStateException("the listing failed"));
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", ranACollector(scraper("s-1")));

        verify(docker).removeIfExistsStrict(endsWith("aps-scraper-s-1"));
    }

    @Test
    void aScraperThatRanACollectorWaitsForDockerToConfirmItGone() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        Mockito.doThrow(new IllegalStateException("Docker does not answer")).when(docker)
                .removeIfExistsStrict(anyString());
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();

        assertThrows(IllegalStateException.class,
                () -> manager.stop("000000000000", "eu-west-1", ranACollector(scraper("s-1"))));
    }

    @Test
    void aScraperThatNeverRanACollectorIsStoppedWithoutDocker() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", scraper("s-1"));

        verify(docker, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aScraperWhoseClusterRunsAnApiServerWaitsThoughItStoredNoCollector() {
        // A crash while the collector started leaves it running before the scraper stores its subnet.
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        Mockito.doThrow(new IllegalStateException("Docker does not answer")).when(docker)
                .removeIfExistsStrict(anyString());
        ScraperCollectorManager manager = manager(docker, eksWith(cluster("k3s-1")));

        manager.removeLeftovers();

        assertThrows(IllegalStateException.class,
                () -> manager.stop("000000000000", "eu-west-1", ofCluster(scraper("s-1"))));
    }

    // Catches: a VPC source's collector and exporter, left starting by a Floci that stopped, outliving their deleted
    // scraper because it has no cluster to say a collector may run.
    @Test
    void aScraperOfAVpcSourceRemovesItsCollectorAndExporterByNameThoughItStoredNoCollector() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenThrow(new IllegalStateException("the listing failed"));
        ScraperCollectorManager manager = manager(docker);
        Scraper scraper = scraper("s-1");
        scraper.setSource("{\"vpcConfiguration\": {\"subnetIds\": [\"subnet-1\"]}}");

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", scraper);

        verify(docker).removeIfExistsStrict(endsWith("aps-scraper-s-1-kafka-exporter"));
        verify(docker).removeIfExistsStrict(endsWith("aps-scraper-s-1"));
    }

    @Test
    void aScraperOfAClusterWithoutAnApiServerIsStoppedWithoutDocker() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker, eksWith(cluster(null)));

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", ofCluster(scraper("s-1")));

        verify(docker, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aSweepADockerOutageSkippedRunsOnceTheDaemonAnswers() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(false, true);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();
        verify(docker, never()).getDockerClient();
        manager.removeLeftovers();

        verify(docker, atLeastOnce()).getDockerClient();
        manager.stop("000000000000", "eu-west-1", ranACollector(scraper("s-1")));
        verify(docker, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void onceTheLeftoversAreGoneAStopOfAScraperWithoutACollectorTouchesNoContainer() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ScraperCollectorManager manager = manager(docker);

        manager.removeLeftovers();
        manager.stop("000000000000", "eu-west-1", ranACollector(scraper("s-1")));

        verify(docker, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aCollectorDockerDidNotRemoveIsRemovedByALaterPassThoughAResetWipedItsScraper() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        Mockito.doThrow(new IllegalStateException("Docker did not remove it")).doNothing().when(docker)
                .stopAndRemoveStrict("c-1", null);
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        ScraperCollectorManager manager = manager(docker, null, endpoint);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null, "owner-1");

        manager.removeLeftovers();
        // The container may still answer at its link-local address: no other container takes it yet.
        verify(endpoint, never()).release(anyString());
        manager.removeLeftovers();
        manager.removeLeftovers();

        verify(docker, Mockito.times(2)).stopAndRemoveStrict("c-1", null);
        verify(endpoint).release("owner-1");
    }

    @Test
    void theNextCollectorOfAScraperGivesBackWhatItsEarlierUnremovedOneHeld() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        ScraperCollectorManager manager = manager(docker, null, endpoint);
        String scraperArn = "arn:aws:aps:eu-west-1:000000000000:scraper/s-1";
        manager.keepUnremoved(scraperArn, "s-1", "c-1", null, "owner-1");

        // Its name is the next one's, so the next one's start removes it.
        manager.removeEarlier(scraperArn, "floci-aps-scraper-s-1");
        manager.keepUnremoved(scraperArn, "s-1", "c-2", null, "owner-2");
        manager.removeLeftovers();

        verify(docker).removeIfExistsStrict("floci-aps-scraper-s-1");
        verify(docker).stopAndRemoveStrict("c-1", null);
        verify(endpoint).release("owner-1");
        verify(endpoint).release("owner-2");
    }

    // Catches: a collector removed while its Kafka exporter still holds the collector's network namespace, and the
    // addresses in it.
    @Test
    void aLeftCollectorsKafkaExporterGoesBeforeItAndItsAddressesAfterBoth() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        ScraperCollectorManager manager = manager(docker, null, endpoint);
        String scraperArn = "arn:aws:aps:eu-west-1:000000000000:scraper/s-1";
        manager.keepUnremoved(scraperArn, "s-1", "c-1", null, "owner-1", "e-1");

        manager.removeEarlier(scraperArn, "floci-aps-scraper-s-1");

        InOrder order = Mockito.inOrder(docker, endpoint);
        order.verify(docker).removeIfExistsStrict("floci-aps-scraper-s-1-kafka-exporter");
        order.verify(docker).removeIfExistsStrict("floci-aps-scraper-s-1");
        order.verify(docker).stopAndRemoveStrict("e-1", null);
        order.verify(docker).stopAndRemoveStrict("c-1", null);
        order.verify(endpoint).release("owner-1");
    }

    // Catches: a collector on Docker's default bridge, configured by its name, left without the broker's hosts entry
    // its Kafka exporter needs, as that bridge names no container.
    @Test
    void onlyAUserDefinedNetworkResolvesContainerNames() {
        assertTrue(ScraperCollectorManager.resolvesContainerNames("floci-net"));
        assertFalse(ScraperCollectorManager.resolvesContainerNames("bridge"));
        assertFalse(ScraperCollectorManager.resolvesContainerNames("default"));
        assertFalse(ScraperCollectorManager.resolvesContainerNames(null));
    }

    // Catches: an exporter left reading a broker that was replaced, at an address the collector's hosts entry no longer
    // names on the default bridge.
    @Test
    void aCollectorWhoseClustersBrokerMovedRestartsWithItsExporterFirstOut() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(), Mockito.anyBoolean()))
                .thenReturn(true);
        String kafkaCluster = "arn:aws:kafka:eu-west-1:000000000000:cluster/orders/abcd-1";
        MskCluster cluster = new MskCluster();
        MskService msk = Mockito.mock(MskService.class);
        when(msk.getClusterForAccount("000000000000", kafkaCluster)).thenReturn(Optional.of(cluster));
        RedpandaManager.SiblingBroker first = new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.4");
        RedpandaManager redpanda = Mockito.mock(RedpandaManager.class);
        when(redpanda.siblingBroker(cluster)).thenReturn(Optional.of(first),
                Optional.of(new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.9")));
        Scraper scraper = scraper("s-1");
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, msk, redpanda);
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, kafkaCluster, "e-1",
                first);

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "the same broker keeps the collector");
        manager.refresh();

        assertFalse(manager.runs(scraper.getArn()));
        InOrder order = Mockito.inOrder(docker);
        order.verify(docker).stopAndConfirmRemoved("e-1", null, 5, false);
        order.verify(docker).stopAndConfirmRemoved(Mockito.eq("c-1"), Mockito.any(), Mockito.eq(5), Mockito.eq(false));
    }

    @Test
    void withoutADockerDaemonACollectorDockerDidNotRemoveWaits() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null, "owner-1");

        manager.removeLeftovers();

        verify(docker, never()).stopAndRemoveStrict(anyString(), Mockito.any());
    }

    @Test
    void aCloudWatchCollectorHandedKeysStopsOnceTheyRotateForTheReconcileToStartItWithTheNext() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        when(docker.stopAndConfirmRemoved("c-1", null, 5, false)).thenReturn(true);
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        Clock clock = Mockito.mock(Clock.class);
        // Started, a minute later, then within the last five minutes of its session.
        when(clock.instant()).thenReturn(MINTED, MINTED.plusSeconds(60), MINTED.plusSeconds(SESSION_SECONDS - 60));
        Scraper scraper = scraper("s-1");
        ScraperCollectorManager manager = renewingManager(docker, endpoint, clock, scraper);
        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", true, true);

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()));
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());

        manager.refresh();
        assertFalse(manager.runs(scraper.getArn()));
        verify(docker).stopAndConfirmRemoved("c-1", null, 5, false);
        verify(endpoint).release(anyString());
    }

    @Test
    void aCloudWatchCollectorReadingTheEndpointKeepsRunningAsItsSessionRotates() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        DockerClient client = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(docker.getDockerClient()).thenReturn(client);
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED, MINTED.plusSeconds(SESSION_SECONDS - 60));
        Scraper scraper = scraper("s-1");
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                clock, scraper);
        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", true, false);

        manager.refresh();

        assertTrue(manager.runs(scraper.getArn()));
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());
        // Only its cluster token is copied in, as it is older than five minutes.
        verify(client, Mockito.times(1)).copyArchiveToContainerCmd("c-1");
    }

    @Test
    void aCloudWatchCollectorsWriterSessionIsIssuedWithThePutMetricDataPolicy() {
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED);
        Scraper scraper = scraper("s-1");
        EcsTaskRoleCredentials sessions = Mockito.mock(EcsTaskRoleCredentials.class);
        ScraperCollectorManager manager = renewingManager(Mockito.mock(ContainerLifecycleManager.class),
                Mockito.mock(ContainerCredentialsEndpoint.class), clock, scraper, sessions);

        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", true, false);

        verify(sessions).issue(endsWith("#writer#" + scraper.getRoleArn()), Mockito.eq(scraper.getRoleArn()),
                Mockito.eq("000000000000"), Mockito.eq("s-1"), Mockito.eq(ScraperCollectorManager.putMetricDataOnly()),
                Mockito.eq(MINTED));
    }

    // Catches: a collector with a Kafka exporter kept with an unlimited writer session, or a session issued for the
    // exporter, which reads the broker with none.
    @Test
    void aCollectorWithAKafkaExporterHasOnlyItsRemoteWriteSession() {
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED);
        Scraper scraper = scraper("s-1");
        scraper.setDestination("{\"ampConfiguration\": {\"workspaceArn\": \"" + WORKSPACE + "\"}}");
        EcsTaskRoleCredentials sessions = Mockito.mock(EcsTaskRoleCredentials.class);
        ScraperCollectorManager manager = renewingManager(Mockito.mock(ContainerLifecycleManager.class),
                Mockito.mock(ContainerCredentialsEndpoint.class), clock, scraper, sessions,
                Mockito.mock(MskService.class), Mockito.mock(RedpandaManager.class));

        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", false, false,
                "arn:aws:kafka:eu-west-1:000000000000:cluster/orders/abcd-1", "e-1",
                new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.4"));

        verify(sessions).issue(endsWith("#writer#" + scraper.getRoleArn()), Mockito.eq(scraper.getRoleArn()),
                Mockito.eq("000000000000"), Mockito.eq("s-1"),
                Mockito.eq(ScraperCollectorManager.remoteWriteOnly(WORKSPACE)), Mockito.eq(MINTED));
        verify(sessions, Mockito.times(1)).issue(anyString(), anyString(), anyString(), anyString(), Mockito.any(),
                Mockito.any());
    }

    /**
     * A manager on {@code clock} whose role sessions rotate as {@link EcsTaskRoleCredentials} rotates them: one session
     * until its last five minutes, the next from then on.
     */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper) {
        return renewingManager(docker, endpoint, clock, scraper, null, null);
    }

    /** {@link #renewingManager} finding Kafka clusters in {@code msk} and their brokers through {@code redpanda}. */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, MskService msk, RedpandaManager redpanda) {
        return renewingManager(docker, endpoint, clock, scraper, Mockito.mock(EcsTaskRoleCredentials.class), msk,
                redpanda);
    }

    /** {@link #renewingManager} issuing its roles' sessions through {@code sessions}. */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, EcsTaskRoleCredentials sessions) {
        return renewingManager(docker, endpoint, clock, scraper, sessions, null, null);
    }

    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, EcsTaskRoleCredentials sessions,
                                                           MskService msk, RedpandaManager redpanda) {
        scraper.setRoleArn("arn:aws:iam::000000000000:role/aws-service-role/scraper.aps.amazonaws.com/"
                + "AWSServiceRoleForAmazonPrometheusScraper_s-1");
        // Each role's session is issued with its session policy, null for the source's.
        when(sessions.issue(anyString(), anyString(), anyString(), anyString(), Mockito.any(), Mockito.any()))
                .thenReturn(Optional.of("/v2/credentials/1"));
        Instant rotated = MINTED.plusSeconds(SESSION_SECONDS - 300);
        when(sessions.resolveByPath(Mockito.eq("/v2/credentials/1"), Mockito.any())).thenAnswer(call ->
                Optional.of(session(call.<Instant>getArgument(1).isBefore(rotated) ? "ASIAFIRST" : "ASIANEXT")));
        return new ScraperCollectorManager(null, docker, Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS),
                null, null, null, null, sessions, endpoint, null, null, msk, redpanda, clock);
    }

    private static SessionCredential session(String accessKeyId) {
        return new SessionCredential(accessKeyId, "secret", "token", "arn:aws:iam::000000000000:role/r",
                MINTED.plusSeconds(SESSION_SECONDS), null, "000000000000");
    }

    private static Cluster namedCluster() {
        Cluster cluster = cluster("k3s-1");
        cluster.setName("c-1");
        return cluster;
    }

    /** A manager building its containers through {@code containers}, for the tests of a container's spec. */
    private static ScraperCollectorManager containerManager(ContainerBuilder containers, EmulatorConfig config) {
        return new ScraperCollectorManager(containers, Mockito.mock(ContainerLifecycleManager.class), config, null,
                null, null, null, null, null, null, null, null, null);
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker) {
        return manager(docker, null);
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker, EksService eks) {
        return manager(docker, eks, Mockito.mock(ContainerCredentialsEndpoint.class));
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker, EksService eks,
                                                   ContainerCredentialsEndpoint endpoint) {
        return new ScraperCollectorManager(null, docker, Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS),
                null, eks, null, null, null, endpoint, null, null, null, null);
    }

    private static EksService eksWith(Cluster cluster) {
        EksService eks = Mockito.mock(EksService.class);
        when(eks.findAuthenticationCluster("000000000000", "eu-west-1", "c-1")).thenReturn(Optional.of(cluster));
        return eks;
    }

    private static Cluster cluster(String containerId) {
        Cluster cluster = new Cluster();
        cluster.setArn(CLUSTER_ARN);
        cluster.setContainerId(containerId);
        return cluster;
    }

    private static Scraper ofCluster(Scraper scraper) {
        scraper.setSource("{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER_ARN + "\"}}");
        return scraper;
    }

    private static Scraper ranACollector(Scraper scraper) {
        scraper.setCollectorSubnetId("subnet-1");
        return scraper;
    }

    private static Scraper scraper(String scraperId) {
        Scraper scraper = new Scraper();
        scraper.setScraperId(scraperId);
        scraper.setArn("arn:aws:aps:eu-west-1:000000000000:scraper/" + scraperId);
        return scraper;
    }
}
