package io.floci.aws.services.aps;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupPolicy;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.RedpandaManager;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VpcOptions;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// The agent's listen address reads as a loopback port to ParallelLocksInventoryTest; the class opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ScraperCollectorManagerTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String WORKSPACE = "arn:aws:aps:eu-west-1:000000000000:workspace/ws-1";
    private static final String CLUSTER_ARN = "arn:aws:eks:eu-west-1:000000000000:cluster/c-1";
    private static final String DOMAIN_ARN = "arn:aws:es:eu-west-1:000000000000:domain/logs";
    private static final String DOMAIN_HOST = "vpc-logs-0000000000000000000000000a.eu-west-1.es.amazonaws.com";
    private static final String SCRAPER_ARN = "arn:aws:aps:eu-west-1:000000000000:scraper/s-1";
    private static final String SOURCE_ROLE = "arn:aws:iam::000000000000:role/Source";
    private static final String TARGET_ROLE = "arn:aws:iam::000000000000:role/Target";
    /** The service-linked role of scraper {@code s-1}, which its managed exporter reads as. */
    private static final String SERVICE_ROLE = "arn:aws:iam::000000000000:role/aws-service-role/"
            + "scraper.aps.amazonaws.com/AWSServiceRoleForAmazonPrometheusScraper_s-1";
    private static final List<IamAuthorizedActions.ExporterGrant> KAFKA_GRANTS =
            IamAuthorizedActions.exporterGrants("kafkaConfiguration");
    private static final RedpandaManager.SiblingBroker BROKER =
            new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.4");
    private static final String FLOCI = "http://floci:4566";
    private static final Instant MINTED = Instant.parse("2026-12-21T08:00:00Z");
    private static final long SESSION_SECONDS = 21600;
    private static final String VPC_NETWORK = "floci-aws-vpc-000000000000-eu-west-1-vpc-1";
    private static final String DATASET = "arn:aws:cloudwatch:eu-west-1:000000000000:dataset/default";
    private static final String KAFKA_CLUSTER = "arn:aws:kafka:eu-west-1:000000000000:cluster/orders/abcd-1";
    private static final String SCRAPER_ROLE = "arn:aws:iam::000000000000:role/aws-service-role/"
            + "scraper.aps.amazonaws.com/AWSServiceRoleForAmazonPrometheusScraper_s-1";
    private static final String VPC_TARGETS = ScraperCollectorManager.VPC_TARGETS_AS_NAMED;
    private static final String BROKERS = "myTestCluster.123z8u.c2.kafka.eu-west-1.amazonaws.com";
    private static final String COLLECTOR = "10.0.1.30";

    @Test
    void theConfigurationWritesToTheWorkspaceOnFlociSignedInItsRegion() {
        String configuration = configuration("global:\n  scrape_interval: 30s\nscrape_configs:\n"
                + "  - job_name: pod_exporter\n    kubernetes_sd_configs:\n      - role: pod\n").orElseThrow();

        assertEquals("global:\n  scrape_interval: 30s\n  body_size_limit: 50MB\nscrape_configs:\n"
                + "- job_name: pod_exporter\n  kubernetes_sd_configs:\n  - role: pod\n"
                + "  follow_redirects: false\nremote_write:\n"
                + "- url: http://floci:4566/workspaces/ws-1/api/v1/remote_write\n  sigv4:\n    region: eu-west-1\n",
                configuration);
    }

    // Catches: a job left to follow redirects, as Prometheus does by default, which a target can use to send a scrape to
    // Floci's gateway: the configuration sets follow_redirects: false once in every job, over any false it had.
    @Test
    @SuppressWarnings("unchecked")
    void everyJobOfTheConfigurationFollowsNoRedirect() {
        String configuration = configuration("scrape_configs:\n"
                + "  - job_name: a\n    static_configs:\n      - targets: ['10.0.1.5:9100']\n"
                + "  - job_name: b\n    follow_redirects: false\n    static_configs:\n      - targets: ['10.0.1.6:9100']\n"
                + "  - job_name: c\n    follow_redirects: False\n").orElseThrow();

        Map<String, Object> parsed = new Yaml().load(configuration);
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) parsed.get("scrape_configs");
        assertEquals(3, jobs.size());
        for (Map<String, Object> job : jobs) {
            assertEquals(Boolean.FALSE, job.get("follow_redirects"), job.toString());
        }
        assertEquals(3, configuration.split("follow_redirects", -1).length - 1, configuration);
        assertFalse(configuration.contains("*") || configuration.contains("&"), configuration);
    }

    @Test
    void aRemoteWriteTheConfigurationHasIsReplaced() {
        String configuration = configuration("remote_write:\n  - url: http://elsewhere/write\n"
                + "scrape_configs: []\n").orElseThrow();

        assertFalse(configuration.contains("elsewhere"), configuration);
        assertTrue(configuration.startsWith("scrape_configs: []\nremote_write:\n"), configuration);
    }

    @Test
    void aScraperWritesToAnotherAccountsWorkspaceAsThatAccountsRoleAndScrapesAsItsOwn() {
        String writer = "arn:aws:iam::000000000000:role/writer";
        String source = "arn:aws:iam::000000000000:role/source";
        String otherWorkspace = WORKSPACE.replace("000000000000", "111111111111");
        String otherWriter = writer.replace("000000000000", "111111111111");
        assertEquals(Optional.empty(),
                ScraperCollectorManager.crossAccountRefusal("000000000000", "workspace", WORKSPACE, writer, source));
        // The user guide's cross-account setup: the source role is the scraper's account's, the target role the
        // workspace's.
        assertEquals(Optional.empty(), ScraperCollectorManager.crossAccountRefusal("000000000000", "workspace",
                otherWorkspace, otherWriter, source));

        assertEquals(Optional.of("The workspace " + otherWorkspace + " is not in the account of the role " + writer
                + " the scraper writes as: Floci does not write to another account's workspace yet."),
                ScraperCollectorManager.crossAccountRefusal("000000000000", "workspace", otherWorkspace, writer,
                        source));
        String otherDataset = "arn:aws:cloudwatch:eu-west-1:111111111111:dataset/default";
        assertEquals(Optional.of("The dataset " + otherDataset + " is not in the account of the role " + writer
                + " the scraper writes as: Floci does not write to another account's dataset yet."),
                ScraperCollectorManager.crossAccountRefusal("000000000000", "dataset", otherDataset, writer, source));
        String otherSource = source.replace("000000000000", "111111111111");
        assertEquals(Optional.of("The role " + otherSource + " is not in account 000000000000: a role can only be"
                + " passed to a service of its own account."),
                ScraperCollectorManager.crossAccountRefusal("000000000000", "workspace", otherWorkspace, otherWriter,
                        otherSource));

        String otherDomain = "arn:aws:es:eu-west-1:111111111111:domain/metrics";
        assertEquals(Optional.of("The OpenSearch Service domain " + otherDomain + " is not in account 000000000000:"
                + " Floci collects only from the scraper's own account."),
                ScraperCollectorManager.otherAccount("000000000000", "OpenSearch Service domain", otherDomain));
    }

    @Test
    void aWorkspaceWithACustomerManagedKeyTakesAScraperOnlyWithItsSourceAndTargetRolesInOneAccount() {
        String key = "arn:aws:kms:eu-west-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        Optional<String> refusal = Optional.of("Workspaces created with customer managed keys cannot use AWS managed"
                + " collectors for ingestion: give the scraper a role configuration with both the source and target"
                + " set to the same account.");

        assertEquals(Optional.empty(), ScraperCollectorManager.customerKeyRefusal(key, SOURCE_ROLE, TARGET_ROLE));
        assertEquals(Optional.empty(), ScraperCollectorManager.customerKeyRefusal(null, null, null));
        // The collector AWS manages, as the scraper's service-linked role, or with only one of the two roles.
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, null, null));
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, SOURCE_ROLE, null));
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, null, TARGET_ROLE));
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, SOURCE_ROLE,
                TARGET_ROLE.replace("000000000000", "111111111111")));
        assertEquals(refusal, ScraperCollectorManager.customerKeyRefusal(key, SOURCE_ROLE,
                TARGET_ROLE.replace("arn:aws:", "arn:aws-cn:")));
        assertTrue(refusal.get().length() <= 256, refusal.get());
    }

    @Test
    void eachRolesSessionIsOfThatRolesOwnAccount() {
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED);
        Scraper scraper = scraper("s-1");
        String target = "arn:aws:iam::111111111111:role/writer";
        String source = "arn:aws:iam::000000000000:role/source";
        scraper.setRoleConfiguration("{\"sourceRoleArn\": \"" + source + "\", \"targetRoleArn\": \"" + target + "\"}");
        EcsTaskRoleCredentials sessions = rotatingSessions();
        ScraperCollectorManager manager = renewingManager(Mockito.mock(ContainerLifecycleManager.class),
                Mockito.mock(ContainerCredentialsEndpoint.class), clock, scraper, null, null, null, sessions);

        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", false, false);

        // The role it writes as is the workspace's account's, as in the user guide's cross-account setup.
        verify(sessions).issue(Mockito.eq(scraper.getArn() + "#writer#" + target), Mockito.eq(target),
                Mockito.eq("111111111111"), Mockito.eq("s-1"), anyString(), Mockito.any(), Mockito.eq(MINTED));
        verify(sessions, never()).issue(anyString(), Mockito.eq(target), Mockito.eq("000000000000"), anyString(),
                Mockito.any(), Mockito.any(), Mockito.any());
    }

    @Test
    void aRunningCollectorsNextSessionsAreIssuedOnlyWhileItsRolesStillLetItActAsThem() {
        Roles roles = new Roles();
        EcsTaskRoleCredentials sessions = rotatingSessions();
        Scraper scraper = scraper("s-1");
        scraper.setRoleConfiguration("{\"sourceRoleArn\": \"" + SOURCE_ROLE + "\", \"targetRoleArn\": \""
                + TARGET_ROLE + "\"}");
        ScraperCollectorManager manager = new ScraperCollectorManager(null,
                Mockito.mock(ContainerLifecycleManager.class), roles.config, null, null, null, null, sessions,
                Mockito.mock(ContainerCredentialsEndpoint.class), null, null, null, null, null, null, roles.service,
                roles.access, Mockito.mock(RoleResourceAccessAuthorizer.class), Clock.fixed(MINTED, ZoneOffset.UTC));

        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", false, false);

        // The check each of its sessions after the first is minted under, the endpoint's included.
        ArgumentCaptor<BooleanSupplier> renewable = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(sessions).issue(Mockito.eq(scraper.getArn() + "#writer#" + TARGET_ROLE), Mockito.eq(TARGET_ROLE),
                Mockito.eq("000000000000"), Mockito.eq("s-1"), anyString(), renewable.capture(), Mockito.eq(MINTED));
        when(roles.service.refusal(SOURCE_ROLE, "000000000000", "scraper.aps.amazonaws.com", scraper.getArn(),
                List.of())).thenReturn(Optional.of("The role " + SOURCE_ROLE + " does not trust it."));
        List<String> messages = LogCapture.formattedFromThisThread(ScraperCollectorManager.class,
                () -> assertFalse(renewable.getValue().getAsBoolean()));
        assertTrue(messages.contains("AMP scraper s-1 is not issued its roles' next sessions: The role "
                + SOURCE_ROLE + " does not trust it."), messages.toString());
        when(roles.service.refusal(SOURCE_ROLE, "000000000000", "scraper.aps.amazonaws.com", scraper.getArn(),
                List.of())).thenReturn(Optional.empty());
        when(roles.access.refusal(Mockito.eq(SOURCE_ROLE), anyString(), Mockito.eq(TARGET_ROLE),
                Mockito.eq("eu-west-1"), Mockito.any())).thenReturn(Optional.of("not authorized"));
        assertFalse(renewable.getValue().getAsBoolean());
        when(roles.access.refusal(Mockito.eq(SOURCE_ROLE), anyString(), Mockito.eq(TARGET_ROLE),
                Mockito.eq("eu-west-1"), Mockito.any())).thenReturn(Optional.empty());
        assertTrue(renewable.getValue().getAsBoolean());
    }

    @Test
    void aScraperScrapesAsARoleThatTrustsAmpsScraperPrincipalForIt() {
        Roles roles = new Roles();
        when(roles.service.refusal(SOURCE_ROLE, "000000000000", "scraper.aps.amazonaws.com", SCRAPER_ARN, List.of()))
                .thenReturn(Optional.of("The role " + SOURCE_ROLE + " does not trust scraper.aps.amazonaws.com."));

        assertEquals(Optional.of("The role " + SOURCE_ROLE + " does not trust scraper.aps.amazonaws.com."),
                roles.manager.roleRefusal("000000000000", "eu-west-1", scraper(), SOURCE_ROLE, TARGET_ROLE));
        verifyNoInteractions(roles.access);
    }

    @Test
    void aScraperWritesAsItsTargetRoleOnlyAsItsSourceRoleMayAssumeItForTheScraper() {
        Roles roles = new Roles();
        when(roles.service.refusal(SOURCE_ROLE, "000000000000", "scraper.aps.amazonaws.com", SCRAPER_ARN, List.of()))
                .thenReturn(Optional.empty());
        IamAuthorizedActions.ResourceRequest request = IamAuthorizedActions.requestFor(SCRAPER_ARN).orElseThrow();
        Map<String, List<String>> keys = Map.of(request.keys().keySet().iterator().next(), List.of(SCRAPER_ARN));
        when(roles.access.refusal(SOURCE_ROLE, request.action(), TARGET_ROLE, "eu-west-1", keys))
                .thenReturn(Optional.of("not authorized"));

        assertEquals(1, request.keys().size());
        assertEquals(Optional.of("not authorized"),
                roles.manager.roleRefusal("000000000000", "eu-west-1", scraper(), SOURCE_ROLE, TARGET_ROLE));
        assertEquals(Optional.empty(),
                roles.manager.roleRefusal("000000000000", "eu-west-1", scraper(), SOURCE_ROLE, null));
    }

    @Test
    void withoutIamEnforcedAScrapersRolesAreNotDecided() {
        Roles roles = new Roles();
        when(roles.config.services().iam().enforcementEnabled()).thenReturn(false);

        assertEquals(Optional.empty(),
                roles.manager.roleRefusal("000000000000", "eu-west-1", scraper(), SOURCE_ROLE, TARGET_ROLE));
        verifyNoInteractions(roles.service, roles.access);
    }

    /** A manager deciding a scraper's roles under IAM enforcement, by the authorizers it holds. */
    private static final class Roles {
        final EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        final ServiceRoleAuthorizer service = Mockito.mock(ServiceRoleAuthorizer.class);
        final RoleAssumptionAuthorizer access = Mockito.mock(RoleAssumptionAuthorizer.class);
        final ScraperCollectorManager manager;

        Roles() {
            when(config.services().iam().enforcementEnabled()).thenReturn(true);
            manager = new ScraperCollectorManager(null, Mockito.mock(ContainerLifecycleManager.class), config, null,
                    null, null, null, null, null, null, null, null, null, null, null, service, access,
                    Mockito.mock(RoleResourceAccessAuthorizer.class));
        }
    }

    private static Scraper scraper() {
        Scraper scraper = new Scraper();
        scraper.setArn(SCRAPER_ARN);
        return scraper;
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

    // Catches: a CloudWatch writer session whose policy names every resource, or no Region, so it may put metric data
    // beside its dataset, or in any Region.
    @Test
    void aCloudWatchWriterSessionMayOnlyPutMetricDataOnItsDatasetInThatRegion() {
        String dataset = "arn:aws:cloudwatch:ap-south-1:000000000000:dataset/default";
        JsonNode policy = JSON.readTree(ScraperCollectorManager.writerPolicy(true, dataset));

        assertEquals("2012-10-17", policy.path("Version").asString());
        assertEquals(1, policy.path("Statement").size());
        JsonNode statement = policy.path("Statement").get(0);
        assertEquals("Allow", statement.path("Effect").asString());
        assertEquals("cloudwatch:PutMetricData", statement.path("Action").asString());
        assertEquals(dataset, statement.path("Resource").asString());
        assertEquals(JSON.readTree("{\"StringEquals\": {\"aws:RequestedRegion\": \"ap-south-1\"}}"),
                statement.path("Condition"));
        assertEquals(4, statement.size(), statement::toString);
        assertEquals(ScraperCollectorManager.remoteWriteOnly(WORKSPACE),
                ScraperCollectorManager.writerPolicy(false, WORKSPACE));
    }

    @Test
    void withFlociInAContainerTheAgentIsOnNoSharedNetworkGetsNoFlociDnsPublishesNothingAndListensOnItsLoopback() {
        ContainerBuilder.Builder agent = agentBuilt(true);

        verify(agent, never()).withDockerNetwork(any());
        verify(agent, never()).withNetworkMode(anyString());
        verify(agent, never()).withEmbeddedDns();
        verify(agent, never()).withHostDockerInternalOnLinux();
        verify(agent).withExtraHost(ScraperCollectorManager.API_SERVER_HOST, "10.0.1.20");
        verify(agent).withCmd(List.of("--agent", "--config.file=/" + ScraperCollectorManager.CONFIG_FILE,
                "--log.format=json", "--log.level=debug", "--web.listen-address=127.0.0.1:9090"));
        verifyNoPublish(agent);
        verifyOnlyFileCredentials(agent);
    }

    @Test
    void nativelyTheAgentIsOnNoSharedNetworkAndReachesFlociAtTheDockerHost() {
        ContainerBuilder.Builder agent = agentBuilt(false);

        verify(agent, never()).withDockerNetwork(any());
        verify(agent, never()).withNetworkMode(anyString());
        verify(agent).withHostDockerInternalOnLinux();
        verify(agent).withEmbeddedDns();
        verify(agent).withCmd(List.of("--agent", "--config.file=/" + ScraperCollectorManager.CONFIG_FILE,
                "--log.format=json", "--log.level=debug", "--web.listen-address=127.0.0.1:9090"));
        verifyNoPublish(agent);
        verifyOnlyFileCredentials(agent);
    }

    @Test
    void theAgentLeavesTheNetworkItWasCreatedOnAndWritesToFlocisAddressOnItsVpcNetwork() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.networksOf("c-1")).thenReturn(Map.of("bridge", new ContainerNetwork(),
                VPC_NETWORK, new ContainerNetwork()));
        when(docker.disconnectFromNetwork("c-1", "bridge")).thenReturn(true);
        BackendNetworks networks = Mockito.mock(BackendNetworks.class);
        when(networks.flociAddressOn(VPC_NETWORK)).thenReturn(Optional.of("10.0.0.2"));
        ContainerReachableEndpoint floci = Mockito.mock(ContainerReachableEndpoint.class);
        when(floci.port()).thenReturn(4566);

        String base = manager(docker, floci, networks).vpcNetworkOnly("c-1", Set.of("bridge"), true).flociBaseUrl();

        assertEquals("http://10.0.0.2:4566", base);
        verify(docker).disconnectFromNetwork("c-1", "bridge");
        verify(docker, never()).disconnectFromNetwork("c-1", VPC_NETWORK);
        verify(floci, never()).baseUrl(Mockito.anyBoolean());
        assertTrue(configuration("scrape_configs: []\n", base).orElseThrow()
                .contains("url: http://10.0.0.2:4566/workspaces/ws-1/api/v1/remote_write"));
    }

    @Test
    void nativelyTheAgentLeavesItsCreatedNetworkAndWritesToTheDockerHost() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.networksOf("c-1")).thenReturn(Map.of("bridge", new ContainerNetwork(),
                VPC_NETWORK, new ContainerNetwork()));
        when(docker.disconnectFromNetwork("c-1", "bridge")).thenReturn(true);
        BackendNetworks networks = Mockito.mock(BackendNetworks.class);
        ContainerReachableEndpoint floci = Mockito.mock(ContainerReachableEndpoint.class);
        when(floci.baseUrl(false)).thenReturn("http://host.docker.internal:4566");

        String base = manager(docker, floci, networks).vpcNetworkOnly("c-1", Set.of("bridge"), false).flociBaseUrl();

        assertEquals("http://host.docker.internal:4566", base);
        verify(docker).disconnectFromNetwork("c-1", "bridge");
        verify(networks, never()).flociAddressOn(anyString());
    }

    @Test
    void withoutFlociOnItsVpcNetworkTheCollectorIsNotStarted() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.networksOf("c-1")).thenReturn(Map.of("bridge", new ContainerNetwork(),
                VPC_NETWORK, new ContainerNetwork()));
        when(docker.disconnectFromNetwork("c-1", "bridge")).thenReturn(true);
        BackendNetworks networks = Mockito.mock(BackendNetworks.class);
        when(networks.flociAddressOn(VPC_NETWORK)).thenReturn(Optional.empty());
        ContainerReachableEndpoint floci = Mockito.mock(ContainerReachableEndpoint.class);
        ScraperCollectorManager manager = manager(docker, floci, networks);

        ScraperCollectorManager.OffItsVpcNetwork refused = assertThrows(
                ScraperCollectorManager.OffItsVpcNetwork.class,
                () -> manager.vpcNetworkOnly("c-1", Set.of("bridge"), true));

        assertTrue(refused.getMessage().contains(VPC_NETWORK) && refused.getMessage().contains("not started"),
                refused.getMessage());
        verify(floci, never()).baseUrl(Mockito.anyBoolean());
        verify(floci, never()).baseUrl();
    }

    @Test
    void aCollectorDockerKeepsOnAnotherNetworkIsNotStarted() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.networksOf("c-1")).thenReturn(Map.of("bridge", new ContainerNetwork(),
                VPC_NETWORK, new ContainerNetwork()));
        when(docker.disconnectFromNetwork("c-1", "bridge")).thenReturn(false);
        BackendNetworks networks = Mockito.mock(BackendNetworks.class);
        ScraperCollectorManager manager = manager(docker, Mockito.mock(ContainerReachableEndpoint.class), networks);

        ScraperCollectorManager.OffItsVpcNetwork refused = assertThrows(
                ScraperCollectorManager.OffItsVpcNetwork.class,
                () -> manager.vpcNetworkOnly("c-1", Set.of("bridge"), true));

        assertTrue(refused.getMessage().contains("bridge"), refused.getMessage());
        verify(networks, never()).flociAddressOn(anyString());
    }

    @Test
    void aCollectorOnNoVpcNetworkOrOnTwoIsNotStarted() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.networksOf("c-1")).thenReturn(Map.of("bridge", new ContainerNetwork()),
                Map.of("bridge", new ContainerNetwork(), VPC_NETWORK, new ContainerNetwork(),
                        "floci-shared", new ContainerNetwork()));
        ScraperCollectorManager manager = manager(docker, Mockito.mock(ContainerReachableEndpoint.class),
                Mockito.mock(BackendNetworks.class));

        assertThrows(ScraperCollectorManager.OffItsVpcNetwork.class,
                () -> manager.vpcNetworkOnly("c-1", Set.of("bridge"), true));
        assertThrows(ScraperCollectorManager.OffItsVpcNetwork.class,
                () -> manager.vpcNetworkOnly("c-1", Set.of("bridge"), true));
        verify(docker, never()).disconnectFromNetwork(anyString(), anyString());
    }

    @Test
    void theDefaultConfigurationStaysInItsCluster() throws Exception {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("aws/aps-default-scraper-configuration.json")) {
            String yaml = JSON.readTree(in).path("configuration").asString();

            assertEquals(Optional.empty(), refusal(yaml));
        }
    }

    @Test
    void onlyKubernetesDiscoveryInItsOwnClusterIsTaken() {
        assertEquals(Optional.empty(), refusal(job("kubernetes_sd_configs:\n      - role: pod\n")));
        assertEquals(Optional.empty(), refusal(job("kubernetes_sd_configs:\n      - role: node\n"
                + "        api_server: https://kubernetes.default.svc:443\n")));
        for (String discovery : List.of("ec2_sd_configs", "http_sd_configs", "file_sd_configs", "dns_sd_configs",
                "consul_sd_configs")) {
            Optional<String> refused = refusal(job(discovery + ":\n      - {}\n"));
            assertTrue(refused.orElseThrow().contains("uses " + discovery), refused.toString());
        }
        assertTrue(refusal(job("kubernetes_sd_configs:\n      - role: pod\n"
                + "        api_server: https://10.0.9.9:6443\n")).orElseThrow().contains("https://10.0.9.9:6443"));
        assertTrue(refusal(job("kubernetes_sd_configs:\n      - role: pod\n"
                + "        kubeconfig_file: /root/.kube/config\n")).orElseThrow().contains("kubeconfig_file"));
    }

    // Catches: a VPC source's refusal that names an EKS cluster it does not have, or an EKS source's that loses its
    // cluster. The limits are the same for both but for dns_sd_configs, which only a VPC source may use.
    @Test
    void aScopeRefusalNamesTheClusterOfAnEksSourceAndTheVpcOfAVpcSource() {
        String discovery = job("dns_sd_configs:\n      - names: [broker.internal]\n");
        String ec2Discovery = job("ec2_sd_configs:\n      - {}\n");
        String apiServer = job("kubernetes_sd_configs:\n      - role: pod\n"
                + "        api_server: https://10.0.9.9:6443\n");
        String kubeconfig = job("kubernetes_sd_configs:\n      - role: pod\n"
                + "        kubeconfig_file: /root/.kube/config\n");

        assertEquals(Optional.of("The scrape job j uses dns_sd_configs: an AWS managed collector discovers targets"
                + " with kubernetes_sd_configs only, in its own Amazon EKS cluster."), refusal(discovery));
        assertEquals(Optional.of("The scrape job j discovers through the API server https://10.0.9.9:6443: an AWS"
                + " managed collector discovers in its own Amazon EKS cluster, at kubernetes.default.svc."),
                refusal(apiServer));
        assertEquals(Optional.of("The scrape job j names a kubeconfig_file: an AWS managed collector discovers in its"
                + " own Amazon EKS cluster, at kubernetes.default.svc."), refusal(kubeconfig));

        assertEquals(Optional.of("The scrape job j uses ec2_sd_configs: an AWS managed collector discovers targets"
                + " with kubernetes_sd_configs and dns_sd_configs only, in the scraper's VPC, the VPC of its subnets."),
                vpcRefusal(ec2Discovery));
        assertEquals(Optional.of("The scrape job j discovers through the API server https://10.0.9.9:6443: an AWS"
                + " managed collector discovers in the scraper's VPC, the VPC of its subnets."), vpcRefusal(apiServer));
        assertEquals(Optional.of("The scrape job j names a kubeconfig_file: an AWS managed collector discovers in the"
                + " scraper's VPC, the VPC of its subnets."), vpcRefusal(kubeconfig));
        for (String reason : List.of(vpcRefusal(ec2Discovery).orElseThrow(), vpcRefusal(apiServer).orElseThrow(),
                vpcRefusal(kubeconfig).orElseThrow())) {
            assertFalse(reason.contains("EKS") || reason.contains(ScraperCollectorManager.API_SERVER_HOST), reason);
        }
    }

    // Catches: a VPC source's dns_sd_configs refused, which the Amazon MSK user guide gives a scraper of a VPC: the
    // cluster's DNS name or a broker's, type A, on port 11001 or 11002, and an EKS source's taking it.
    @Test
    void aVpcSourceTakesTheMskGuidesDnsDiscoveryAndAnEksSourceDoesNot() {
        String cluster = "myTestCluster.123z8u.c2.kafka.us-east-1.amazonaws.com";
        for (String name : List.of(cluster, "b-1." + cluster, cluster + ".", "B-2." + cluster.toUpperCase(Locale.ROOT),
                "b-1.c.123z8u.c1.kafka.cn-north-1.amazonaws.com.cn", "c.123z8u.c1.kafka.eu-west-1.amazonaws.com")) {
            String dns = job("dns_sd_configs:\n      - names: ['" + name + "']\n        type: A\n        port: 11002\n");

            assertEquals(Optional.empty(), vpcRefusal(dns), name);
        }
        assertEquals(Optional.empty(), vpcRefusal(job("dns_sd_configs:\n      - names: ['" + cluster + "', 'b-1."
                + cluster + "']\n        type: A\n        port: 11001\n")));
        assertEquals(Optional.of("The scrape job j uses dns_sd_configs: an AWS managed collector discovers targets"
                + " with kubernetes_sd_configs only, in its own Amazon EKS cluster."),
                refusal(job("dns_sd_configs:\n      - names: ['" + cluster + "']\n        type: A\n")));
        Scraper eks = scraperConfigured(job("dns_sd_configs:\n      - names: ['" + cluster + "']\n        type: A\n"));
        eks.setSource("{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER_ARN + "\"}}");
        assertTrue(ScraperCollectorManager.configurationRefusal(eks).orElseThrow().contains("uses dns_sd_configs"));
    }

    // Catches: a VPC source's dns_sd_configs that discovers by a name Floci answers for no Amazon MSK cluster, such as
    // Floci's own names or a host's, or by a record type other than A, which Floci does not answer.
    @Test
    void aVpcSourceRefusesDnsDiscoveryOfAnythingButAnMskClusterOrBrokerByItsARecords() {
        String cluster = "myTestCluster.123z8u.c2.kafka.us-east-1.amazonaws.com";
        for (String name : List.of("broker.internal", "localhost", "169.254.169.254", "host.docker.internal",
                "localhost.floci.io", "kafka.us-east-1.amazonaws.com", ".kafka.us-east-1.amazonaws.com",
                "b-1.c.kafka.us-east-1.amazonaws.com.evil.example", "b-1.c.kafka.us-east-1.evil.example",
                "b-1.c.kafka.us-east-1.amazonaws.com.cn", "c.kafka.kafka.us-east-1.amazonaws.com",
                "b-1.c.kafka.us-east-1.amazonaws.com\\.evil.example")) {
            Optional<String> refused = vpcRefusal(job("dns_sd_configs:\n      - names: ['" + name
                    + "']\n        type: A\n"));

            assertTrue(refused.orElseThrow().startsWith("The scrape job j uses dns_sd_configs with the name " + name),
                    name + " " + refused);
        }
        assertTrue(vpcRefusal(job("dns_sd_configs:\n      - names: ['" + cluster + "', 'broker.internal']\n"
                + "        type: A\n")).orElseThrow().contains("the name broker.internal"));
        for (String type : List.of("type: SRV\n", "type: MX\n", "type: AAAA\n", "")) {
            Optional<String> refused = vpcRefusal(job("dns_sd_configs:\n      - names: ['" + cluster + "']\n        "
                    + type));

            assertTrue(refused.orElseThrow().startsWith("The scrape job j uses dns_sd_configs of type "),
                    type + " " + refused);
        }
        assertEquals("The scrape job j uses dns_sd_configs of type SRV, the default: an AWS managed collector of a VPC"
                + " finds Amazon MSK brokers by their A records, type: A.",
                vpcRefusal(job("dns_sd_configs:\n      - names: ['" + cluster + "']\n")).orElseThrow());
        for (String names : List.of("", "        names: []\n", "        names: " + cluster + "\n",
                "        names: [[x]]\n")) {
            assertTrue(vpcRefusal(job("dns_sd_configs:\n      - type: A\n" + names)).isPresent(), names);
        }
    }

    @Test
    void staticTargetsAreIpAddressesOrTheApiServer() {
        assertEquals(Optional.empty(), refusal(job("static_configs:\n      - targets: ['10.0.1.5:9100', '10.0.1.6',"
                + " '[fd00::1]:9100', 'kubernetes.default.svc:443']\n")));
        for (String target : List.of("db.internal:5432", "localhost:9090", "example.com", "10.0.1.300:80")) {
            Optional<String> refused = refusal(job("static_configs:\n      - targets: ['" + target + "']\n"));
            assertTrue(refused.orElseThrow().contains("targets " + target), refused.toString());
        }
    }

    @Test
    void aJobReadsNoFileButTheClustersServiceAccountTokenAndCa() {
        assertEquals(Optional.empty(), refusal(job("kubernetes_sd_configs: [{role: pod}]\n"
                + "    authorization: {credentials_file: /var/run/secrets/kubernetes.io/serviceaccount/token}\n"
                + "    bearer_token_file: /var/run/secrets/kubernetes.io/serviceaccount/token\n"
                + "    tls_config: {ca_file: /var/run/secrets/kubernetes.io/serviceaccount/ca.crt}\n")));
        for (String reads : List.of(
                "authorization: {credentials_file: /etc/floci/credentials.json}",
                "bearer_token_file: /etc/floci/credentials.json",
                "basic_auth: {username: u, password_file: /etc/floci/aws-config}",
                "oauth2: {client_id: c, client_secret_file: /etc/passwd, token_url: 'http://10.0.0.9/'}",
                "tls_config: {key_file: /etc/floci/credentials.json}",
                "http_headers: {X-Leak: {files: [/etc/floci/credentials.json]}}")) {
            Optional<String> refused = refusal(job("kubernetes_sd_configs: [{role: pod}]\n    " + reads + "\n"));
            assertTrue(refused.orElseThrow().contains("reads the file"), reads + " -> " + refused);
        }
    }

    @Test
    void scrapeConfigFilesAreRefused() {
        Optional<String> included = refusal("scrape_config_files: [/etc/floci/credentials.json]\n"
                + "scrape_configs: []\n");
        assertTrue(included.orElseThrow().contains("scrape_config_files"), included.toString());
        assertEquals(Optional.of(ScraperCollectorManager.NOT_A_MAPPING), refusal("- not\n- a mapping\n"));
    }

    // The configuration is read as Prometheus's parser reads it before its scope is checked, as an alert manager
    // definition is (ApsAlertManagerDefinitionRules.requireRead).

    @Test
    void anEncodedTokenFileKeyIsRefused() {
        // Prometheus decodes the !!binary key to bearer_token_file, and would send the session file as the token.
        Optional<String> refused = refusal(job("kubernetes_sd_configs: [{role: pod}]\n"
                + "    !!binary YmVhcmVyX3Rva2VuX2ZpbGU=: /etc/floci/credentials.json\n"));

        assertEquals(Optional.of("The tag tag:yaml.org,2002:binary is not supported in the scrape configuration."),
                refused);
    }

    @Test
    void aTaggedValueIsRefused() {
        Optional<String> refused = refusal(job("kubernetes_sd_configs: [{role: pod}]\n"
                + "    bearer_token_file: !!binary L2V0Yy9mbG9jaS9jcmVkZW50aWFscy5qc29u\n"));

        assertTrue(refused.orElseThrow().startsWith("The tag tag:yaml.org,2002:binary is not supported"),
                refused.toString());
    }

    @Test
    void aKeyThatIsNotTextIsRefused() {
        Optional<String> refused = refusal(job("kubernetes_sd_configs: [{role: pod}]\n"
                + "    ? [bearer_token_file]\n    : /etc/floci/credentials.json\n"));

        assertEquals(Optional.of("A key in the scrape configuration is not text."), refused);
    }

    @Test
    void aMemberGivenTwiceIsRefused() {
        // One parser may take the first scrape_configs, another the last: the checked one need not be the one run.
        Optional<String> refused = refusal("scrape_configs: []\n"
                + "scrape_configs:\n  - job_name: second\n    ec2_sd_configs: [{region: eu-west-1}]\n");

        assertEquals(Optional.of("scrape_configs is set twice in one mapping of the scrape configuration."), refused);
    }

    @Test
    void theMergeKeyIsRefused() {
        Optional<String> refused = refusal("base: &base\n  ec2_sd_configs: [{region: eu-west-1}]\n"
                + "scrape_configs:\n  - job_name: hidden\n    <<: *base\n");

        assertEquals(Optional.of("The merge key << is not supported in the scrape configuration."), refused);
    }

    @Test
    void aDocumentFlociCannotReadInFullIsRefused() {
        for (String unreadable : List.of("global: [unclosed\n", "scrape_configs: []\n---\nscrape_configs: []\n")) {
            assertEquals(Optional.of(ScraperCollectorManager.UNREADABLE), refusal(unreadable), unreadable);
        }
        Scraper notUtf8 = new Scraper();
        notUtf8.setConfigurationBlob(Base64.getEncoder().encodeToString(new byte[] {(byte) 0xff, (byte) 0xfe}));
        assertEquals(Optional.of(ScraperCollectorManager.UNREADABLE),
                ScraperCollectorManager.configurationRefusal(notUtf8));
    }

    // A CloudWatch collector runs on its VPC network alone, as the agent does.

    @Test
    void withFlociInAContainerACloudWatchCollectorIsOnNoSharedNetworkGetsNoFlociDnsAndPublishesNothing() {
        ContainerBuilder.Builder collector = built(true, true);

        verify(collector, never()).withDockerNetwork(any());
        verify(collector, never()).withNetworkMode(anyString());
        verify(collector, never()).withEmbeddedDns();
        verify(collector, never()).withHostDockerInternalOnLinux();
        // No link-local address, which the container credentials endpoint's proxy would be reached from.
        verify(collector, never()).withLinkLocalIp(anyString());
        verify(collector).withExtraHost(ScraperCollectorManager.API_SERVER_HOST, "10.0.1.20");
        verify(collector).withCmd(List.of("--config=/" + CloudWatchCollector.CONFIG_FILE));
        verifyNoPublish(collector);
        // Its session is handed to it apart, not through the agent's credential_process.
        assertEquals(Set.of("KUBERNETES_SERVICE_HOST", "KUBERNETES_SERVICE_PORT", "SSL_CERT_DIR"), envNames(collector));
    }

    @Test
    void nativelyACloudWatchCollectorIsOnNoSharedNetworkAndReachesFlociAtTheDockerHost() {
        ContainerBuilder.Builder collector = built(true, false);

        verify(collector, never()).withDockerNetwork(any());
        verify(collector, never()).withNetworkMode(anyString());
        verify(collector, never()).withLinkLocalIp(anyString());
        verify(collector).withHostDockerInternalOnLinux();
        verify(collector).withEmbeddedDns();
        verify(collector).withCmd(List.of("--config=/" + CloudWatchCollector.CONFIG_FILE));
        verifyNoPublish(collector);
    }

    @Test
    void aCloudWatchCollectorLeavesTheNetworkItWasCreatedOnAndExportsToFlocisAddressOnItsVpcNetwork() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.networksOf("c-1")).thenReturn(Map.of("bridge", new ContainerNetwork(),
                VPC_NETWORK, new ContainerNetwork()));
        when(docker.disconnectFromNetwork("c-1", "bridge")).thenReturn(true);
        BackendNetworks networks = Mockito.mock(BackendNetworks.class);
        when(networks.flociAddressOn(VPC_NETWORK)).thenReturn(Optional.of("10.0.0.2"));
        ContainerReachableEndpoint floci = Mockito.mock(ContainerReachableEndpoint.class);
        when(floci.port()).thenReturn(4566);

        String base = manager(docker, floci, networks).vpcNetworkOnly("c-1", Set.of("bridge"), true).flociBaseUrl();

        verify(docker).disconnectFromNetwork("c-1", "bridge");
        verify(floci, never()).baseUrl(Mockito.anyBoolean());
        assertEquals("http://10.0.0.2:4566/v1/metrics", metricsEndpoint(ScraperCollectorManager.collectorConfiguration(
                scraperConfigured("scrape_configs: []\n"), true, DATASET, "000000000000", "eu-west-1", base, null,
                Map.of(), null)));
    }

    // Catches: a CloudWatch collector's configuration, built apart from the agent's, that leaves a job following redirects.
    @Test
    @SuppressWarnings("unchecked")
    void everyJobOfACloudWatchCollectorsConfigurationFollowsNoRedirect() {
        String yaml = ScraperCollectorManager.collectorConfiguration(scraperConfigured("scrape_configs:\n"
                + "  - job_name: a\n    static_configs:\n      - targets: ['10.0.1.5:9100']\n"
                + "  - job_name: b\n    follow_redirects: false\n"), true, DATASET, "000000000000", "eu-west-1",
                "http://10.0.0.2:4566", null, Map.of(), null);

        Map<String, Object> collector = new Yaml().load(yaml);
        Map<String, Object> receivers = (Map<String, Object>) collector.get("receivers");
        Map<String, Object> prometheus = (Map<String, Object>) receivers.get("prometheus");
        Map<String, Object> config = (Map<String, Object>) prometheus.get("config");
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) config.get("scrape_configs");
        assertEquals(2, jobs.size());
        for (Map<String, Object> job : jobs) {
            assertEquals(Boolean.FALSE, job.get("follow_redirects"), job.toString());
        }
    }

    @Test
    void aCloudWatchCollectorStartsOnItsVpcNetworkAloneHandedItsSessionAsKeysWithNoEndpointServed() {
        Start start = new Start("scrape_configs: []\n");

        assertEquals(Optional.empty(), start.run());

        // Created on no network of Floci's, then off the one Docker gave it, on its VPC's network alone.
        verify(start.spec, never()).withDockerNetwork(any());
        verify(start.spec, never()).withNetworkMode(anyString());
        verify(start.docker).disconnectFromNetwork("c-1", "bridge");
        verify(start.ec2).attachContainerToVpc("000000000000", "eu-west-1", "vpc-1", "subnet-1", "c-1", "10.0.1.30");
        // The writer's session, limited to PutMetricData, as keys; the endpoint is served on no network for it.
        verify(start.spec).withEnv("AWS_ACCESS_KEY_ID", "ASIAFIRST");
        verify(start.spec).withEnv("AWS_SESSION_TOKEN", "token");
        verify(start.spec, never()).withEnv(Mockito.eq(ContainerCredentialsEndpoint.RELATIVE_URI), anyString());
        verify(start.spec, never()).withLinkLocalIp(anyString());
        verify(start.endpoint, never()).serve(any(), anyString());
        verify(start.sessions, atLeastOnce()).issue(endsWith("#writer#" + start.scraper.getRoleArn()), anyString(),
                anyString(), anyString(), Mockito.eq(ScraperCollectorManager.putMetricDataOnly(DATASET)), any(),
                any());
        // It exports to Floci's address on the VPC network, and is copied no credential file.
        assertEquals(Set.of(CloudWatchCollector.CONFIG_FILE, ScraperCollectorManager.SERVICE_ACCOUNT + "/ca.crt",
                ScraperCollectorManager.SERVICE_ACCOUNT + "/token"), start.copied.keySet());
        assertEquals("http://10.0.0.2:4566/v1/metrics",
                metricsEndpoint(start.copied.get(CloudWatchCollector.CONFIG_FILE)));
        assertEquals("10.0.1.30", start.scraper.getCollectorAddress());
    }

    @Test
    void aCloudWatchScraperWithARefusedConfigurationIsRefusedBeforeAnyContainerStarts() {
        for (String refused : List.of(
                job("kubernetes_sd_configs: [{role: pod}]\n    bearer_token_file: /etc/passwd\n"),
                job("static_configs:\n      - targets: ['db.internal:5432']\n"))) {
            Start start = new Start(refused);

            Optional<String> reason = start.run();

            verify(start.docker, never()).createAndStart(any());
            verify(start.docker, never()).createAndStart(any(), Mockito.<Consumer<String>>any());
            Mockito.verifyNoInteractions(start.containers, start.sessions, start.endpoint);
            assertEquals(refusal(refused), reason);
            assertTrue(reason.orElseThrow().startsWith("The scrape job j "), reason.toString());
        }
    }

    // Catches: a scraper with a managed Kafka exporter started while collectors run on their VPC network alone, where
    // the exporter, in its collector's network namespace, would not reach its broker, on MSK's own network.
    @Test
    void aVpcSourceScraperWithAManagedKafkaExporterIsRefusedBeforeAnythingIsLookedUpMintedOrMade() {
        for (Start start : List.of(new Start("scrape_configs: []\n").ofAVpcSourceWithAKafkaExporter().toTheWorkspace(),
                new Start("scrape_configs: []\n").ofAVpcSourceWithAKafkaExporter())) {
            Optional<String> reason = start.run();

            verify(start.docker, never()).createAndStart(any());
            verify(start.docker, never()).createAndStart(any(), Mockito.<Consumer<String>>any());
            Mockito.verifyNoInteractions(start.containers, start.sessions, start.endpoint, start.ec2);
            assertEquals(Optional.of(ScraperCollectorManager.KAFKA_EXPORTER_REFUSED), reason);
        }
    }

    // Catches: an OpenSearch exporter pointed past the domain's own host, where the domain decides on its requests, or
    // a collector whose exporter runs before the domain's host knows it for one, or after it is gone.
    @Test
    void anOpenSearchExporterReadsItsDomainAtItsHostWhichKnowsItWhileItsCollectorRuns() {
        for (boolean cloudWatch : List.of(true, false)) {
            Start start = new Start("").ofAVpcSourceWithAnOpenSearchExporter();
            if (!cloudWatch) {
                start.toTheWorkspace();
            }
            Domain resolved = domain(1, "os-1");
            start.finds(resolved);

            assertEquals(Optional.empty(), start.run());

            verify(start.spec).withExtraHost(DOMAIN_HOST, "10.0.0.2");
            verify(start.exporterSpec).withNetworkMode("container:c-1");
            verify(start.exporterSpec).withCmd(List.of("--es.uri=http://" + DOMAIN_HOST + ":4566", "--es.all",
                    "--es.indices", "--es.indices_settings", "--es.shards", "--collector.clustersettings",
                    "--web.listen-address=127.0.0.1:9114"));
            assertEquals(List.of(true), start.knownAsTheExporterStarted);
            assertEquals(created(1), start.scraper.getOpenSearchDomainCreatedAt());
            assertTrue(start.manager.mayReach(resolved, COLLECTOR));
            assertFalse(start.manager.mayReach(domain(2, "os-1"), COLLECTOR), "created again under its name");
            assertFalse(start.manager.holds(DOMAIN_ARN, "10.0.1.31"), "another container's address");
            assertFalse(start.manager.holds(DOMAIN_ARN + "-2", COLLECTOR), "a domain the exporter does not read");

            start.stop();

            assertFalse(start.manager.holds(DOMAIN_ARN, COLLECTOR));
            assertFalse(start.manager.mayReach(resolved, COLLECTOR));
        }
    }

    // Catches: a collector whose hosts file names the domain at an address Floci is not at when it runs natively.
    @Test
    void withFlociOnTheHostTheDomainIsNamedAtTheDockerHost() {
        Map.of("http://host.docker.internal:4566", "host-gateway", "http://172.17.0.1:4566", "172.17.0.1",
                "http://[fd00::1]:4566", "fd00::1").forEach((baseUrl, address) -> {
                    Start start = new Start("").ofAVpcSourceWithAnOpenSearchExporter();
                    start.finds(domain(1, "os-1"));
                    when(start.networks.flociJoinsItsNetworks()).thenReturn(false);
                    when(start.floci.baseUrl(false)).thenReturn(baseUrl);

                    assertEquals(Optional.empty(), start.run());

                    verify(start.spec).withExtraHost(DOMAIN_HOST, address);
                });
    }

    // Catches: a collector on another network than the one its hosts file names Floci on, whose exporter's requests
    // would go to whatever has that address there.
    @Test
    void aCollectorOffTheNetworkItsDomainIsNamedOnIsNotStarted() {
        Start start = new Start("").ofAVpcSourceWithAnOpenSearchExporter();
        start.finds(domain(1, "os-1"));
        when(start.networks.flociAddressOn(VPC_NETWORK)).thenReturn(Optional.of("10.0.0.2"), Optional.of("10.9.0.2"));

        assertEquals(Optional.of("The collector joined a Docker network other than the one Floci serves its OpenSearch"
                + " domain on, so it is not started."), start.run());
        assertFalse(start.runs());
        assertEquals(List.of(), start.knownAsTheExporterStarted);
    }

    // Catches: a collector the domain's security groups take for a workload without groups, or for one whose container
    // is gone, whose address another may hold now.
    @Test
    void aCollectorWhoseExporterReadsADomainIsKnownByItsSecurityGroups() {
        Start start = new Start("").ofAVpcSourceWithAnOpenSearchExporter();
        start.scraper.setSource("{\"vpcConfiguration\": {\"subnetIds\": [\"subnet-1\"], \"securityGroupIds\":"
                + " [\"sg-collector\"]}}");
        when(start.ec2.describeSecurityGroups("eu-west-1", List.of("sg-collector"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-collector")));
        Domain resolved = domain(1, "os-1");
        start.finds(resolved);
        VpcNetworkOwner vpc = new VpcNetworkOwner("000000000000", "eu-west-1", "vpc-1");
        assertEquals(Optional.empty(), start.manager.peerAt(COLLECTOR, vpc), "nothing runs yet");
        assertEquals(Optional.empty(), start.run());

        assertEquals(Optional.of(new SecurityGroupPolicy.Peer(COLLECTOR, "000000000000", "vpc-1",
                Set.of("sg-collector"))), start.manager.peerAt(COLLECTOR, vpc));
        assertEquals(Optional.empty(), start.manager.peerAt("10.0.1.31", vpc));
        assertEquals(Optional.empty(), start.manager.peerAt(COLLECTOR,
                new VpcNetworkOwner("000000000000", "eu-west-1", "vpc-2")), "another VPC's address");
    }

    // Catches: a line for each request of each scrape a domain refuses, or a refusal nobody is told of.
    @Test
    void aDomainsRefusalIsLoggedOnceForTheScraperAndTheReason() {
        Start start = new Start("").ofAVpcSourceWithAnOpenSearchExporter();
        Domain resolved = domain(1, "os-1");
        start.finds(resolved);
        assertEquals(Optional.empty(), start.run());

        List<String> logged = LogCapture.formattedFromThisThread(ScraperCollectorManager.class, () -> {
            for (int scrape = 0; scrape < 3; scrape++) {
                start.manager.refused(resolved, COLLECTOR, 403);
                start.manager.refused(resolved, "10.0.1.31", 403);
                start.manager.refused(resolved, COLLECTOR, 401);
            }
        });

        String collectsNothing = "AMP scraper s-1 collects no metrics from OpenSearch domain " + DOMAIN_ARN + ": ";
        assertEquals(List.of(collectsNothing + "it answers the exporter 403, as a domain does whose access policy does"
                + " not allow everyone es:ESHttpGet", collectsNothing + "it answers the exporter 401, as fine-grained"
                + " access control does a request without credentials"), logged);
    }

    // Catches: a collector started with a writer session no session policy limits, which the keepRunning seams' pins
    // do not see, as start mints the sessions it starts a collector with itself.
    @Test
    void startIssuesTheWriterSessionLimitedToItsDestinationAndTheSourceSessionWithNoPolicy() {
        Start agent = new Start("scrape_configs: []\n").toTheWorkspace();
        Start cloudWatch = new Start("scrape_configs: []\n");

        assertEquals(Optional.empty(), agent.run());
        assertEquals(Optional.empty(), cloudWatch.run());

        for (Start start : List.of(agent, cloudWatch)) {
            String roleArn = start.scraper.getRoleArn();
            String policy = start == agent
                    ? ScraperCollectorManager.remoteWriteOnly(WORKSPACE)
                    : ScraperCollectorManager.putMetricDataOnly(DATASET);
            verify(start.sessions).issue(endsWith("#writer#" + roleArn), Mockito.eq(roleArn),
                    Mockito.eq("000000000000"), Mockito.eq("s-1"), Mockito.eq(policy), any(),
                    Mockito.eq(MINTED));
            verify(start.sessions).issue(endsWith("#source#" + roleArn), Mockito.eq(roleArn),
                    Mockito.eq("000000000000"), Mockito.eq("s-1"), Mockito.isNull(), any(),
                    Mockito.eq(MINTED));
            verify(start.sessions, Mockito.times(2)).issue(anyString(), anyString(), anyString(), anyString(), any(),
                    any(), any());
        }
    }

    // Catches: a CloudWatch collector started without keysHanded, which renew would leave running on keys past their
    // session's rotation, as it leaves one that reads the container credentials endpoint, until the keys expire.
    @Test
    void aCloudWatchCollectorStartedWithKeysRestartsWithTheNextKeysOnceItsSessionRotates() {
        Start start = new Start("scrape_configs: []\n");
        assertEquals(Optional.empty(), start.run());

        start.at(MINTED.plusSeconds(60));
        start.refresh();
        assertTrue(start.runs(), "the keys it has hold until its session rotates");
        verify(start.docker, never()).stopAndConfirmRemoved(anyString(), any(), anyInt(), Mockito.anyBoolean());

        start.at(MINTED.plusSeconds(SESSION_SECONDS - 60));
        start.refresh();
        assertFalse(start.runs(), "keys carry no expiry its SDK renews on, so it stops for the reconcile");
        verify(start.docker).stopAndConfirmRemoved("c-1", null, 5, true);

        // The reconcile starts it again, with the next session's keys.
        start.restubNetworks();
        assertEquals(Optional.empty(), start.run());
        verify(start.spec).withEnv("AWS_ACCESS_KEY_ID", "ASIAFIRST");
        verify(start.spec).withEnv("AWS_ACCESS_KEY_ID", "ASIANEXT");
        assertTrue(start.runs());
    }

    // DNS discovery: Floci's DNS server is on Floci's own network, out of the reach of a collector on its VPC network
    // alone, so a collector whose configuration discovers by DNS is given Floci's resolver at Floci's address there.

    // Catches: a collector made without that resolver, which finds no Amazon MSK broker's name.
    @Test
    void aCollectorDiscoveringByDnsIsGivenFlocisResolverOnItsVpcNetworkAlone() {
        Start start = dnsDiscovery();
        when(start.ec2.ensureVpcNetwork("000000000000", "eu-west-1", "vpc-1")).thenReturn(Optional.of(VPC_NETWORK));

        assertEquals(Optional.empty(), start.run());

        verify(start.spec).withResolverOnLocalAddress("10.0.0.2");
        verify(start.spec, never()).withEmbeddedDns();
        verify(start.spec, never()).withDnsServer(anyString());
        assertTrue(start.runs());
    }

    // Catches: a collector started with the resolver it has by default where Floci cannot serve DNS on its network.
    @Test
    void aCollectorDiscoveringByDnsIsNotStartedWhereFlociHasNoAddressOnItsVpcNetwork() {
        Start start = dnsDiscovery();

        Optional<String> reason = start.run();

        assertTrue(reason.orElseThrow().startsWith("Floci has no address on its VPC's Docker network to serve the DNS"
                + " names of the scrape configuration at"), reason.toString());
        verify(start.spec, never()).withResolverOnLocalAddress(anyString());
        verify(start.docker, never()).createAndStart(any(), Mockito.<Consumer<String>>any());
        assertFalse(start.runs());
    }

    // Catches: a collector that joined another network than the one its resolver's address is on, which it cannot reach.
    @Test
    void aCollectorDiscoveringByDnsIsNotStartedOnAnotherNetworkThanItsResolversIsOn() {
        Start start = dnsDiscovery();
        when(start.ec2.ensureVpcNetwork("000000000000", "eu-west-1", "vpc-1")).thenReturn(Optional.of(VPC_NETWORK));
        when(start.networks.flociAddressOn(VPC_NETWORK)).thenReturn(Optional.of("10.0.0.2"), Optional.of("10.0.0.9"));

        Optional<String> reason = start.run();

        assertEquals(Optional.of("The collector joined a Docker network other than the one Floci serves its DNS names"
                + " on, so it is not started."), reason);
        assertFalse(start.runs());
    }

    // Catches: a collector discovering by DNS started with Floci running natively or on host networking, where Floci
    // cannot tell its queries by their address on the VPC's network and answers a name of the Amazon MSK form that no
    // cluster holds as it answers any container, from a Route 53 zone or with Floci's own address.
    @Test
    void aCollectorDiscoveringByDnsIsNotStartedWhereFlociDoesNotJoinItsNetworks() {
        Start start = dnsDiscovery();
        when(start.ec2.ensureVpcNetwork("000000000000", "eu-west-1", "vpc-1")).thenReturn(Optional.of(VPC_NETWORK));
        when(start.networks.flociJoinsItsNetworks()).thenReturn(false);

        Optional<String> reason = start.run();

        assertTrue(reason.orElseThrow().startsWith("Floci runs natively or on host networking, so it cannot give the"
                + " collector a resolver that answers only the Amazon MSK names of its VPC"), reason.toString());
        verify(start.docker, never()).createAndStart(any(), Mockito.<Consumer<String>>any());
        verify(start.sessions, never()).issue(anyString(), anyString(), anyString(), anyString(), any(), any(),
                any());
        assertFalse(start.runs());
        assertEquals(Optional.empty(), start.collectorAsks("orders.corp.example.com"),
                "nothing confines a collector that did not start");
    }

    // Catches: that refusal widened to a collector that discovers nothing by DNS, which reaches Floci at the Docker host
    // as before.
    @Test
    void aCollectorNotDiscoveringByDnsIsStartedWhereFlociDoesNotJoinItsNetworks() {
        Start start = targeting(true, "10.0.1.5:9100");
        when(start.networks.flociJoinsItsNetworks()).thenReturn(false);

        assertEquals(Optional.empty(), start.run());

        verify(start.spec).withHostDockerInternalOnLinux();
        assertTrue(start.runs());
    }

    // Catches: a collector of a configuration without DNS discovery made to depend on Floci's resolver.
    @Test
    void aCollectorNotDiscoveringByDnsIsGivenNoResolverOfFloci() {
        Start start = targeting(true, "10.0.1.5:9100");

        assertEquals(Optional.empty(), start.run());

        verify(start.spec, never()).withResolverOnLocalAddress(anyString());
        verify(start.ec2, never()).ensureVpcNetwork(anyString(), anyString(), anyString());
    }

    // The collector's resolver answers it the Amazon MSK names of a cluster in its own VPC and nothing else, whatever
    // a Route 53 zone, a forwarding rule or the upstream resolver would answer: such an answer may be the Docker host's
    // or Floci's own address, which a static target may not name.

    // Catches: a collector answered a name no cluster of its VPC holds, from a zone, a forwarder or upstream.
    @Test
    void aCollectorDiscoveringByDnsIsAnsweredAnMskNameOfItsOwnVpcAndNxdomainForEveryOther() {
        Start start = discovering();
        DnsAnswer brokers = DnsAnswer.records(List.of("10.0.1.40", "10.0.1.41"), DnsAnswer.DEFAULT_TTL_SECONDS);
        when(start.msk.brokerNameInVpc(BROKERS, 1, "000000000000", "eu-west-1", "vpc-1"))
                .thenReturn(Optional.of(brokers));
        when(start.msk.brokerNameInVpc(BROKERS, 28, "000000000000", "eu-west-1", "vpc-1"))
                .thenReturn(Optional.of(DnsAnswer.noData()));

        assertEquals(Optional.of(brokers), start.collectorAsks(BROKERS));
        assertEquals(Optional.of(DnsAnswer.noData()), start.asks(BROKERS, 28, COLLECTOR));
        for (String name : List.of("host.docker.internal", "floci", "orders.corp.example.com",
                "myTestCluster.123z8u.c2.kafka.us-east-1.amazonaws.com", "amazonaws.com")) {
            assertEquals(Optional.of(DnsAnswer.nxDomain()), start.collectorAsks(name), name);
            verify(start.msk).brokerNameInVpc(name, 1, "000000000000", "eu-west-1", "vpc-1");
        }
    }

    // Catches: a query from a container that is no collector, answered by the collector's rule instead of its own.
    @Test
    void aQueryFromAnythingButACollectorIsLeftToTheOtherSourcesOfAnswers() {
        Start start = discovering();

        assertEquals(Optional.empty(), start.asks(BROKERS, 1, "10.0.1.31"));
        assertEquals(Optional.empty(), start.asks("host.docker.internal", 1, "10.0.1.31"));
        assertEquals(Optional.empty(), start.asks(BROKERS, 1, null));
        assertEquals(Optional.empty(), start.vpcOf(COLLECTOR), "a collector claims no VPC, so no VPC rule steers it");
        verify(start.msk, never()).brokerNameInVpc(anyString(), anyInt(), anyString(), anyString(), anyString());
    }

    // Catches: a collector of a configuration without DNS discovery, which has no resolver of Floci's, confined.
    @Test
    void aCollectorNotDiscoveringByDnsIsNotConfined() {
        Start start = targeting(true, "10.0.1.5:9100");
        assertEquals(Optional.empty(), start.run());

        assertEquals(Optional.empty(), start.collectorAsks("host.docker.internal"));
        verify(start.msk, never()).brokerNameInVpc(anyString(), anyInt(), anyString(), anyString(), anyString());
    }

    // Catches: a name checked when the collector starts only, so a cluster deleted afterwards still has its brokers'
    // addresses, which another container may then hold, answered.
    @Test
    void aClusterDeletedAfterTheCollectorStartedIsNoLongerAnswered() {
        Start start = discovering();
        DnsAnswer brokers = DnsAnswer.records(List.of("10.0.1.40"), DnsAnswer.DEFAULT_TTL_SECONDS);
        when(start.msk.brokerNameInVpc(BROKERS, 1, "000000000000", "eu-west-1", "vpc-1"))
                .thenReturn(Optional.of(brokers), Optional.empty());

        assertEquals(Optional.of(brokers), start.collectorAsks(BROKERS));
        assertEquals(Optional.of(DnsAnswer.nxDomain()), start.collectorAsks(BROKERS));
    }

    // Catches: a failed lookup answered from the other sources, or as a name that does not exist.
    @Test
    void aFailedLookupOfAnMskNameIsRefusedToTheCollector() {
        Start start = discovering();
        when(start.msk.brokerNameInVpc(BROKERS, 1, "000000000000", "eu-west-1", "vpc-1"))
                .thenThrow(new IllegalStateException("the cluster store failed"));

        assertEquals(Optional.of(DnsAnswer.refused()), start.collectorAsks(BROKERS));
    }

    // Catches: an address that outlives its collector, which another container may take, still answered as one.
    @Test
    void theConfinementEndsWithTheCollectorOnceDockerConfirmsItGone() {
        Start start = discovering();
        assertEquals(Optional.of(DnsAnswer.nxDomain()), start.collectorAsks("host.docker.internal"));

        start.stop();

        assertEquals(Optional.empty(), start.collectorAsks("host.docker.internal"));
    }

    // Catches: a collector whose container Docker has not confirmed removed, which may still run, left unconfined.
    @Test
    void theConfinementHoldsWhileDockerStillHasTheCollectorsContainer() {
        Start start = discovering();
        start.dockerStillHasTheContainer();

        start.stop();

        assertEquals(Optional.of(DnsAnswer.nxDomain()), start.collectorAsks("host.docker.internal"));
    }

    // Static targets: an IP in the VPC's range, 10.0.0.0/16 as EC2 holds it, that is neither the VPC network's gateway
    // (10.0.0.1) nor Floci's own address there (10.0.0.2), for a VPC source and an EKS source alike.

    @Test
    void aStaticTargetInItsVpcIsTakenAsIsTheApiServerOfAnEksSource() {
        for (boolean vpcSource : List.of(false, true)) {
            Start start = targeting(vpcSource, "10.0.1.5:9100");

            assertEquals(Optional.empty(), start.run());
            assertTrue(start.copied.get(ScraperCollectorManager.CONFIG_FILE).contains("10.0.1.5:9100"));
        }
        assertEquals(Optional.empty(), targeting(false, "kubernetes.default.svc:443").run());
    }

    // Catches: a static target outside the VPC, which the collector reaches through its network's gateway.
    @Test
    void aStaticTargetOutsideItsVpcIsRefusedBeforeAnythingIsMintedOrMade() {
        for (boolean vpcSource : List.of(false, true)) {
            Start start = targeting(vpcSource, "10.9.0.5:9100");

            Optional<String> reason = start.run();

            assertEquals(Optional.of("The scrape job j targets 10.9.0.5:9100: an AWS managed collector's static targets"
                    + " are IP addresses " + (vpcSource ? "in the scraper's VPC, the VPC of its subnets"
                    : "in its own Amazon EKS cluster's VPC") + ", 10.0.0.0/16."), reason);
            verify(start.docker, never()).createAndStart(any(), Mockito.<Consumer<String>>any());
            Mockito.verifyNoInteractions(start.sessions, start.containers);
        }
        // A VPC source has no API server to name.
        assertEquals(Optional.of("The scrape job j targets kubernetes.default.svc:443: an AWS managed collector's"
                + " static targets are IP addresses in the scraper's VPC, the VPC of its subnets."),
                targeting(true, "kubernetes.default.svc:443").run());
    }

    // Catches: a static target at the VPC network's gateway, inside the VPC's range but the host Floci runs on.
    @Test
    void aStaticTargetAtItsVpcNetworksGatewayIsRefusedBeforeAFileIsCopiedInOrTheCollectorStarts() {
        for (boolean vpcSource : List.of(false, true)) {
            Start start = targeting(vpcSource, "10.0.0.1:9100");

            Optional<String> reason = start.run();

            assertEquals(Optional.of("The scrape job j targets 10.0.0.1:9100: the gateway of its VPC's Docker network "
                    + VPC_NETWORK + ", which leads to the host Floci runs on, is no address in its VPC."), reason);
            assertTrue(start.copied.isEmpty(), start.copied.keySet().toString());
            verify(start.docker).stopAndConfirmRemoved("c-1", null, 5, true);
            assertFalse(start.runs());
        }
    }

    // Catches: a static target at Floci's own address on the VPC network, inside the VPC's range.
    @Test
    void aStaticTargetAtFlocisOwnAddressOnItsVpcNetworkIsRefusedBeforeAFileIsCopiedInOrTheCollectorStarts() {
        for (boolean vpcSource : List.of(false, true)) {
            Start start = targeting(vpcSource, "10.0.0.2:4566");

            Optional<String> reason = start.run();

            assertEquals(Optional.of("The scrape job j targets 10.0.0.2:4566: Floci's own address on its VPC's Docker"
                    + " network " + VPC_NETWORK + " is no address in its VPC."), reason);
            assertTrue(start.copied.isEmpty(), start.copied.keySet().toString());
            assertFalse(start.runs());
        }
    }

    // Catches: a host-side target checked on the first start alone, which an UpdateScraper or the reconcile's restart,
    // both through start, would then carry to the collector.
    @Test
    void everyStartChecksItsVpcNetworksOwnAddressesSoAnUpdateToTheGatewayIsRefused() {
        Start start = targeting(false, "10.0.1.5:9100");
        assertEquals(Optional.empty(), start.run());

        start.configured(job("static_configs:\n      - targets: ['10.0.0.1:9100']\n"));
        start.restubNetworks();
        start.copied.clear();
        Optional<String> reason = start.run();

        assertTrue(reason.orElseThrow().startsWith("The scrape job j targets 10.0.0.1:9100: the gateway of its VPC's"
                + " Docker network"), reason.toString());
        assertTrue(start.copied.isEmpty(), start.copied.keySet().toString());
        assertFalse(start.runs());
    }

    // Catches: an IPv6 literal target taken on a VPC network that has no IPv6 range, as Floci's have none.
    @Test
    void withoutAnIpv6RangeOnItsVpcNetworkAnIpv6StaticTargetIsRefused() {
        for (boolean vpcSource : List.of(false, true)) {
            Start start = targeting(vpcSource, "[fd00::5]:9100");

            Optional<String> reason = start.run();

            assertEquals(Optional.of("The scrape job j targets [fd00::5]:9100: its VPC's Docker network " + VPC_NETWORK
                    + " has no IPv6 range, so an AWS managed collector's static targets there are IPv4 addresses."),
                    reason);
            assertTrue(start.copied.isEmpty(), start.copied.keySet().toString());
        }
    }

    @Test
    void withAnIpv6RangeAnIpv6StaticTargetInItIsTaken() {
        assertEquals(Optional.empty(), onAnIpv6Network("[fd00:0:0:1::5]:9100", true));
    }

    @Test
    void withAnIpv6RangeAnIpv6StaticTargetOutsideItIsRefused() {
        assertEquals(Optional.of("The scrape job j targets [fd00:0:0:2::5]:9100: an AWS managed collector's static IPv6"
                + " targets are addresses in its VPC, fd00:0:0:1::/64."),
                onAnIpv6Network("[fd00:0:0:2::5]:9100", true));
    }

    @Test
    void withAnIpv6RangeTheIpv6GatewayIsRefused() {
        assertTrue(onAnIpv6Network("[fd00:0:0:1::1]:9100", true).orElseThrow()
                .contains("the gateway of its VPC's Docker network"));
    }

    @Test
    void withAnIpv6RangeFlocisOwnIpv6AddressIsRefusedHoweverItIsWritten() {
        assertTrue(onAnIpv6Network("[fd00:0:0:1:0:0:0:2]:4566", true).orElseThrow()
                .contains("Floci's own address on its VPC's Docker network"));
    }

    // Catches: the writer session a keys-handed collector holds left valid until its TTL once the collector stops at
    // rotation, though no collector holds it any more. EcsTaskRoleCredentials issues, rotates and revokes for real.
    @Test
    void aCloudWatchCollectorStoppedAtRotationLeavesNoneOfItsSessionsValid() {
        Map<String, SessionCredential> registered = new ConcurrentHashMap<>();
        Start start = new Start("scrape_configs: []\n", recordingIam(registered));
        assertEquals(Optional.empty(), start.run());
        String first = handedKeys(start.spec).getLast();
        assertTrue(registered.containsKey(first), registered.keySet().toString());

        start.at(MINTED.plusSeconds(SESSION_SECONDS - 60));
        start.refresh();

        assertFalse(start.runs());
        // The superseded key, and the one it was just rotated to, go with the collector rather than at their TTL.
        assertFalse(registered.containsKey(first), "the superseded writer key still resolves");
        assertTrue(registered.isEmpty(), registered.keySet().toString());
        start.restubNetworks();
        assertEquals(Optional.empty(), start.run());
        String next = handedKeys(start.spec).getLast();
        assertNotEquals(first, next);
        assertTrue(registered.containsKey(next), registered.keySet().toString());
        assertFalse(registered.containsKey(first), "the superseded writer key resolves again");
    }

    // A VPC source's collector scrapes the targets its configuration names: no rule may rewrite where a target is
    // scraped. An EKS source keeps its relabeling, and every collector refuses a proxy or an oauth2 block.

    @Test
    void aVpcSourcesReplaceRuleWritingTheAddressIsRefused() {
        assertEquals(Optional.of("The scrape job j relabels __address__ (action replace): " + VPC_TARGETS + "."),
                vpcRefusal(relabeled("{source_labels: [__meta_dns_name], target_label: __address__}")));
    }

    @Test
    void aVpcSourcesHashmodRuleWritingTheAddressIsRefused() {
        assertEquals(Optional.of("The scrape job j relabels __address__ (action hashmod): " + VPC_TARGETS + "."),
                vpcRefusal(relabeled("{action: hashmod, source_labels: [__address__], modulus: 4,"
                        + " target_label: __address__}")));
    }

    @Test
    void aVpcSourcesLowercaseRuleWritingTheAddressIsRefused() {
        assertEquals(Optional.of("The scrape job j relabels __address__ (action lowercase): " + VPC_TARGETS + "."),
                vpcRefusal(relabeled("{action: lowercase, source_labels: [__meta_dns_name],"
                        + " target_label: __address__}")));
    }

    @Test
    void aVpcSourcesRuleWritingTheSchemeIsRefused() {
        assertEquals(Optional.of("The scrape job j relabels __scheme__ (action replace): " + VPC_TARGETS + "."),
                vpcRefusal(relabeled("{source_labels: [__meta_dns_name], target_label: __scheme__,"
                        + " replacement: http}")));
    }

    @Test
    void aVpcSourcesLabelmapRuleIsRefused() {
        assertEquals(Optional.of("The scrape job j has a labelmap rule: " + VPC_TARGETS + "."),
                vpcRefusal(relabeled("{action: labelmap, regex: __meta_(.+)}")));
    }

    @Test
    void aVpcSourcesStaticTargetLabelledWithItsAddressIsRefused() {
        assertEquals(Optional.of("The scrape job j labels a static target __address__: " + VPC_TARGETS + "."),
                vpcRefusal(job("static_configs:\n      - targets: ['10.0.1.5:9100']\n"
                        + "        labels: {__address__: '10.0.0.1:9100'}\n")));
    }

    @Test
    void aVpcSourceKeepsItsMetricRelabelingItsPathAndItsParameters() {
        assertEquals(Optional.empty(), vpcRefusal(job("static_configs:\n      - targets: ['10.0.1.5:9100']\n"
                + "        labels: {team: a}\n"
                + "    relabel_configs:\n      - {target_label: __metrics_path__, replacement: /probe}\n"
                + "      - {target_label: __param_target, replacement: x}\n"
                + "    metric_relabel_configs:\n      - {target_label: __address__, replacement: x}\n"
                + "      - {action: labelmap, regex: (.+)}\n")));
    }

    // Catches: an EKS source's in-cluster discovery refused for the relabeling the user guide's own sample uses.
    @Test
    void anEksKubernetesNodesJobRelabelingItsAddressToTheApiServerIsTaken() {
        String nodes = "scrape_configs:\n  - job_name: kubernetes-nodes\n    scheme: https\n"
                + "    authorization: {credentials_file: /var/run/secrets/kubernetes.io/serviceaccount/token}\n"
                + "    tls_config: {ca_file: /var/run/secrets/kubernetes.io/serviceaccount/ca.crt}\n"
                + "    kubernetes_sd_configs: [{role: node}]\n"
                + "    relabel_configs:\n"
                + "      - {target_label: __address__, replacement: 'kubernetes.default.svc:443'}\n"
                + "      - {source_labels: [__meta_kubernetes_node_name], regex: (.+), target_label: __metrics_path__,"
                + " replacement: '/api/v1/nodes/$1/proxy/metrics'}\n";

        assertEquals(Optional.empty(), refusal(nodes));
        assertTrue(vpcRefusal(nodes).orElseThrow().startsWith("The scrape job kubernetes-nodes relabels __address__"));
    }

    @Test
    void everyCollectorRefusesAProxySettingAtAnyDepth() {
        for (String member : List.of("proxy_url: http://10.0.0.9:3128", "proxy_from_environment: true",
                "proxy_connect_header: {X-Proxy: [a]}", "no_proxy: 10.0.0.0/8")) {
            String reason = "The scrape job j sets " + member.substring(0, member.indexOf(':')) + ": Floci takes no"
                    + " proxy or oauth2 setting, so a collector's requests go from its VPC network to their targets"
                    + " alone.";
            String atTheJob = job("static_configs:\n      - targets: ['10.0.1.5:9100']\n    " + member + "\n");
            String inDiscovery = job("kubernetes_sd_configs:\n      - role: pod\n        " + member + "\n");

            assertEquals(Optional.of(reason), refusal(atTheJob), member);
            assertEquals(Optional.of(reason), vpcRefusal(atTheJob), member);
            assertEquals(Optional.of(reason), refusal(inDiscovery), member);
        }
    }

    @Test
    void everyCollectorRefusesAnOauth2Block() {
        String oauth2 = job("static_configs:\n      - targets: ['10.0.1.5:9100']\n"
                + "    oauth2: {client_id: c, client_secret: s, token_url: 'http://10.0.0.9/token'}\n");
        String reason = "The scrape job j sets oauth2: Floci takes no proxy or oauth2 setting, so a collector's"
                + " requests go from its VPC network to their targets alone.";

        assertEquals(Optional.of(reason), refusal(oauth2));
        assertEquals(Optional.of(reason), vpcRefusal(oauth2));
    }

    // Catches: a job that sets follow_redirects to true, or to anything else a YAML reader might not take as false,
    // which would have the collector follow a target's redirect to Floci's gateway.
    @Test
    void everyCollectorRefusesAFollowRedirectsThatIsNotFalseAtAnyDepth() {
        String reason = "The scrape job j sets follow_redirects to a value other than false: a target could redirect a"
                + " scrape to Floci's gateway, so Floci takes follow_redirects: false only, which it writes into every"
                + " job that leaves it out.";
        for (String member : List.of("follow_redirects: true", "follow_redirects: yes", "follow_redirects: 'false'",
                "follow_redirects: ~", "follow_redirects: [false]")) {
            String atTheJob = job("static_configs:\n      - targets: ['10.0.1.5:9100']\n    " + member + "\n");
            String inDiscovery = job("kubernetes_sd_configs:\n      - role: pod\n        " + member + "\n");

            assertEquals(Optional.of(reason), refusal(atTheJob), member);
            assertEquals(Optional.of(reason), vpcRefusal(atTheJob), member);
            assertEquals(Optional.of(reason), refusal(inDiscovery), member);
        }
    }

    @Test
    void everyCollectorTakesAFollowRedirectsThatIsFalseOrAbsent() {
        for (String member : List.of("follow_redirects: false", "follow_redirects: False", "")) {
            String atTheJob = job("static_configs:\n      - targets: ['10.0.1.5:9100']\n    " + member + "\n");

            assertEquals(Optional.empty(), refusal(atTheJob), member);
            assertEquals(Optional.empty(), vpcRefusal(atTheJob), member);
        }
    }

    @Test
    void withAnIpv6RangeAnIpv6StaticTargetIsRefusedWhenFlociCannotTellItsOwnIpv6Address() {
        assertTrue(onAnIpv6Network("[fd00:0:0:1::5]:9100", false).orElseThrow()
                .contains("Floci cannot tell its own IPv6 address"));
    }

    // Catches: a VPC source's collector given the in-cluster API server's name and environment, or a port. Re-pointed
    // from #11774's aVpcSourcesAgentIsOnFlocisSharedNetworkWithoutTheApiServerAndListensOnItsLoopback: the collector is
    // on no shared network now, as every collector is; its other assertions are #11774's.
    @Test
    void aVpcSourcesAgentIsOnNoSharedNetworkWithoutTheApiServerAndListensOnItsLoopback() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("floci-shared"));
        when(config.services().aps().scraperImage()).thenReturn("prom/prometheus:test");
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder agent = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containers.newContainer("prom/prometheus:test")).thenReturn(agent);
        ScraperCollectorManager manager = containerManager(containers, config);

        manager.agentContainer("s-1", "000000000000", "eu-west-1", null, false, true);

        verify(agent, never()).withDockerNetwork(any());
        verify(agent, never()).withNetworkMode(anyString());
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
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder exporter = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containers.newContainer("kafka-exporter:test")).thenReturn(exporter);
        ScraperCollectorManager manager = containerManager(containers, config);
        JsonNode kafka = JSON.readTree("{\"clusterArn\": \"arn:aws:kafka:eu-west-1:000000000000:cluster/o/a-1\","
                + " \"topicFilter\": \"^orders$\"}");

        manager.exporterContainer("s-1", "000000000000", "eu-west-1", "c-1", ManagedExporter.Kind.KAFKA,
                new ScraperCollectorManager.ExporterRun("kafka-exporter:test", KafkaExporter.command("broker:9092",
                        KafkaExporter.unchecked(KAFKA_GRANTS, kafka)), null, Map.of()));

        verify(exporter).withNetworkMode("container:c-1");
        verify(exporter).withCmd(List.of("--kafka.server=broker:9092", "--topic.filter=^orders$",
                "--group.filter=" + KafkaExporter.ALL, "--no-offset.show-all", "--web.listen-address=127.0.0.1:9308",
                "--server.tls.enabled", "--server.tls.mutual-auth-enabled",
                "--server.tls.ca-file=/" + ExporterTls.AUTHORITY_FILE,
                "--server.tls.cert-file=/" + ExporterTls.CERTIFICATE_FILE,
                "--server.tls.key-file=/" + ExporterTls.KEY_FILE));
        assertEquals("127.0.0.1:9114",
                ScraperCollectorManager.exporterListenAddress(ManagedExporter.Kind.OPENSEARCH));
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

    // Catches: an exporter whose listener is left off the loopback of its collector's namespace, given to it twice, which
    // it refuses, or not at all.
    @Test
    void anExportersListenerIsOnItsCollectorsLoopbackOnce() {
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder exporter = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containers.newContainer("exporter:test")).thenReturn(exporter);
        ScraperCollectorManager manager = containerManager(containers,
                Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS));

        manager.exporterContainer("s-1", "000000000000", "eu-west-1", "c-1", ManagedExporter.Kind.OPENSEARCH,
                new ScraperCollectorManager.ExporterRun("exporter:test", List.of("--es.all"), null, Map.of()));

        verify(exporter).withCmd(List.of("--es.all", "--web.listen-address=127.0.0.1:9114"));
        assertThrows(IllegalStateException.class, () -> manager.exporterContainer("s-1", "000000000000", "eu-west-1",
                "c-1", ManagedExporter.Kind.KAFKA, new ScraperCollectorManager.ExporterRun("exporter:test",
                        List.of("--kafka.server=broker:9092"), null, Map.of())));
    }

    // Catches: a collector of either kind started with a configuration that keeps what the cluster's policy does not
    // allow, or whose exporter's job cannot present the certificate the exporter asks for.
    @Test
    void aCollectorsConfigurationKeepsWhatThePolicyAllowsAndHoldsItsExportersCertificate() {
        Scraper scraper = scraperConfigured("scrape_configs:\n  - job_name: kafka-exporter\n");
        ManagedExporter exporter = ManagedExporter.of(kafkaScraper().getExporters());
        ExporterTls tls = ExporterTls.mint(ManagedExporter.Kind.KAFKA);
        for (boolean cloudWatch : List.of(false, true)) {
            String yaml = ScraperCollectorManager.collectorConfiguration(scraper, cloudWatch,
                    cloudWatch ? DATASET : WORKSPACE, "000000000000", "eu-west-1", "http://10.0.0.2:4566", exporter,
                    Map.of("topic", "(?:orders)"), tls);

            assertTrue(yaml.contains("|(?:(?:orders))"), yaml);
            assertTrue(yaml.contains("tls_config"), yaml);
            assertTrue(yaml.contains("scheme: https"), yaml);
        }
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

    /** The agent's container as {@code agentContainer} builds it, on a builder that records its calls. */
    private static ContainerBuilder.Builder agentBuilt(boolean flociJoinsNetworks) {
        return built(false, flociJoinsNetworks);
    }

    /**
     * The collector's container as {@code agentContainer} builds it, a {@link CloudWatchCollector}'s
     * ({@code cloudWatch}) or the agent's, on a builder that records its calls, with a shared network configured.
     */
    private static ContainerBuilder.Builder built(boolean cloudWatch, boolean flociJoinsNetworks) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("floci-shared"));
        when(config.services().aps().scraperImage()).thenReturn("prom/prometheus:test");
        when(config.services().aps().cloudwatchCollectorImage()).thenReturn("adot:test");
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder spec = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containers.newContainer(cloudWatch ? "adot:test" : "prom/prometheus:test")).thenReturn(spec);
        new ScraperCollectorManager(containers, Mockito.mock(ContainerLifecycleManager.class), config, null, null,
                null, null, null, null, null, Mockito.mock(BackendNetworks.class), null, null, null,
                null, null, null, null)
                .agentContainer("s-1", "000000000000", "eu-west-1", "10.0.1.20", cloudWatch, flociJoinsNetworks);
        return spec;
    }

    private static void verifyNoPublish(ContainerBuilder.Builder agent) {
        verify(agent, never()).withDynamicPort(anyInt());
        verify(agent, never()).withPortBinding(anyInt(), anyInt());
        verify(agent, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(agent, never()).withExposedPort(anyInt());
    }

    /** The agent's credentials are the session file alone: no endpoint hands it any. */
    private static void verifyOnlyFileCredentials(ContainerBuilder.Builder agent) {
        assertEquals(Set.of("KUBERNETES_SERVICE_HOST", "KUBERNETES_SERVICE_PORT", "SSL_CERT_DIR", "AWS_CONFIG_FILE"),
                envNames(agent));
    }

    /** The names of the variables {@code spec} was given. */
    private static Set<String> envNames(ContainerBuilder.Builder spec) {
        ArgumentCaptor<String> names = ArgumentCaptor.forClass(String.class);
        verify(spec, atLeastOnce()).withEnv(names.capture(), anyString());
        return Set.copyOf(names.getAllValues());
    }

    private static ScraperCollectorManager manager(ContainerLifecycleManager docker,
                                                   ContainerReachableEndpoint floci, BackendNetworks networks) {
        return new ScraperCollectorManager(null, docker, Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS),
                null, null, null, null, null, null, floci, networks, null, null, null, null, null, null, null);
    }

    /** The URL a {@link CloudWatchCollector}'s configuration exports its metrics to. */
    @SuppressWarnings("unchecked")
    private static String metricsEndpoint(String collectorConfiguration) {
        Map<String, Object> collector = new Yaml().load(collectorConfiguration);
        Map<String, Object> exporters = (Map<String, Object>) collector.get("exporters");
        return (String) ((Map<String, Object>) exporters.get("otlp_http")).get("metrics_endpoint");
    }

    private static Scraper scraperConfigured(String yaml) {
        Scraper scraper = new Scraper();
        scraper.setConfigurationBlob(Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return scraper;
    }

    /**
     * A scraper's {@link ScraperCollectorManager#start} on mocks that answer as Docker and EC2 would, a CloudWatch
     * scraper of the EKS cluster unless told otherwise: the collector's container is created on Docker's bridge, joins
     * its VPC's network at 10.0.1.30 from subnet-1, Floci runs in a container and is at 10.0.0.2 on that network, and
     * the collector logs that it loaded its configuration. The writer's session rotates as
     * {@link EcsTaskRoleCredentials} rotates it, {@code ASIAFIRST} until its last five minutes and {@code ASIANEXT}
     * from then on, on a clock the test
     * moves. The files copied into the container are kept by path.
     */
    private static final class Start {

        final ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        final ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        final ContainerBuilder.Builder spec = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        final Ec2Service ec2 = Mockito.mock(Ec2Service.class);
        final BackendNetworks networks = Mockito.mock(BackendNetworks.class);
        final EcsTaskRoleCredentials sessions;
        final ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        final Clock clock = Mockito.mock(Clock.class);
        final MskService msk = Mockito.mock(MskService.class);
        final EmulatorConfig config = StateDirectories.config();
        final DockerClient client = Mockito.mock(DockerClient.class);
        final Map<String, String> copied = new HashMap<>();
        final ContainerReachableEndpoint floci = Mockito.mock(ContainerReachableEndpoint.class);
        final OpenSearchService openSearch = Mockito.mock(OpenSearchService.class);
        final ContainerBuilder.Builder exporterSpec =
                Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        /** Whether the collector's address was known for its exporter's as each exporter started. */
        final List<Boolean> knownAsTheExporterStarted = new ArrayList<>();
        final Scraper scraper = scraper("s-1");
        private final ScraperCollectorManager manager;

        Start(String configuration) {
            this(configuration, null);
        }

        /**
         * {@link #Start(String)}, its sessions issued, rotated and revoked by a real {@link EcsTaskRoleCredentials}
         * over {@code iam} when it is given, rather than by a mock's script.
         */
        Start(String configuration, IamService iam) {
            EmulatorConfig credentialsConfig = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
            when(credentialsConfig.services().ecs().taskRoleCredentials().ttlSeconds()).thenReturn(SESSION_SECONDS);
            sessions = iam == null ? Mockito.mock(EcsTaskRoleCredentials.class)
                    : new EcsTaskRoleCredentials(iam, credentialsConfig);
            scraper.setRoleArn(SCRAPER_ROLE);
            scraper.setSource("{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER_ARN
                    + "\", \"subnetIds\": [\"subnet-1\"]}}");
            scraper.setDestination("{\"cloudWatchConfiguration\": {\"datasetArn\": \"" + DATASET + "\"}}");
            scraper.setConfigurationBlob(scraperConfigured(configuration).getConfigurationBlob());
            Cluster cluster = namedCluster();
            cluster.setNodePrivateIp("10.0.1.20");
            cluster.setCertificateAuthority(new CertificateAuthority(
                    Base64.getEncoder().encodeToString("ca".getBytes(StandardCharsets.UTF_8))));

            Subnet subnet = new Subnet();
            subnet.setSubnetId("subnet-1");
            subnet.setVpcId("vpc-1");
            when(ec2.describeSubnets("eu-west-1", List.of("subnet-1"), Map.of())).thenReturn(List.of(subnet));
            Mockito.doAnswer(call -> {
                call.<Runnable>getArgument(1).run();
                return null;
            }).when(ec2).runWithSubnetReferencesHeld(anyString(), any());
            when(ec2.allocateVpcPrivateIp("000000000000", "eu-west-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.30"));
            when(ec2.attachContainerToVpc("000000000000", "eu-west-1", "vpc-1", "subnet-1", "c-1", "10.0.1.30"))
                    .thenReturn(Optional.of(VPC_NETWORK));
            when(ec2.effectiveVpcCidr("000000000000", "eu-west-1", "vpc-1")).thenReturn(Optional.of("10.0.0.0/16"));

            if (iam == null) {
                when(sessions.issue(anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                        .thenReturn(Optional.of("/v2/credentials/1"));
                Instant rotated = MINTED.plusSeconds(SESSION_SECONDS - 300);
                when(sessions.resolveByPath(Mockito.eq("/v2/credentials/1"), any())).thenAnswer(call -> Optional.of(
                        session(call.<Instant>getArgument(1).isBefore(rotated) ? "ASIAFIRST" : "ASIANEXT")));
            }
            ApsService aps = Mockito.mock(ApsService.class);
            when(aps.workspaceAt(WORKSPACE)).thenReturn(Optional.of(new PrometheusWorkspace()));

            when(config.docker().network()).thenReturn(Optional.of("floci-shared"));
            when(config.services().aps().cloudwatchCollectorImage()).thenReturn("adot:test");
            when(config.services().aps().scraperImage()).thenReturn("prom/prometheus:test");
            when(containers.newContainer("adot:test")).thenReturn(spec);
            when(containers.newContainer("prom/prometheus:test")).thenReturn(spec);
            restubNetworks();
            when(docker.disconnectFromNetwork("c-1", "bridge")).thenReturn(true);
            when(docker.stopAndConfirmRemoved(anyString(), any(), anyInt(), Mockito.anyBoolean())).thenReturn(true);
            when(docker.createAndStart(any(), Mockito.<Consumer<String>>any())).thenAnswer(call -> {
                call.<Consumer<String>>getArgument(1).accept("c-1");
                return null;
            });
            CopyArchiveToContainerCmd copy = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(docker.getDockerClient()).thenReturn(client);
            when(client.inspectContainerCmd("c-1")).thenThrow(new NotFoundException("removed"));
            // The VPC's network, IPv4 alone as Floci makes it: the host at its gateway, Floci at 10.0.0.2.
            InspectNetworkCmd inspect = Mockito.mock(InspectNetworkCmd.class, Mockito.RETURNS_SELF);
            when(client.inspectNetworkCmd()).thenReturn(inspect);
            Network vpcNetwork = vpcNetwork(Map.of("floci", endpointAt("10.0.0.2/16", null)),
                    new Network.Ipam.Config().withSubnet("10.0.0.0/16").withGateway("10.0.0.1"));
            when(inspect.exec()).thenReturn(vpcNetwork);
            when(client.copyArchiveToContainerCmd("c-1")).thenReturn(copy);
            when(copy.withTarInputStream(any())).thenAnswer(call -> {
                try (TarArchiveInputStream tar = new TarArchiveInputStream(call.<InputStream>getArgument(0))) {
                    TarArchiveEntry entry = tar.getNextEntry();
                    copied.put(entry.getName(), new String(tar.readAllBytes(), StandardCharsets.UTF_8));
                }
                return copy;
            });

            when(networks.flociJoinsItsNetworks()).thenReturn(true);
            when(networks.flociAddressOn(VPC_NETWORK)).thenReturn(Optional.of("10.0.0.2"));
            when(floci.port()).thenReturn(4566);
            ScraperLogShipper logShipper = Mockito.mock(ScraperLogShipper.class);
            when(logShipper.follow(anyString(), anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
                // Each collector's line that it loaded its configuration: the agent's, then the CloudWatch one's.
                Consumer<String> watch = call.getArgument(4);
                watch.accept("{\"msg\":\"" + ScraperCollectorManager.LOADED + "\"}");
                watch.accept("{\"msg\":\"" + CloudWatchCollector.READY + "\"}");
                return null;
            });
            at(MINTED);
            manager = new ScraperCollectorManager(containers, docker, config, null, eksWith(cluster), ec2, aps,
                    sessions, endpoint, floci, networks, logShipper, msk,
                    Mockito.mock(RedpandaManager.class), openSearch, null, null, null,
                    clock);
            listing(List.of());
        }

        /** Docker lists {@code containers} for any listing a purge asks for. */
        void listing(List<Container> containers) {
            ListContainersCmd command = Mockito.mock(ListContainersCmd.class, Mockito.RETURNS_SELF);
            when(command.exec()).thenReturn(containers);
            when(client.listContainersCmd()).thenReturn(command);
        }

        /** The next start waits in createAndStart, once it has counted down {@code inCreate}, until {@code proceed}. */
        void createWaits(CountDownLatch inCreate, CountDownLatch proceed) {
            Mockito.doAnswer(call -> {
                inCreate.countDown();
                assertTrue(proceed.await(5, TimeUnit.SECONDS));
                call.<Consumer<String>>getArgument(1).accept("c-1");
                return null;
            }).when(docker).createAndStart(any(), Mockito.<Consumer<String>>any());
        }

        /** Purges the account the scraper is of, as a closed account's purge does. */
        void purge() {
            manager.purgeAccount("000000000000");
        }

        /** What a reset does. */
        void reset() {
            manager.stopManagedContainers();
        }

        /** To the workspace instead, as the Prometheus agent. */
        Start toTheWorkspace() {
            scraper.setDestination("{\"ampConfiguration\": {\"workspaceArn\": \"" + WORKSPACE + "\"}}");
            return this;
        }

        /** Of a VPC source in subnet-1 instead. */
        Start ofAVpcSource() {
            scraper.setSource("{\"vpcConfiguration\": {\"subnetIds\": [\"subnet-1\"]}}");
            return this;
        }

        /** With {@code configuration} from here on, as an UpdateScraper gives it. */
        Start configured(String configuration) {
            scraper.setConfigurationBlob(scraperConfigured(configuration).getConfigurationBlob());
            return this;
        }

        /** Of a VPC source in subnet-1 instead, with a managed Kafka exporter and its job. */
        Start ofAVpcSourceWithAKafkaExporter() {
            ofAVpcSource();
            scraper.setConfigurationBlob(scraperConfigured("scrape_configs:\n  - job_name: "
                    + ManagedExporter.Kind.KAFKA.job() + "\n").getConfigurationBlob());
            scraper.setExporters("[{\"kafkaConfiguration\": {\"clusterArn\": \"" + KAFKA_CLUSTER + "\"}}]");
            return this;
        }

        /** Of a VPC source in subnet-1 instead, with a managed OpenSearch exporter and its job. */
        Start ofAVpcSourceWithAnOpenSearchExporter() {
            ofAVpcSource();
            configured("scrape_configs:\n  - job_name: " + ManagedExporter.Kind.OPENSEARCH.job() + "\n");
            scraper.setExporters(openSearchScraper().getExporters());
            return this;
        }

        /** The scraper's OpenSearch domain is {@code domain}, and its exporter's container starts as {@code e-1}. */
        void finds(Domain domain) {
            when(openSearch.findDomainForAccount("000000000000", DOMAIN_ARN)).thenReturn(Optional.of(domain));
            when(openSearch.servedHost(domain)).thenReturn(DOMAIN_HOST);
            when(ec2.ensureVpcNetwork("000000000000", "eu-west-1", "vpc-1")).thenReturn(Optional.of(VPC_NETWORK));
            when(config.services().aps().opensearchExporterImage()).thenReturn("opensearch-exporter:test");
            when(containers.newContainer("opensearch-exporter:test")).thenReturn(exporterSpec);
            when(docker.createAndStart(any())).thenAnswer(call -> {
                knownAsTheExporterStarted.add(manager.holds(DOMAIN_ARN, COLLECTOR));
                return new ContainerLifecycleManager.ContainerInfo("e-1", Map.of());
            });
        }

        /** The clock reads {@code now} from here on. */
        void at(Instant now) {
            when(clock.instant()).thenReturn(now);
        }

        /** For the next start: Docker has the container on its bridge until it joins its VPC's network. */
        void restubNetworks() {
            when(docker.networksOf("c-1")).thenReturn(Map.of("bridge", new ContainerNetwork()),
                    Map.of("bridge", new ContainerNetwork(), VPC_NETWORK, new ContainerNetwork()));
        }

        Optional<String> run() {
            return manager.start("000000000000", "eu-west-1", scraper);
        }

        void refresh() {
            manager.refresh();
        }

        boolean runs() {
            return manager.runs(scraper.getArn());
        }

        /** Deletes the scraper, as DeleteScraper does. */
        void stop() {
            manager.stop("000000000000", "eu-west-1", scraper);
        }

        /** Docker still has the collector's container after its removal, which it could not confirm. */
        void dockerStillHasTheContainer() {
            Mockito.doReturn(Mockito.mock(InspectContainerCmd.class)).when(client).inspectContainerCmd("c-1");
        }

        /** What Floci's resolver answers a query for {@code name}, of {@code type}, from {@code clientAddress}. */
        Optional<DnsAnswer> asks(String name, int type, String clientAddress) {
            return manager.controlDependency(name, type, clientAddress);
        }

        /** What Floci's resolver answers an A query for {@code name} from the collector, at 10.0.1.30. */
        Optional<DnsAnswer> collectorAsks(String name) {
            return asks(name, 1, COLLECTOR);
        }

        Optional<DnsClientVpcSource.ClientVpc> vpcOf(String clientAddress) {
            return manager.vpcForClient(clientAddress);
        }
    }

    /** A configuration of one job, {@code j}, scraping a static target with the relabel {@code rule}. */
    private static String relabeled(String rule) {
        return job("static_configs:\n      - targets: ['10.0.1.5:9100']\n    relabel_configs:\n      - " + rule + "\n");
    }

    /** The access keys {@code spec} was handed, in order. */
    private static List<String> handedKeys(ContainerBuilder.Builder spec) {
        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(spec, atLeastOnce()).withEnv(Mockito.eq("AWS_ACCESS_KEY_ID"), keys.capture());
        return keys.getAllValues();
    }

    /**
     * An IamService that holds the scraper's service-linked role and records the sessions registered with it, by access
     * key, until they are unregistered: the keys it would resolve.
     */
    private static IamService recordingIam(Map<String, SessionCredential> registered) {
        IamService iam = Mockito.mock(IamService.class);
        IamRole role = new IamRole();
        role.setArn(SCRAPER_ROLE);
        role.setRoleId("AROASCRAPER");
        when(iam.findRole("000000000000", "AWSServiceRoleForAmazonPrometheusScraper_s-1"))
                .thenReturn(Optional.of(role));
        Mockito.doAnswer(call -> {
            SessionCredential session = call.getArgument(0);
            registered.put(session.getAccessKeyId(), session);
            return null;
        }).when(iam).registerEcsTaskRoleSession(any());
        Mockito.doAnswer(call -> {
            registered.remove(call.<String>getArgument(1));
            return null;
        }).when(iam).unregisterSession(anyString(), anyString());
        return iam;
    }

    /** A start of an AMP scraper of a VPC source whose one job, {@code j}, finds an Amazon MSK cluster's brokers. */
    private static Start dnsDiscovery() {
        return new Start(job("dns_sd_configs:\n      - names: ['" + BROKERS + "']\n"
                + "        type: A\n        port: 11002\n")).toTheWorkspace().ofAVpcSource();
    }

    /** {@link #dnsDiscovery}, its collector running: Floci's resolver answers it at {@link #COLLECTOR}. */
    private static Start discovering() {
        Start start = dnsDiscovery();
        when(start.ec2.ensureVpcNetwork("000000000000", "eu-west-1", "vpc-1")).thenReturn(Optional.of(VPC_NETWORK));
        assertEquals(Optional.empty(), start.run());
        return start;
    }

    /** A start of an AMP scraper whose one job, {@code j}, scrapes {@code target}: of a VPC source, or the cluster. */
    private static Start targeting(boolean vpcSource, String target) {
        Start start = new Start(job("static_configs:\n      - targets: ['" + target + "']\n")).toTheWorkspace();
        return vpcSource ? start.ofAVpcSource() : start;
    }

    /** A Docker network as Docker inspects it: its IPAM ranges, and the containers on it by ID. */
    private static Network vpcNetwork(Map<String, Network.ContainerNetworkConfig> endpoints,
                                      Network.Ipam.Config... ranges) {
        Network network = Mockito.mock(Network.class);
        when(network.getIpam()).thenReturn(new Network.Ipam().withConfig(ranges));
        when(network.getContainers()).thenReturn(endpoints);
        return network;
    }

    /** A container's endpoint on a network, its addresses with their prefix lengths; {@code ipv6} null for none. */
    private static Network.ContainerNetworkConfig endpointAt(String ipv4, String ipv6) {
        Network.ContainerNetworkConfig endpoint = Mockito.mock(Network.ContainerNetworkConfig.class);
        when(endpoint.getIpv4Address()).thenReturn(ipv4);
        when(endpoint.getIpv6Address()).thenReturn(ipv6);
        return endpoint;
    }

    /**
     * {@link ScraperCollectorManager#staticTargetOnTheHostSide} of a job scraping {@code target}, on a VPC network with
     * an IPv6 range, fd00:0:0:1::/64, as well as its IPv4 one, and Floci at 10.0.0.2 and fd00:0:0:1::2 unless
     * {@code flociEndpoint} is false.
     */
    private static Optional<String> onAnIpv6Network(String target, boolean flociEndpoint) {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        DockerClient client = Mockito.mock(DockerClient.class);
        InspectNetworkCmd inspect = Mockito.mock(InspectNetworkCmd.class, Mockito.RETURNS_SELF);
        when(docker.getDockerClient()).thenReturn(client);
        when(client.inspectNetworkCmd()).thenReturn(inspect);
        Network.ContainerNetworkConfig endpoint = flociEndpoint
                ? endpointAt("10.0.0.2/16", "fd00:0:0:1::2/64") : endpointAt("10.0.1.9/16", "fd00:0:0:1::9/64");
        Network network = vpcNetwork(Map.of(flociEndpoint ? "floci" : "instance", endpoint),
                new Network.Ipam.Config().withSubnet("10.0.0.0/16").withGateway("10.0.0.1"),
                new Network.Ipam.Config().withSubnet("fd00:0:0:1::/64").withGateway("fd00:0:0:1::1"));
        when(inspect.exec()).thenReturn(network);
        return manager(docker, Mockito.mock(ContainerReachableEndpoint.class), Mockito.mock(BackendNetworks.class))
                .staticTargetOnTheHostSide(scraperConfigured(job("static_configs:\n      - targets: ['" + target
                        + "']\n")), VPC_NETWORK, "10.0.0.2");
    }

    /** A configuration of one job, {@code job_name: j}, whose other members are {@code body}. */
    private static String job(String body) {
        return "scrape_configs:\n  - job_name: j\n    " + body;
    }

    private static Optional<String> refusal(String yaml) {
        Scraper scraper = new Scraper();
        scraper.setConfigurationBlob(Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return ScraperCollectorManager.configurationRefusal(scraper);
    }

    /** {@link #refusal} of a scraper of a VPC source. */
    private static Optional<String> vpcRefusal(String yaml) {
        Scraper scraper = scraperConfigured(yaml);
        scraper.setSource("{\"vpcConfiguration\": {\"subnetIds\": [\"subnet-1\"]}}");
        return ScraperCollectorManager.configurationRefusal(scraper);
    }

    private static Optional<String> configuration(String yaml, String flociBaseUrl) {
        Scraper scraper = new Scraper();
        scraper.setConfigurationBlob(Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return ScraperCollectorManager.configuration(scraper, WORKSPACE, flociBaseUrl, null);
    }

    private static Optional<String> configuration(String yaml) {
        Scraper scraper = new Scraper();
        scraper.setConfigurationBlob(Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return ScraperCollectorManager.configuration(scraper, WORKSPACE, FLOCI, null);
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

        verify(docker).removeIfExistsStrict(endsWith("aps-scraper-s-1-exporter"));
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
        order.verify(docker).removeIfExistsStrict("floci-aps-scraper-s-1-exporter");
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
        Scraper scraper = cloudWatchScraper("s-1");
        scraper.setExporters("[{\"kafkaConfiguration\":{\"clusterArn\":\"" + kafkaCluster + "\"}}]");
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, msk, redpanda);
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                new ScraperCollectorManager.ExporterRun("kafka-exporter-image", KafkaExporter.command(
                        first.bootstrap(), KafkaExporter.unchecked(KAFKA_GRANTS,
                                ManagedExporter.of(scraper.getExporters()).configuration())), first, Map.of()));

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "the same broker keeps the collector");
        manager.refresh();

        assertFalse(manager.runs(scraper.getArn()));
        InOrder order = Mockito.inOrder(docker);
        order.verify(docker).stopAndConfirmRemoved("e-1", null, 5, true);
        order.verify(docker).stopAndConfirmRemoved(Mockito.eq("c-1"), Mockito.any(), Mockito.eq(5), Mockito.eq(true));
    }

    // Catches: a collector left reading a topic the cluster's policy no longer allows the scraper's service-linked
    // role, or what it reads decided for another role than that one.
    @Test
    void aCollectorWhoseClusterPolicyStopsAllowingATopicRestartsWithItsExporterFirstOut() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(), Mockito.anyBoolean()))
                .thenReturn(true);
        MskCluster cluster = kafkaCluster();
        RedpandaManager redpanda = listingBroker(cluster);
        RoleResourceAccessAuthorizer roleAccess = allowingTheServiceRole();
        when(roleAccess.resourceRefusal(SERVICE_ROLE, "kafka-cluster:DescribeTopic",
                "arn:aws:kafka:eu-west-1:000000000000:topic/orders/abcd-1/payments", "eu-west-1"))
                .thenReturn(Optional.empty(), Optional.of("the cluster's policy no longer allows it"));
        Scraper scraper = kafkaScraper();
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, mskWith(cluster), redpanda, null, rotatingSessions(),
                roleAccess);
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                everythingListedRun(scraper));

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "a policy allowing everything keeps the collector");
        manager.refresh();

        assertFalse(manager.runs(scraper.getArn()));
        InOrder order = Mockito.inOrder(docker);
        order.verify(docker).stopAndConfirmRemoved("e-1", null, 5, true);
        order.verify(docker).stopAndConfirmRemoved(Mockito.eq("c-1"), Mockito.any(), Mockito.eq(5), Mockito.eq(true));
    }

    // Catches: a collector and its exporter stopped because the broker failed once to list what the policy is decided
    // on, which says nothing of what the policy allows, so a busy broker leaves a gap in the scraper's metrics.
    @Test
    void aBrokerThatFailsToListKeepsTheCollectorAndItsExporterAsTheyRun() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        MskCluster cluster = kafkaCluster();
        RedpandaManager redpanda = listingBroker(cluster);
        when(redpanda.listTopics(cluster)).thenReturn(Optional.empty(), Optional.of(List.of("orders", "payments")));
        Scraper scraper = kafkaScraper();
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, mskWith(cluster), redpanda, null, rotatingSessions(),
                allowingTheServiceRole());
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                everythingListedRun(scraper));

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "a broker that fails to list keeps the exporter as it runs");
        manager.refresh();

        assertTrue(manager.runs(scraper.getArn()), "listing again, it reads what it read");
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());
    }

    // Catches: an exporter restarted while the domain it reads is the one it was, or one left reading a domain
    // recreated under the same name, which "gets a new endpoint" that AWS's scraper does not follow until an update.
    @Test
    void aCollectorKeepsItsOpenSearchExporterOnTheResolvedDomainAndNotOnARecreatedOne() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(), Mockito.anyBoolean()))
                .thenReturn(true);
        OpenSearchService openSearch = Mockito.mock(OpenSearchService.class);
        when(openSearch.findDomainForAccount("000000000000", DOMAIN_ARN))
                .thenReturn(Optional.of(domain(1, "os-1")), Optional.of(domain(2, "os-1")));
        when(openSearch.servedHost(any())).thenReturn(DOMAIN_HOST);
        Scraper scraper = openSearchScraper();
        scraper.setOpenSearchDomainCreatedAt(created(1));
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, openSearch);
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                new ScraperCollectorManager.ExporterRun("opensearch-exporter-image",
                        OpenSearchExporter.command(DOMAIN_HOST, 4566), null, Map.of(), DOMAIN_HOST));

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()), "the resolved domain keeps the collector");
        manager.refresh();

        assertFalse(manager.runs(scraper.getArn()), "a recreated domain is not the one the scraper resolved");
        InOrder order = Mockito.inOrder(docker);
        order.verify(docker).stopAndConfirmRemoved("e-1", null, 5, true);
        order.verify(docker).stopAndConfirmRemoved(Mockito.eq("c-1"), Mockito.any(), Mockito.eq(5), Mockito.eq(true));
    }

    // Catches: a scraper running for a domain its collector cannot collect from as AWS's does, or one that resolves
    // the domain again on every start and so follows a recreated domain AWS's scraper does not.
    @Test
    void aScrapersOpenSearchDomainIsResolvedOnceAndOnlyWhenItCanBeCollectedFrom() {
        Domain deleted = domain(0, "os-0");
        deleted.setDeleted(true);
        Domain open = domain(1, "os-1");
        open.setVpcOptions(null);
        OpenSearchService openSearch = Mockito.mock(OpenSearchService.class);
        when(openSearch.findDomainForAccount("000000000000", DOMAIN_ARN)).thenReturn(Optional.empty(),
                Optional.of(deleted), Optional.of(open), Optional.of(domain(3, "os-3")));
        Scraper scraper = openSearchScraper();
        ScraperCollectorManager manager = renewingManager(Mockito.mock(ContainerLifecycleManager.class),
                Mockito.mock(ContainerCredentialsEndpoint.class), Clock.fixed(MINTED, ZoneOffset.UTC), scraper,
                openSearch);
        ManagedExporter exporter = ManagedExporter.of(scraper.getExporters());

        assertTrue(manager.resolveDomain("111111111111", scraper, exporter).orElseThrow()
                .endsWith("Floci collects only from the scraper's own account."));
        assertTrue(manager.resolveDomain("000000000000", scraper, exporter).orElseThrow().endsWith("does not exist."));
        assertTrue(manager.resolveDomain("000000000000", scraper, exporter).orElseThrow().endsWith("does not exist."));
        assertTrue(manager.resolveDomain("000000000000", scraper, exporter).orElseThrow().contains("public access"));
        assertNull(scraper.getOpenSearchDomainCreatedAt());
        assertEquals(Optional.empty(), manager.resolveDomain("000000000000", scraper, exporter));
        assertEquals(created(3), scraper.getOpenSearchDomainCreatedAt());
        assertEquals(Optional.empty(), manager.resolveDomain("000000000000", scraper, exporter));

        verify(openSearch, Mockito.times(4)).findDomainForAccount("000000000000", DOMAIN_ARN);
    }

    // Catches: a domain with fine-grained access control left unresolved, or its exporter given anything but the
    // domain's host and no credentials: AWS's collector reads it unsigned like any other, and the plugin refuses it.
    @Test
    void aDomainWithFineGrainedAccessControlIsResolvedAndReadUnsigned() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        Domain guarded = domain(1, "os-1");
        guarded.setSecurityPluginEnabled(true);
        OpenSearchService openSearch = Mockito.mock(OpenSearchService.class);
        when(openSearch.findDomainForAccount("000000000000", DOMAIN_ARN)).thenReturn(Optional.of(guarded));
        when(openSearch.servedHost(guarded)).thenReturn(DOMAIN_HOST);
        Scraper scraper = openSearchScraper();
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                Clock.fixed(MINTED, ZoneOffset.UTC), scraper, openSearch);

        assertEquals(Optional.empty(),
                manager.resolveDomain("000000000000", scraper, ManagedExporter.of(scraper.getExporters())));
        assertEquals(created(1), scraper.getOpenSearchDomainCreatedAt());
        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", true, false, "e-1",
                new ScraperCollectorManager.ExporterRun("opensearch-exporter-image",
                        List.of("--es.uri=http://" + DOMAIN_HOST + ":4566", "--es.all", "--es.indices",
                                "--es.indices_settings", "--es.shards", "--collector.clustersettings"), null,
                        Map.of(), DOMAIN_HOST));
        manager.refresh();

        assertTrue(manager.runs(scraper.getArn()), "the exporter reading the domain unsigned is the one it wants");
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());
    }

    @Test
    void withoutADockerDaemonACollectorDockerDidNotRemoveWaits() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null, "owner-1");

        manager.removeLeftovers();

        verify(docker, never()).stopAndRemoveStrict(anyString(), Mockito.any());
    }

    // Catches: a closed account's collector left running, with its sessions still valid and its address held.
    @Test
    void purgingAnAccountStopsItsCollectorAndRevokesItsSessions() {
        Map<String, SessionCredential> registered = new ConcurrentHashMap<>();
        Start start = new Start("scrape_configs: []\n", recordingIam(registered));
        assertEquals(Optional.empty(), start.run());
        assertTrue(start.runs());
        assertFalse(registered.isEmpty());

        start.purge();

        assertFalse(start.runs());
        assertTrue(registered.isEmpty(), registered.keySet().toString());
        verify(start.docker).stopAndConfirmRemoved(Mockito.eq("c-1"), any(), Mockito.eq(5), Mockito.eq(true));
        verify(start.endpoint).release(anyString());
    }

    // Catches: a purge that stops every account's collectors, or one that wipes the shared state.
    @Test
    void purgingAnAccountLeavesAnotherAccountsCollectorRunning() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        when(docker.stopAndConfirmRemoved(anyString(), any(), anyInt(), Mockito.anyBoolean())).thenReturn(true);
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED);
        Scraper own = cloudWatchScraper("s-1");
        Scraper another = cloudWatchScraper("s-2");
        another.setArn("arn:aws:aps:eu-west-1:111111111111:scraper/s-2");
        ScraperCollectorManager manager = renewingManager(docker, Mockito.mock(ContainerCredentialsEndpoint.class),
                clock, own);
        another.setRoleArn(own.getRoleArn());
        manager.keepRunning("000000000000", "eu-west-1", own, namedCluster(), "c-1", true, false);
        manager.keepRunning("111111111111", "eu-west-1", another, namedCluster(), "c-2", true, false);

        manager.purgeAccount("000000000000");

        assertFalse(manager.runs(own.getArn()));
        assertTrue(manager.runs(another.getArn()));
        verify(docker).stopAndConfirmRemoved("c-1", null, 5, true);
        verify(docker, never()).stopAndConfirmRemoved(Mockito.eq("c-2"), any(), anyInt(), Mockito.anyBoolean());
    }

    // Catches: a collector Docker did not confirm removed, which may still run, left behind by the purge, or one of
    // another account removed with it.
    @Test
    void purgingAnAccountRemovesItsCollectorsDockerDidNotConfirmRemovedAndNoOthers() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        ScraperCollectorManager manager = manager(docker, null, endpoint);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null, "owner-1", "e-1");
        manager.keepUnremoved("arn:aws:aps:eu-west-1:111111111111:scraper/s-2", "s-2", "c-2", null, "owner-2");

        manager.purgeAccount("000000000000");
        manager.purgeAccount("000000000000");

        InOrder order = Mockito.inOrder(docker, endpoint);
        order.verify(docker).stopAndRemoveStrict("e-1", null);
        order.verify(docker).stopAndRemoveStrict("c-1", null);
        order.verify(endpoint).release("owner-1");
        verify(docker, Mockito.times(1)).stopAndRemoveStrict("c-1", null);
        verify(docker, never()).stopAndRemoveStrict(Mockito.eq("c-2"), any());
        verify(endpoint, never()).release("owner-2");
    }

    // Catches: a purge reported done while Docker still has the container, so it is never tried again.
    @Test
    void aCollectorDockerCannotRemoveFailsThePurgeUntilItIsGone() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        Mockito.doThrow(new IllegalStateException("Docker did not remove it")).doNothing().when(docker)
                .stopAndRemoveStrict("c-1", null);
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        ScraperCollectorManager manager = manager(docker, null, endpoint);
        manager.keepUnremoved("arn:aws:aps:eu-west-1:000000000000:scraper/s-1", "s-1", "c-1", null, "owner-1");

        assertThrows(IllegalStateException.class, () -> manager.purgeAccount("000000000000"));
        // The container may still answer at its link-local address: no other container takes it yet.
        verify(endpoint, never()).release(anyString());
        manager.purgeAccount("000000000000");

        verify(docker, Mockito.times(2)).stopAndRemoveStrict("c-1", null);
        verify(endpoint).release("owner-1");
    }

    // Catches: a collector this process no longer tracks, such as one a failed removal of its start left, outliving
    // the account; or a container of another account, another Floci or another component removed with it.
    @Test
    void purgingAnAccountRemovesTheContainersCarryingItsLabelsOnly() {
        Start start = new Start("scrape_configs: []\n");
        assertEquals(Optional.empty(), start.run());
        String owner = ContainerStorageHelper.ownerIdentity(start.config);
        Container unlabelled = Mockito.mock(Container.class);
        when(unlabelled.getId()).thenReturn("unlabelled");
        when(unlabelled.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "aps"));
        start.listing(List.of(
                labelled("own", "000000000000", owner, ScraperCollectorManager.COMPONENT),
                labelled("of-another-account", "111111111111", owner, ScraperCollectorManager.COMPONENT),
                labelled("of-another-floci", "000000000000", "another-floci/1", ScraperCollectorManager.COMPONENT),
                labelled("of-another-component", "000000000000", owner, "cortex"),
                unlabelled));

        start.purge();

        verify(start.docker).removeIfExistsStrict("own", true);
        verify(start.docker, never()).removeIfExistsStrict(Mockito.eq("of-another-account"), Mockito.anyBoolean());
        verify(start.docker, never()).removeIfExistsStrict(Mockito.eq("of-another-floci"), Mockito.anyBoolean());
        verify(start.docker, never()).removeIfExistsStrict(Mockito.eq("of-another-component"),
                Mockito.anyBoolean());
        verify(start.docker, never()).removeIfExistsStrict(Mockito.eq("unlabelled"), Mockito.anyBoolean());
    }

    // Catches: the labels a start gives its containers are not the ones a purge looks for, so none is ever removed.
    @Test
    void theContainersAStartLabelsAreTheOnesAPurgeOfItsAccountRemoves() {
        Start start = new Start("scrape_configs: []\n");
        assertEquals(Optional.empty(), start.run());
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.captor();
        verify(start.spec).withLabels(labels.capture());
        Container created = Mockito.mock(Container.class);
        when(created.getId()).thenReturn("created");
        when(created.getLabels()).thenReturn(labels.getValue());
        start.listing(List.of(created));

        start.purge();

        verify(start.docker).removeIfExistsStrict("created", true);
    }

    // Catches: a collector started after its account was purged, which nothing would remove again.
    @Test
    void aStartOfAPurgedAccountBringsUpNothingUntilTheNextReset() {
        Start start = new Start("scrape_configs: []\n");
        start.purge();

        assertThrows(ScraperCollectors.Stopped.class, start::run);
        verify(start.docker, never()).createAndStart(any(), Mockito.<Consumer<String>>any());

        start.reset();
        assertEquals(Optional.empty(), start.run());
        assertTrue(start.runs());
    }

    // Catches: a start in progress when the purge runs, which registers its collector after the purge swept the
    // account's, or creates a container no purge removes: the purge is reported failed and the start is stopped.
    @Test
    void aStartInProgressFailsThePurgeOfItsAccountAndKeepsNoCollector() throws Exception {
        Start start = new Start("scrape_configs: []\n");
        CountDownLatch inCreate = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        start.createWaits(inCreate, proceed);
        CompletableFuture<Optional<String>> started = CompletableFuture.supplyAsync(start::run);
        assertTrue(inCreate.await(5, TimeUnit.SECONDS));

        assertThrows(IllegalStateException.class, start::purge);
        proceed.countDown();
        ExecutionException stopped = assertThrows(ExecutionException.class, () -> started.get(5, TimeUnit.SECONDS));

        assertInstanceOf(ScraperCollectors.Stopped.class, stopped.getCause());
        assertFalse(start.runs());
        verify(start.docker, atLeastOnce()).stopAndConfirmRemoved(Mockito.eq("c-1"), any(), Mockito.eq(5),
                Mockito.eq(true));
        // Nothing of the account is left running or starting, so the purge is done on its next try.
        start.purge();
    }

    // Catches: a purge of an account that never ran a collector listing or removing the containers of Docker's daemon.
    @Test
    void purgingAnAccountThatRanNoCollectorAsksNothingOfDocker() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        ScraperCollectorManager manager = manager(docker);

        manager.purgeAccount("000000000000");

        verifyNoInteractions(docker);
    }

    private static Container labelled(String id, String accountId, String owner, String component) {
        Container container = Mockito.mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(Map.of(
                ContainerStorageHelper.SERVICE_LABEL, "aps",
                ContainerStorageHelper.OWNER_LABEL, owner,
                ContainerStorageHelper.ACCOUNT_LABEL, accountId,
                ContainerStorageHelper.COMPONENT_LABEL, component));
        return container;
    }

    @Test
    void aCloudWatchCollectorHandedKeysStopsOnceTheyRotateForTheReconcileToStartItWithTheNext() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        when(docker.getDockerClient()).thenReturn(Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS));
        when(docker.stopAndConfirmRemoved("c-1", null, 5, true)).thenReturn(true);
        ContainerCredentialsEndpoint endpoint = Mockito.mock(ContainerCredentialsEndpoint.class);
        Clock clock = Mockito.mock(Clock.class);
        // Started, a minute later, then within the last five minutes of its session.
        when(clock.instant()).thenReturn(MINTED, MINTED.plusSeconds(60), MINTED.plusSeconds(SESSION_SECONDS - 60));
        Scraper scraper = cloudWatchScraper("s-1");
        ScraperCollectorManager manager = renewingManager(docker, endpoint, clock, scraper);
        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", true, true);

        manager.refresh();
        assertTrue(manager.runs(scraper.getArn()));
        verify(docker, never()).stopAndConfirmRemoved(anyString(), Mockito.any(), Mockito.anyInt(),
                Mockito.anyBoolean());

        manager.refresh();
        assertFalse(manager.runs(scraper.getArn()));
        verify(docker).stopAndConfirmRemoved("c-1", null, 5, true);
        verify(endpoint).release(anyString());
    }

    @Test
    void aCloudWatchCollectorReadingTheEndpointKeepsRunningAsItsSessionRotates() {
        ContainerLifecycleManager docker = Mockito.mock(ContainerLifecycleManager.class);
        DockerClient client = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(docker.getDockerClient()).thenReturn(client);
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED, MINTED.plusSeconds(SESSION_SECONDS - 60));
        Scraper scraper = cloudWatchScraper("s-1");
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
        Scraper scraper = cloudWatchScraper("s-1");
        EcsTaskRoleCredentials sessions = Mockito.mock(EcsTaskRoleCredentials.class);
        ScraperCollectorManager manager = renewingManager(Mockito.mock(ContainerLifecycleManager.class),
                Mockito.mock(ContainerCredentialsEndpoint.class), clock, scraper, sessions);

        manager.keepRunning("000000000000", "eu-west-1", scraper, namedCluster(), "c-1", true, false);

        verify(sessions).issue(endsWith("#writer#" + scraper.getRoleArn()), Mockito.eq(scraper.getRoleArn()),
                Mockito.eq("000000000000"), Mockito.eq("s-1"),
                Mockito.eq(ScraperCollectorManager.putMetricDataOnly(DATASET)), Mockito.any(), Mockito.eq(MINTED));
    }

    // Catches: a collector with a Kafka exporter kept with an unlimited writer session, or a session issued for the
    // exporter, which reads the broker with none.
    @Test
    void aCollectorWithAKafkaExporterHasOnlyItsRemoteWriteSession() {
        Clock clock = Mockito.mock(Clock.class);
        when(clock.instant()).thenReturn(MINTED);
        Scraper scraper = scraper("s-1");
        scraper.setDestination("{\"ampConfiguration\": {\"workspaceArn\": \"" + WORKSPACE + "\"}}");
        scraper.setExporters("[{\"kafkaConfiguration\": {\"clusterArn\": \"" + KAFKA_CLUSTER + "\"}}]");
        EcsTaskRoleCredentials sessions = Mockito.mock(EcsTaskRoleCredentials.class);
        ScraperCollectorManager manager = renewingManager(Mockito.mock(ContainerLifecycleManager.class),
                Mockito.mock(ContainerCredentialsEndpoint.class), clock, scraper, sessions,
                Mockito.mock(MskService.class), Mockito.mock(RedpandaManager.class), null);

        manager.keepRunning("000000000000", "eu-west-1", scraper, null, "c-1", false, false, "e-1",
                new ScraperCollectorManager.ExporterRun("kafka-exporter-image", List.of(),
                        new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.4"), Map.of()));

        verify(sessions).issue(endsWith("#writer#" + scraper.getRoleArn()), Mockito.eq(scraper.getRoleArn()),
                Mockito.eq("000000000000"), Mockito.eq("s-1"),
                Mockito.eq(ScraperCollectorManager.remoteWriteOnly(WORKSPACE)), Mockito.any(), Mockito.eq(MINTED));
        verify(sessions, Mockito.times(1)).issue(anyString(), anyString(), anyString(), anyString(), Mockito.any(),
                Mockito.any(), Mockito.any());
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
                redpanda, null);
    }

    /** {@link #renewingManager} issuing its roles' sessions through {@code sessions}. */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, EcsTaskRoleCredentials sessions) {
        return renewingManager(docker, endpoint, clock, scraper, sessions, null, null, null);
    }

    /** {@link #renewingManager} finding OpenSearch domains in {@code openSearch}. */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, OpenSearchService openSearch) {
        return renewingManager(docker, endpoint, clock, scraper, Mockito.mock(EcsTaskRoleCredentials.class), null,
                null, openSearch);
    }

    /**
     * {@link #renewingManager} with every one of those, its exporters' images named {@code kafka-exporter-image} and
     * {@code opensearch-exporter-image}, on Docker's default network.
     */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, EcsTaskRoleCredentials sessions,
                                                           MskService msk, RedpandaManager redpanda,
                                                           OpenSearchService openSearch) {
        return renewingManager(docker, endpoint, clock, scraper, msk, redpanda, openSearch, rotating(sessions));
    }

    /** Role sessions that rotate as {@link EcsTaskRoleCredentials} rotates them, each role's at one path. */
    private static EcsTaskRoleCredentials rotatingSessions() {
        return rotating(Mockito.mock(EcsTaskRoleCredentials.class));
    }

    /** {@code sessions}, a mock, issuing the sessions of {@link #rotatingSessions}. */
    private static EcsTaskRoleCredentials rotating(EcsTaskRoleCredentials sessions) {
        // Each role's session is issued with its session policy, null for the source's.
        when(sessions.issue(anyString(), anyString(), anyString(), anyString(), Mockito.any(), Mockito.any(),
                Mockito.any()))
                .thenReturn(Optional.of("/v2/credentials/1"));
        Instant rotated = MINTED.plusSeconds(SESSION_SECONDS - 300);
        when(sessions.resolveByPath(Mockito.eq("/v2/credentials/1"), Mockito.any())).thenAnswer(call ->
                Optional.of(session(call.<Instant>getArgument(1).isBefore(rotated) ? "ASIAFIRST" : "ASIANEXT")));
        return sessions;
    }

    /** {@link #renewingManager} with its role sessions issued by {@code sessions}. */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, MskService msk, RedpandaManager redpanda,
                                                           OpenSearchService openSearch,
                                                           EcsTaskRoleCredentials sessions) {
        return renewingManager(docker, endpoint, clock, scraper, msk, redpanda, openSearch, sessions, null);
    }

    /**
     * {@link #renewingManager} under IAM enforcement when {@code roleAccess} is given, which decides what the
     * scraper's service-linked role, {@link #SERVICE_ROLE}, may read.
     */
    private static ScraperCollectorManager renewingManager(ContainerLifecycleManager docker,
                                                           ContainerCredentialsEndpoint endpoint, Clock clock,
                                                           Scraper scraper, MskService msk, RedpandaManager redpanda,
                                                           OpenSearchService openSearch,
                                                           EcsTaskRoleCredentials sessions,
                                                           RoleResourceAccessAuthorizer roleAccess) {
        scraper.setRoleArn(SERVICE_ROLE);
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(roleAccess != null);
        when(config.services().aps().kafkaExporterImage()).thenReturn("kafka-exporter-image");
        when(config.services().aps().opensearchExporterImage()).thenReturn("opensearch-exporter-image");
        ContainerBuilder containers = Mockito.mock(ContainerBuilder.class);
        when(containers.resolveDockerNetwork(Mockito.any())).thenReturn(Optional.empty());
        ContainerReachableEndpoint floci = Mockito.mock(ContainerReachableEndpoint.class);
        when(floci.port()).thenReturn(4566);
        return new ScraperCollectorManager(containers, docker, config, null, null, null, null, sessions, endpoint,
                floci, null, null, msk, redpanda, openSearch, null, null, roleAccess, clock);
    }

    /** The MSK cluster {@link #KAFKA_CLUSTER}. */
    private static MskCluster kafkaCluster() {
        MskCluster cluster = new MskCluster();
        cluster.setClusterArn(KAFKA_CLUSTER);
        return cluster;
    }

    private static MskService mskWith(MskCluster cluster) {
        MskService msk = Mockito.mock(MskService.class);
        when(msk.getClusterForAccount("000000000000", cluster.getClusterArn())).thenReturn(Optional.of(cluster));
        return msk;
    }

    /** The broker of {@code cluster} at {@link #BROKER}, listing topics orders and payments and group g1. */
    private static RedpandaManager listingBroker(MskCluster cluster) {
        RedpandaManager redpanda = Mockito.mock(RedpandaManager.class);
        when(redpanda.siblingBroker(cluster)).thenReturn(Optional.of(BROKER));
        when(redpanda.listTopics(cluster)).thenReturn(Optional.of(List.of("orders", "payments")));
        when(redpanda.listGroups(cluster)).thenReturn(Optional.of(List.of("g1")));
        return redpanda;
    }

    /** IAM allowing {@link #SERVICE_ROLE} whatever it asks in eu-west-1, and refusing any other role. */
    private static RoleResourceAccessAuthorizer allowingTheServiceRole() {
        RoleResourceAccessAuthorizer roleAccess = Mockito.mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.resourceRefusal(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of("not the scraper's service-linked role"));
        when(roleAccess.resourceRefusal(Mockito.eq(SERVICE_ROLE), anyString(), anyString(), Mockito.eq("eu-west-1")))
                .thenReturn(Optional.empty());
        return roleAccess;
    }

    /** Scraper {@code s-1} with a managed Kafka exporter reading {@link #KAFKA_CLUSTER}. */
    private static Scraper kafkaScraper() {
        Scraper scraper = cloudWatchScraper("s-1");
        scraper.setExporters("[{\"kafkaConfiguration\":{\"clusterArn\":\"" + KAFKA_CLUSTER + "\"}}]");
        return scraper;
    }

    /** The run of {@code scraper}'s exporter against {@link #BROKER} reading all {@link #listingBroker} lists. */
    private static ScraperCollectorManager.ExporterRun everythingListedRun(Scraper scraper) {
        KafkaExporter.Access access = KafkaExporter.access(KAFKA_GRANTS, KAFKA_CLUSTER,
                ManagedExporter.of(scraper.getExporters()).configuration(),
                member -> Optional.of(member.equals(KafkaExporter.TOPIC_FILTER) ? List.of("orders", "payments")
                        : List.of("g1")), (action, arn) -> true).orElseThrow();
        return new ScraperCollectorManager.ExporterRun("kafka-exporter-image",
                KafkaExporter.command(BROKER.bootstrap(), access), BROKER, ScraperCollectorManager.keptByLabel(access));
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
                null, null, null, null, null, null, null, null, null, null, null, null, null, null);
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
                null, eks, null, null, null, endpoint, null, null, null, null, null, null, null, null, null);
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

    /** As {@link #scraper}, writing to {@link #DATASET}, as a CloudWatch collector's scraper does. */
    private static Scraper cloudWatchScraper(String scraperId) {
        Scraper scraper = scraper(scraperId);
        scraper.setDestination("{\"cloudWatchConfiguration\": {\"datasetArn\": \"" + DATASET + "\"}}");
        return scraper;
    }

    private static Scraper openSearchScraper() {
        Scraper scraper = cloudWatchScraper("s-1");
        scraper.setExporters("[{\"openSearchConfiguration\":{\"domainArn\":\"" + DOMAIN_ARN + "\"}}]");
        return scraper;
    }

    /**
     * The domain {@link #DOMAIN_ARN} names, with VPC access, as created the {@code n}th time: every one has its ARN's
     * {@code DomainId}, as OpenSearch gives a domain created again under its name, and its node runs in
     * {@code containerId}.
     */
    private static Domain domain(int n, String containerId) {
        Domain domain = new Domain();
        domain.setDomainId("000000000000/logs");
        domain.setCreatedAt(created(n));
        domain.setArn(DOMAIN_ARN);
        domain.setContainerId(containerId);
        domain.setVpcOptions(new VpcOptions());
        return domain;
    }

    private static SecurityGroup group(String groupId) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(groupId);
        group.setVpcId("vpc-1");
        return group;
    }

    /** When the domain {@link #DOMAIN_ARN} names was created the {@code n}th time. */
    private static Instant created(int n) {
        return Instant.parse("2026-12-22T10:00:00.123456789Z").plusSeconds(n);
    }
}
