package io.floci.aws.services.aps;

import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.EksTokens;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource;
import io.floci.aws.core.common.docker.AccountContainers;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerReconciler;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupPolicy;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ec2.WorkloadSecurityGroups;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.RedpandaManager;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.opensearch.OpenSearchDomainClients;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Runs each scraper's collector as a Prometheus agent container ({@code floci.services.aps.scraper-image}) inside its
 * EKS cluster's VPC, as AWS's agentless collector scrapes from network interfaces in the scraper's subnets: the
 * container joins the VPC's Docker network at an address leased from the scraper's first subnet that has one, and
 * reaches the API server at the node's VPC address, where the cluster's private endpoint answers.
 *
 * <p>The container runs on that network alone: it leaves the network Docker created it on before it starts, and is
 * never on Floci's shared workload network. From there it reaches Floci at Floci's own address on the VPC network,
 * which Floci running in a container joins, or, with Floci running natively or on host networking, at the Docker host
 * through the network's gateway. A collector that would reach Floci no other way is not started.
 *
 * <p>Its configuration stays in its cluster, as an AWS managed collector's does ({@link #outsideItsCluster}).
 *
 * <p>The agent discovers and scrapes through the in-cluster configuration: {@code kubernetes.default.svc} names the
 * node, and the service account folder holds the cluster's CA and an EKS token of the scraper's source role, which a
 * tick renews well inside its 15 minutes; the agent reads the token per request. Its {@code remote_write}, put in
 * place of any the configuration has, sends what it collects to the workspace's remote write endpoint on Floci, signed
 * SigV4 as the scraper's writer role, from a session file a {@code credential_process} reads, renewed as
 * {@link EcsTaskRoleCredentials} rotates it. The sessions are minted as a CodeBuild build's are, and revoked with the
 * collector. Each session after a collector's first is minted only while its roles still let it act as them, decided
 * as at its start ({@link #roleRefusal}): a trust changed while it runs refuses its next sessions, and the ones it has
 * keep working until they end.
 *
 * <p>A scraper writing to a CloudWatch dataset runs a {@link CloudWatchCollector} instead, an OpenTelemetry collector
 * that discovers and scrapes the same way, runs on its VPC's network alone as the agent does, and exports OTLP to
 * Floci's CloudWatch metrics endpoint at the same address the agent writes to. Its image has no shell for a
 * {@code credential_process}, so it is handed the writer's session as keys ({@link #handWriterSession}), and restarts
 * with the next one once {@link EcsTaskRoleCredentials} rotates it.
 *
 * <p>Either collector's configuration is checked ({@link #configurationRefusal}) before any session is minted or
 * container made, and built only once the collector is on its VPC's network, where it learns Floci's address.
 *
 * <p>A scraper of a VPC source, "VPC-based sources that support DNS-based service discovery" in the model's words,
 * runs the same collector in a subnet of the VPC, without the in-cluster parts: its configuration names what it scrapes.
 * A scraper with a {@link ManagedExporter} also runs it in the collector's network namespace, which the configuration's
 * job of its name scrapes: an {@link OpenSearchExporter} against the OpenSearch domain resolved when the scraper was
 * created or last updated, at the domain's own host, which Floci serves on the VPC's network. Each of its requests is
 * decided there: whether the scraper resolved that domain and the domain's security groups admit the collector
 * ({@link #mayReach}), then the domain's access policy, as any unsigned request's. A {@link KafkaExporter} would read
 * the MSK cluster's broker; while no broker is on its VPC's network, it is refused ({@link #exporterRefused}).
 *
 * <p>A collector is up once it loaded its configuration; one it refuses gives its error as the reason.
 */
@ApplicationScoped
public class ScraperCollectorManager
        implements ScraperCollectors, ContainerTeardown, VpcDependencyProvider, DnsClientVpcSource,
        OpenSearchDomainClients, WorkloadSecurityGroups, AccountPurgeable {

    private static final String SERVICE = "aps";
    static final String COMPONENT = "aps-scraper";
    static final String API_SERVER_HOST = "kubernetes.default.svc";
    /** Docker's name of the host, which {@link ContainerReachableEndpoint} gives where it knows no address of it. */
    private static final String DOCKER_HOST_NAME = "host.docker.internal";
    static final String SERVICE_ACCOUNT = "var/run/secrets/kubernetes.io/serviceaccount";
    static final String CONFIG_FILE = "etc/floci/scraper.yml";
    static final String AWS_CONFIG_FILE = "etc/floci/aws-config";
    static final String CREDENTIALS_FILE = "etc/floci/credentials.json";
    static final String LOADED = "Completed loading of configuration file";
    static final String LOAD_FAILED = "Error loading config";
    /** Where the agent's web API listens: the container's loopback, so no other container reaches it. */
    static final String WEB_LISTEN_ADDRESS = "127.0.0.1:9090";
    /** What a scraper's managed exporter is named after its collector with. */
    static final String EXPORTER_SUFFIX = "-exporter";
    /**
     * Why a scraper with a managed Kafka exporter is refused, at CreateScraper and UpdateScraper and by {@link #start}:
     * the exporter shares its collector's network namespace, on the VPC's network alone, and {@link #exporterRun}
     * points it at the broker's listener on MSK's own network, not at the brokers' addresses in their VPC.
     */
    static final String KAFKA_EXPORTER_REFUSED = "Floci does not run the managed Kafka exporter.";
    static final String NOT_A_MAPPING = "The scrape configuration is not a YAML mapping.";
    static final String UNREADABLE = "The scrape configuration is not YAML that can be read.";
    /** The only files a scrape job may read: the cluster's service account token and CA, which Floci copies in. */
    static final Set<String> SERVICE_ACCOUNT_FILES = Set.of("/" + SERVICE_ACCOUNT + "/token",
            "/" + SERVICE_ACCOUNT + "/ca.crt");
    /** The service discovery an AWS managed collector supports, the user guide's only {@code <*_sd_config>}. */
    static final String KUBERNETES_SD_CONFIGS = "kubernetes_sd_configs";
    /** The one other service discovery, which a VPC source's collector has for Amazon MSK's brokers. */
    static final String DNS_SD_CONFIGS = "dns_sd_configs";
    /** The label a DNS name of an Amazon MSK cluster or broker holds before its Region. */
    private static final String MSK_LABEL = ".kafka.";
    /** Where an EKS source's collector discovers, as a refusal names it. */
    static final String IN_ITS_CLUSTER = "in its own Amazon EKS cluster";
    /** Where a VPC source's collector discovers, as a refusal names it. */
    static final String IN_ITS_VPC = "in the scraper's VPC, the VPC of its subnets";
    /** Where an EKS source's collector's static IP targets are, as a refusal names it. */
    static final String IN_ITS_CLUSTERS_VPC = "in its own Amazon EKS cluster's VPC";
    /** Settings that send a job's requests somewhere other than their target, refused for every collector. */
    static final Set<String> EGRESS_SETTINGS = Set.of("proxy_url", "proxy_from_environment", "proxy_connect_header",
            "no_proxy", "oauth2");
    /** The job setting that has a scrape follow a target's redirect, to wherever it points. */
    static final String FOLLOW_REDIRECTS = "follow_redirects";
    /** The labels that set where a target is scraped, which a VPC source's configuration may not write. */
    static final Set<String> ADDRESS_LABELS = Set.of("__address__", "__scheme__");
    /** Why a VPC source's configuration may not rewrite where a target is scraped. */
    static final String VPC_TARGETS_AS_NAMED = "Floci takes no rule that rewrites where a VPC source's target is"
            + " scraped, so its collector scrapes the targets its configuration names";
    private static final Pattern IPV4 = Pattern.compile("(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d"
            + "|1\\d\\d|[1-9]?\\d)){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");
    /** Deeper than any scrape job's settings nest: what lies past it is refused unread. */
    private static final int MAX_DEPTH = 32;

    private static final Logger LOG = Logger.getLogger(ScraperCollectorManager.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    /** The flag of both exporters naming where their metrics listen. */
    private static final String LISTEN_ADDRESS = "--web.listen-address=";
    /** How long a started agent has to load its configuration. */
    private static final Duration LOAD_WAIT = Duration.ofSeconds(60);
    /** A token is renewed once it is this old, a third of the 15 minutes EKS accepts it for. */
    private static final Duration TOKEN_RENEWAL = Duration.ofSeconds(EksTokens.VALIDITY_SECONDS / 3);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final EksService eks;
    private final Ec2Service ec2;
    private final ApsService aps;
    private final EcsTaskRoleCredentials sessions;
    private final ContainerCredentialsEndpoint endpoint;
    private final ContainerReachableEndpoint floci;
    private final BackendNetworks networks;
    private final ScraperLogShipper logShipper;
    private final MskService msk;
    private final RedpandaManager redpanda;
    private final OpenSearchService openSearch;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleAssumptionAuthorizer roleAssumptions;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final VpcContainerLeases vpcLeases;
    /** Removes the collectors an earlier Floci left, warning once about a failure that repeats. */
    private final ContainerReconciler leftovers;
    private final Clock clock;
    /** The running collectors, by scraper ARN. */
    private final Map<String, Collector> running = new ConcurrentHashMap<>();
    /**
     * Collectors whose containers Docker did not confirm removed, by scraper ARN: they may still run, and keep their
     * VPC addresses until they are gone.
     */
    private final Map<String, Unremoved> unremoved = new ConcurrentHashMap<>();
    /**
     * The collectors Floci's resolver answers the Amazon MSK names of their own VPC alone ({@link #controlDependency}),
     * by the address each holds on its VPC's network: from its start until Docker is known to have removed it.
     */
    private final Map<String, Confined> dnsConfined = new ConcurrentHashMap<>();
    /**
     * The collectors whose exporter reads an OpenSearch domain, by the address each holds on its VPC's network, which
     * its exporter shares: from before either starts until Docker is known to have removed the collector.
     */
    private final Map<String, DomainReader> domainReaders = new ConcurrentHashMap<>();
    /** What a domain refused a scraper's exporter for, logged once each: the scraper's ARN and the reason. */
    private final Set<String> loggedRefusals = ConcurrentHashMap.newKeySet();
    /**
     * Whether the collectors an earlier Floci left are known gone. Until they are, a stop of a scraper a collector may
     * run for also removes the scraper's container by its name, so a delete waits for one that outlived a crash.
     */
    private volatile boolean leftoversGone;
    /** Held to register a started collector, and by a teardown to bump {@link #generation} before it sweeps. */
    private final Object registration = new Object();
    /** Bumped by each teardown, a reset's or the shutdown's, so a collector that started across one is not kept. */
    private long generation;
    private volatile boolean shuttingDown;
    /** The starts in progress, of every account, so a purge of one waits for what its own would still make. */
    private final Set<ActiveStart> starts = ConcurrentHashMap.newKeySet();
    /** The accounts a start was made for since the last reset: only they can have a collector's container. */
    private final Set<String> accountsWithCollectors = ConcurrentHashMap.newKeySet();
    /** The accounts purged since the last reset, which no start brings a collector up for. */
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();

    @Inject
    public ScraperCollectorManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                   EmulatorConfig config, RegionResolver regionResolver, EksService eks,
                                   Ec2Service ec2, ApsService aps, EcsTaskRoleCredentials sessions,
                                   ContainerCredentialsEndpoint endpoint, ContainerReachableEndpoint floci,
                                   BackendNetworks networks, ScraperLogShipper logShipper, MskService msk,
                                   RedpandaManager redpanda, OpenSearchService openSearch,
                                   ServiceRoleAuthorizer serviceRoles, RoleAssumptionAuthorizer roleAssumptions,
                                   RoleResourceAccessAuthorizer roleAccess) {
        this(containerBuilder, lifecycleManager, config, regionResolver, eks, ec2, aps, sessions, endpoint, floci,
                networks, logShipper, msk, redpanda, openSearch, serviceRoles, roleAssumptions, roleAccess,
                Clock.systemUTC());
    }

    /** {@link #ScraperCollectorManager} on {@code clock}, for tests that renew a collector's session. */
    ScraperCollectorManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                            EmulatorConfig config, RegionResolver regionResolver, EksService eks, Ec2Service ec2,
                            ApsService aps, EcsTaskRoleCredentials sessions, ContainerCredentialsEndpoint endpoint,
                            ContainerReachableEndpoint floci, BackendNetworks networks, ScraperLogShipper logShipper,
                            MskService msk, RedpandaManager redpanda, OpenSearchService openSearch,
                            ServiceRoleAuthorizer serviceRoles, RoleAssumptionAuthorizer roleAssumptions,
                            RoleResourceAccessAuthorizer roleAccess,
                            Clock clock) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.regionResolver = regionResolver;
        this.eks = eks;
        this.ec2 = ec2;
        this.aps = aps;
        this.sessions = sessions;
        this.endpoint = endpoint;
        this.floci = floci;
        this.networks = networks;
        this.logShipper = logShipper;
        this.msk = msk;
        this.redpanda = redpanda;
        this.openSearch = openSearch;
        this.serviceRoles = serviceRoles;
        this.roleAssumptions = roleAssumptions;
        this.roleAccess = roleAccess;
        this.vpcLeases = new VpcContainerLeases(ec2, "AMP scraper", lifecycleManager::getDockerClient);
        this.leftovers = new ContainerReconciler(lifecycleManager, config, LOG);
        this.clock = clock;
    }

    @Override
    public Optional<String> start(String accountId, String region, Scraper scraper) {
        ActiveStart active = new ActiveStart(accountId);
        starts.add(active);
        try {
            accountsWithCollectors.add(accountId);
            if (purgedAccounts.contains(accountId)) {
                throw new Stopped();
            }
            return startCollector(accountId, region, scraper);
        } finally {
            starts.remove(active);
        }
    }

    private Optional<String> startCollector(String accountId, String region, Scraper scraper) {
        Collector previous = running.remove(scraper.getArn());
        if (previous != null) {
            discard(previous);
        }
        long admitted;
        synchronized (registration) {
            if (shuttingDown) {
                throw new Stopped();
            }
            admitted = generation;
        }
        ManagedExporter exporter = ManagedExporter.of(scraper.getExporters());
        Optional<String> notRun = exporter == null ? Optional.empty() : exporterRefused(exporter.kind());
        if (notRun.isPresent()) {
            // Before anything is looked up, minted or made. CreateScraper and UpdateScraper refuse it too.
            return notRun;
        }
        JsonNode scraperSource = JSON.readTree(scraper.getSource());
        JsonNode network = scraperSource.path("eksConfiguration");
        Cluster cluster = null;
        if (network.isObject()) {
            String clusterArn = network.path("clusterArn").asString();
            Optional<String> elsewhere = ScraperLimits.otherRegion("Amazon EKS cluster", clusterArn, region);
            if (elsewhere.isPresent()) {
                return elsewhere;
            }
            cluster = cluster(eks, accountId, region, clusterArn).orElse(null);
            if (cluster == null) {
                return Optional.of("The Amazon EKS cluster " + clusterArn + " does not exist.");
            }
        } else {
            network = scraperSource.path("vpcConfiguration");
        }
        List<String> subnetIds = strings(network.path("subnetIds"));
        Optional<String> missing = missingNetwork(accountId, region, subnetIds,
                strings(network.path("securityGroupIds")));
        if (missing.isPresent()) {
            return missing;
        }
        JsonNode destination = JSON.readTree(scraper.getDestination());
        String datasetArn = destination.path("cloudWatchConfiguration").path("datasetArn").asString(null);
        boolean cloudWatch = datasetArn != null;
        String workspaceArn = destination.path("ampConfiguration").path("workspaceArn").asString();
        String targetRoleArn = configuredRole(scraper, "targetRoleArn");
        String destinationArn = cloudWatch ? datasetArn : workspaceArn;
        Role writer = writerRole(scraper, targetRoleArn, cloudWatch, destinationArn);
        Role source = role(scraper, configuredRole(scraper, "sourceRoleArn"), "source", null);
        Optional<String> foreign = crossAccountRefusal(accountId, cloudWatch ? "dataset" : "workspace",
                destinationArn, writer.roleArn(), source.roleArn());
        if (foreign.isPresent()) {
            return foreign;
        }
        if (cloudWatch) {
            Optional<String> missingDataset = CloudWatchCollector.missingDataset(datasetArn);
            if (missingDataset.isPresent()) {
                return missingDataset;
            }
        } else {
            Optional<String> elsewhere = ScraperLimits.otherRegion("workspace", workspaceArn, region);
            if (elsewhere.isPresent()) {
                return elsewhere;
            }
            Optional<PrometheusWorkspace> workspace = aps.workspaceAt(workspaceArn);
            if (workspace.isEmpty()) {
                return Optional.of("The workspace " + workspaceArn + " does not exist.");
            }
            Optional<String> encrypted = customerKeyRefusal(workspace.get().getKmsKeyArn(),
                    configuredRole(scraper, "sourceRoleArn"), targetRoleArn);
            if (encrypted.isPresent()) {
                return encrypted;
            }
        }
        if (cluster != null && cluster.getContainerId() == null) {
            // EKS's metadata-only mode runs no API server: there is nothing to scrape.
            LOG.infov("AMP scraper {0} runs no collector: EKS cluster {1} runs no API server",
                    scraper.getScraperId(), cluster.getName());
            return Optional.empty();
        }
        if (cluster != null && (cluster.getNodePrivateIp() == null || cluster.getNodePrivateIp().isBlank())) {
            return Optional.of("The Amazon EKS cluster " + cluster.getName() + " has no address in its VPC for the"
                    + " collector to reach it at.");
        }
        // Before either collector's configuration is built, so a CloudWatch collector's is read and kept in its
        // cluster as the agent's is, and before any session is minted or container made.
        Optional<String> unusable = configurationRefusal(scraper);
        if (unusable.isPresent()) {
            return unusable;
        }
        // The collector's resolver answers only the Amazon MSK names of its own VPC (controlDependency), which Floci
        // tells the collector's queries by its address on the VPC's network. Floci running natively or on host
        // networking has no address there, so the collector would be answered as any container is: from a Route 53
        // zone or Floci's own address.
        if (cluster == null && discoversByDns(scraper) && !networks.flociJoinsItsNetworks()) {
            return Optional.of("Floci runs natively or on host networking, so it cannot give the collector a resolver"
                    + " that answers only the Amazon MSK names of its VPC. A scrape configuration with a dns_sd_configs"
                    + " job needs Floci to run in a container that joins the VPC's Docker network, so the collector is"
                    + " not started.");
        }
        // On every start, as EC2 holds the VPC's range now; the network's own addresses are checked once it is joined.
        Optional<String> outsideItsVpc = staticTargetOutsideItsVpc(accountId, region, scraper, subnetIds,
                cluster == null);
        if (outsideItsVpc.isPresent()) {
            return outsideItsVpc;
        }
        if (exporter != null && exporter.kind() == ManagedExporter.Kind.OPENSEARCH) {
            Optional<String> unmet = resolveDomain(accountId, scraper, exporter);
            if (unmet.isPresent()) {
                return unmet;
            }
        }
        Optional<ExporterRun> run = exporter == null ? Optional.empty() : exporterRun(accountId, region,
                scraper.getRoleArn(), exporter, scraper.getOpenSearchDomainCreatedAt(), null);
        // Minted anew at each start, for this start's configuration and exporter alone.
        ExporterTls tls = run.isPresent() && exporter.kind().answersOverTls()
                ? ExporterTls.mint(exporter.kind()) : null;

        Optional<String> refused = roleRefusal(accountId, region, scraper, source.roleArn(), targetRoleArn);
        if (refused.isPresent()) {
            return refused;
        }
        Instant now = clock.instant();
        BooleanSupplier renewable = renewable(accountId, region, scraper, source.roleArn(), targetRoleArn);
        Optional<SessionCredential> writerSession = writer.current(sessions, renewable, now);
        if (writerSession.isEmpty()) {
            return Optional.of("The role " + writer.roleArn() + " does not exist.");
        }
        Optional<SessionCredential> sourceSession = source.current(sessions, renewable, now);
        if (sourceSession.isEmpty()) {
            writer.revoke(sessions);
            return Optional.of("The role " + source.roleArn() + " does not exist.");
        }

        Collector collector = new Collector(accountId, region, scraper.getScraperId(), scraper.getArn(), cluster,
                writer, source, renewable, cloudWatch, exporter, scraper.getOpenSearchDomainCreatedAt(),
                scraper.getRoleArn());
        collector.exporterTls = tls;
        try {
            return launch(collector, scraper, subnetIds, destinationArn, writerSession.get(), sourceSession.get(),
                    now, admitted, run.orElse(null));
        } catch (NoAddress | OffItsVpcNetwork | HostSideTarget e) {
            // Docker removed the container already: no subnet gave it an address, it would not run on its VPC's
            // network alone, reaching Floci there, or a static target is the host's side of that network.
            discard(collector);
            return Optional.of(e.getMessage());
        } catch (RuntimeException e) {
            discard(collector);
            throw e;
        }
    }

    /**
     * Starts the collector on its VPC's network alone, writing to {@code destinationArn}: the workspace, or a
     * CloudWatch collector's dataset; and its managed exporter as {@code run} gives it, or none while that is null.
     */
    private Optional<String> launch(Collector collector, Scraper scraper, List<String> subnetIds,
                                    String destinationArn, SessionCredential writerSession,
                                    SessionCredential sourceSession, Instant now, long admitted, ExporterRun run) {
        Cluster cluster = collector.cluster;
        String token = cluster == null ? null : token(cluster, collector.region, sourceSession, now);
        byte[] caCertificate = cluster == null
                ? null : Base64.getDecoder().decode(cluster.getCertificateAuthority().getData());
        String containerName = containerName(scraper.getScraperId());
        removeEarlier(scraper.getArn(), containerName);
        boolean flociJoinsNetworks = networks.flociJoinsItsNetworks();
        ContainerBuilder.Builder spec = agentContainer(scraper.getScraperId(), collector.accountId, collector.region,
                cluster == null ? null : cluster.getNodePrivateIp(), collector.cloudWatch, flociJoinsNetworks);
        // A DNS discovery names what Floci answers: its resolver at its address on the VPC network, the one network
        // the collector runs on, as it has no resolver else, Floci's own being out of its reach. Floci joins the
        // networks here: start refuses a discovery by DNS where it does not.
        String resolverAddress = cluster == null && discoversByDns(scraper)
                ? withResolverOnItsVpcNetwork(collector, subnetIds, spec) : null;
        String domainAddress = run != null && run.domainHost() != null
                ? withDomainHost(collector, subnetIds, run.domainHost(), flociJoinsNetworks, spec) : null;
        if (run != null && run.broker() != null && !resolvesContainerNames(
                containerBuilder.resolveDockerNetwork(config.docker().network()).orElse(null))) {
            // Docker's default bridge resolves no container names, so the exporter, which shares this container's
            // hosts file with its network namespace, finds the broker's advertised name here.
            spec.withExtraHost(run.broker().name(), run.broker().address());
        }
        if (collector.cloudWatch) {
            handWriterSession(collector, spec, writerSession);
        }
        AtomicReference<String> joinedSubnet = new AtomicReference<>();
        lifecycleManager.createAndStart(spec.build(), id -> {
            Set<String> createdOn = Set.copyOf(lifecycleManager.networksOf(id).keySet());
            joinedSubnet.set(join(collector, cluster == null || cluster.getResourcesVpcConfig() == null
                    ? null : cluster.getResourcesVpcConfig().getVpcId(), subnetIds, id, scraper));
            if (joinedSubnet.get() == null) {
                throw new NoAddress(subnetIds);
            }
            // Set now, so a refusal below gives the VPC address back with the container.
            collector.containerId = id;
            VpcPlacement placement = vpcNetworkOnly(id, createdOn, flociJoinsNetworks);
            if (resolverAddress != null && !resolverAddress.equals(placement.flociAddress())) {
                throw new OffItsVpcNetwork("The collector joined a Docker network other than the one Floci serves its"
                        + " DNS names on, so it is not started.");
            }
            if (domainAddress != null && !domainAddress.equals(placement.flociAddress())) {
                throw new OffItsVpcNetwork("The collector joined a Docker network other than the one Floci serves its"
                        + " OpenSearch domain on, so it is not started.");
            }
            if (run != null && run.domainHost() != null) {
                // Before its exporter starts, so no request of it is taken for another client's.
                readsDomain(collector, id, scraper, subnetIds);
            }
            if (resolverAddress != null) {
                // Before the collector starts, so no query of it is answered otherwise than as its VPC's MSK names.
                confineDns(id, subnetIds);
            }
            // On every start, once the network is known and before a file is copied in or the container starts.
            Optional<String> hostSide = staticTargetOnTheHostSide(scraper, placement.network(),
                    placement.flociAddress());
            if (hostSide.isPresent()) {
                throw new HostSideTarget(hostSide.get());
            }
            copy(id, collector.cloudWatch ? CloudWatchCollector.CONFIG_FILE : CONFIG_FILE,
                    collectorConfiguration(scraper, collector.cloudWatch, destinationArn, collector.accountId,
                            collector.region, placement.flociBaseUrl(), collector.exporter,
                            run == null ? Map.of() : run.kept(), collector.exporterTls)
                            .getBytes(StandardCharsets.UTF_8));
            if (cluster != null) {
                copy(id, SERVICE_ACCOUNT + "/ca.crt", caCertificate);
                copy(id, SERVICE_ACCOUNT + "/token", token.getBytes(StandardCharsets.UTF_8));
            }
            if (!collector.cloudWatch) {
                copy(id, CREDENTIALS_FILE, credentialsFile(writerSession));
                copy(id, AWS_CONFIG_FILE, ("[default]\ncredential_process = cat /" + CREDENTIALS_FILE + "\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
        });
        collector.tokenMintedAt = now;
        collector.writerKeyId = writerSession.getAccessKeyId();
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();
        collector.logFollow = followLog(collector, loaded);
        Optional<String> failure = awaitLoaded(collector, loaded);
        if (failure.isPresent()) {
            discard(collector);
            return failure;
        }
        if (run != null) {
            try {
                collector.exporterContainerId = startExporter(collector, run);
                collector.exporterRun = run;
            } catch (RuntimeException e) {
                discard(collector);
                return Optional.of("The " + collector.exporter.kind().title() + " exporter did not start: "
                        + e.getMessage());
            }
        } else if (collector.exporter != null) {
            LOG.infov("AMP scraper {0} starts its {1} exporter once what it collects from runs and lets it read",
                    collector.scraperId, collector.exporter.kind().title());
        }
        boolean registered;
        synchronized (registration) {
            registered = !shuttingDown && generation == admitted && !purgedAccounts.contains(collector.accountId);
            if (registered) {
                running.put(collector.scraperArn, collector);
            }
        }
        if (!registered) {
            // A teardown or a purge of its account swept the collectors while this one started, so it goes as they did.
            discard(collector);
            throw new Stopped();
        }
        scraper.setCollectorSubnetId(joinedSubnet.get());
        scraper.setCollectorAddress(vpcLeases.lease(collector.containerId).map(VpcContainerLeases.Lease::address)
                .orElse(null));
        if (cluster != null) {
            LOG.infov("AMP scraper {0} collects from EKS cluster {1}", collector.scraperId, cluster.getName());
        } else {
            LOG.infov("AMP scraper {0} collects in subnet {1}", collector.scraperId, joinedSubnet.get());
        }
        return Optional.empty();
    }

    /**
     * Has the collector use Floci's resolver at Floci's own address on its VPC's Docker network, made now if it is
     * missing, which a resolver given at creation needs; Floci serves DNS there for it alone to reach.
     *
     * @return that address, which the collector must be found on the network of ({@link #vpcNetworkOnly})
     * @throws OffItsVpcNetwork when Floci has no address on the network or cannot serve DNS there: the collector is
     *     then not started, never given another resolver
     */
    private String withResolverOnItsVpcNetwork(Collector collector, List<String> subnetIds,
                                               ContainerBuilder.Builder spec) {
        String address = flociOnItsVpcNetwork(collector, subnetIds, "the DNS names of the scrape configuration");
        try {
            spec.withResolverOnLocalAddress(address);
        } catch (IllegalStateException e) {
            throw new OffItsVpcNetwork("Floci cannot serve DNS at its address " + address + " on its VPC's Docker"
                    + " network, so the collector is not started: " + e.getMessage());
        }
        return address;
    }

    /** Floci's address, to serve {@code what} at, on the Docker network of the collector's VPC, made now if missing. */
    private String flociOnItsVpcNetwork(Collector collector, List<String> subnetIds, String what) {
        return vpcOfSubnets(collector.accountId, collector.region, subnetIds)
                .flatMap(vpcId -> ec2.ensureVpcNetwork(collector.accountId, collector.region, vpcId))
                .flatMap(networks::flociAddressOn)
                .orElseThrow(() -> new OffItsVpcNetwork("Floci has no address on its VPC's Docker network to serve "
                        + what + " at, as with isolated VPC address spaces, so the collector is not started."));
    }

    /**
     * Has the collector's hosts file, which its exporter shares with its network namespace, name the OpenSearch
     * domain's {@code host} at Floci, which serves it: at Floci's address on the VPC's network, or, with Floci native
     * or on host networking, at the Docker host, where the collector reaches Floci too.
     *
     * @return Floci's address on that network, which the collector must be found on; null at the Docker host
     */
    private String withDomainHost(Collector collector, List<String> subnetIds, String host,
                                  boolean flociJoinsNetworks, ContainerBuilder.Builder spec) {
        if (flociJoinsNetworks) {
            String address = flociOnItsVpcNetwork(collector, subnetIds, "its OpenSearch domain");
            spec.withExtraHost(host, address);
            return address;
        }
        String dockerHost = URI.create(floci.baseUrl(false)).getHost();
        spec.withExtraHost(host, DOCKER_HOST_NAME.equals(dockerHost) ? "host-gateway"
                : dockerHost.replaceAll("[\\[\\]]", ""));
        return null;
    }

    /**
     * Records the collector in container {@code containerId} as a reader of its exporter's OpenSearch domain, by the
     * address it holds in its VPC, until its container is gone.
     *
     * @throws NoAddress when the container holds no address in a subnet of its VPC, which it must have joined
     */
    private void readsDomain(Collector collector, String containerId, Scraper scraper, List<String> subnetIds) {
        VpcContainerLeases.Lease lease = vpcLeases.lease(containerId).orElseThrow(() -> new NoAddress(subnetIds));
        JsonNode source = JSON.readTree(scraper.getSource());
        JsonNode network = source.path("eksConfiguration").isObject() ? source.path("eksConfiguration")
                : source.path("vpcConfiguration");
        domainReaders.put(lease.address(), new DomainReader(containerId, collector.scraperId, collector.scraperArn,
                collector.exporter.configuration().path("domainArn").asString(), collector.openSearchDomainCreatedAt,
                lease.accountId(), lease.vpcId(), Set.copyOf(strings(network.path("securityGroupIds")))));
    }

    /** The collector at {@code address} whose exporter reads {@code domainArn}, or null for none. */
    private DomainReader domainReader(String domainArn, String address) {
        DomainReader reader = domainReader(address);
        return reader == null || !reader.domainArn().equals(domainArn) ? null : reader;
    }

    /** The collector at {@code address} whose exporter reads a domain, or null for none. */
    private DomainReader domainReader(String address) {
        DomainReader reader = domainReaders.get(address);
        if (reader == null) {
            return null;
        }
        if (vpcLeases.lease(reader.containerId()).map(VpcContainerLeases.Lease::address).filter(address::equals)
                .isEmpty()) {
            // Docker no longer has the collector, and its address is free for another container, which is no collector.
            domainReaders.remove(address, reader);
            return null;
        }
        return reader;
    }

    @Override
    public boolean holds(String domainArn, String address) {
        return domainReader(domainArn, address) != null;
    }

    /**
     * Whether the exporter of the collector at {@code address} may reach {@code domain} now: the domain is still the
     * one the scraper resolved. Where security groups are enforced, the domain's decide on the collector as on any
     * workload ({@link #peerAt}), which the guide asks for: "Security groups that allow the managed collector to reach
     * your OpenSearch Service domain endpoint over HTTPS (port 443)". The domain's access policy decides after both,
     * on the request itself.
     */
    @Override
    public boolean mayReach(Domain domain, String address) {
        DomainReader reader = domainReader(domain.getArn(), address);
        if (reader == null) {
            return false;
        }
        if (domain.getCreatedAt() == null || !domain.getCreatedAt().equals(reader.domainCreatedAt())) {
            logRefusal(reader, "it was created again since the scraper resolved it, which UpdateScraper does anew");
            return false;
        }
        return true;
    }

    /** A collector whose exporter reads a domain, which the domain's security groups admit or not as any workload. */
    @Override
    public Optional<SecurityGroupPolicy.Peer> peerAt(String address, VpcNetworkOwner vpc) {
        return Optional.ofNullable(domainReader(address)).filter(reader -> reader.vpcId().equals(vpc.vpcId()))
                .map(reader -> new SecurityGroupPolicy.Peer(address, reader.accountId(), reader.vpcId(),
                        reader.groupIds()));
    }

    @Override
    public void refused(Domain domain, String address, int status) {
        DomainReader reader = domainReader(domain.getArn(), address);
        if (reader != null) {
            logRefusal(reader, status == 401
                    ? "it answers the exporter 401, as fine-grained access control does a request without credentials"
                    : "it answers the exporter 403, as a domain does whose access policy does not allow everyone"
                            + " es:ESHttpGet");
        }
    }

    /** Logs why the scraper's exporter collects nothing, once for the scraper and the reason, not at each scrape. */
    private void logRefusal(DomainReader reader, String why) {
        if (loggedRefusals.add(refusalPrefix(reader.scraperArn()) + why)) {
            LOG.warnv("AMP scraper {0} collects no metrics from OpenSearch domain {1}: {2}", reader.scraperId(),
                    reader.domainArn(), why);
        }
    }

    private static String refusalPrefix(String scraperArn) {
        return scraperArn + " ";
    }

    /**
     * A collector claims no VPC, so no rule of its VPC (a Route 53 zone, a forwarding rule, an endpoint's private DNS
     * name) steers its queries, and what the VPC's other resources are answered stays as it was:
     * {@link #controlDependency} answers a collector's queries alone.
     */
    @Override
    public Optional<ClientVpc> vpcForClient(String clientAddress) {
        return Optional.empty();
    }

    /**
     * What Floci's resolver answers a collector that discovers by DNS, on every query, ahead of every other source of an
     * answer: the addresses of the Amazon MSK broker or cluster {@code name}, when a cluster in the collector's own VPC
     * serves it as it stands now, and NXDOMAIN for any other name, so no Route 53 zone, forwarding rule or upstream
     * resolver answers it with the Docker host's or Floci's own address, which a static target may not name. A failure
     * of that lookup is refused. Empty for a query from anything but a collector, which stays as it was.
     */
    @Override
    public Optional<DnsAnswer> controlDependency(String name, int type, String clientAddress) {
        Confined confined = clientAddress == null ? null : dnsConfined.get(clientAddress);
        if (confined == null) {
            return Optional.empty();
        }
        if (vpcLeases.lease(confined.containerId()).map(VpcContainerLeases.Lease::address)
                .filter(clientAddress::equals).isEmpty()) {
            // Docker no longer has the collector, and its address is free for another container, which is no collector.
            dnsConfined.remove(clientAddress, confined);
            return Optional.empty();
        }
        try {
            return Optional.of(msk.brokerNameInVpc(name, type, confined.accountId(), confined.region(),
                    confined.vpcId()).orElseGet(DnsAnswer::nxDomain));
        } catch (RuntimeException e) {
            LOG.warnv("AMP scraper collector at {0}: its DNS query is refused, as the Amazon MSK lookup failed: {1}",
                    clientAddress, e.toString());
            return Optional.of(DnsAnswer.refused());
        }
    }

    /**
     * Has Floci's resolver answer the collector in container {@code containerId} as {@link #controlDependency} says,
     * from now until its container is gone, by the address it holds in its VPC.
     *
     * @throws NoAddress when the container holds no address in a subnet of its VPC, which it must have joined
     */
    private void confineDns(String containerId, List<String> subnetIds) {
        VpcContainerLeases.Lease lease = vpcLeases.lease(containerId).orElseThrow(() -> new NoAddress(subnetIds));
        dnsConfined.put(lease.address(), new Confined(containerId, lease.accountId(), lease.region(), lease.vpcId()));
    }

    /**
     * Ends {@link #confineDns} and {@link #readsDomain} for the container once its VPC address is given back: Docker no
     * longer has it.
     */
    private void forgetItsAddress(String containerId) {
        if (containerId != null && vpcLeases.lease(containerId).isEmpty()) {
            dnsConfined.values().removeIf(confined -> confined.containerId().equals(containerId));
            domainReaders.values().removeIf(reader -> reader.containerId().equals(containerId));
        }
    }

    /**
     * The collector's container, before it joins the VPC network and its files are copied in: on no network of
     * Floci's choosing, which {@link #vpcNetworkOnly} has it leave before it starts, with no port published, and, for
     * an EKS source, the API server's name at the node's VPC address {@code nodeAddress}, null for a VPC source. A
     * Prometheus agent's web API answers on the container's loopback; a {@link CloudWatchCollector}
     * ({@code cloudWatch}) takes its configuration file alone, and its writer session is handed to it apart. With
     * Floci running natively or on host networking ({@code flociJoinsNetworks} false), either reaches Floci at the
     * Docker host, by name or through Floci's DNS server; otherwise by Floci's address alone, as Floci's DNS server,
     * on Floci's own network, is out of its reach, and a configuration that discovers by DNS gives it Floci's resolver
     * on its VPC network instead ({@link #withResolverOnItsVpcNetwork}).
     */
    ContainerBuilder.Builder agentContainer(String scraperId, String accountId, String region, String nodeAddress,
                                            boolean cloudWatch, boolean flociJoinsNetworks) {
        ContainerBuilder.Builder spec = containerBuilder.newContainer(cloudWatch
                        ? config.services().aps().cloudwatchCollectorImage() : config.services().aps().scraperImage())
                .withName(containerName(scraperId))
                .withLabels(labels(scraperId, accountId, region))
                .withLogRotation();
        if (nodeAddress != null) {
            spec.withEnv("KUBERNETES_SERVICE_HOST", API_SERVER_HOST)
                    .withEnv("KUBERNETES_SERVICE_PORT", "443")
                    // Go reads every folder SSL_CERT_DIR names, so the cluster's CA is trusted beside the system's:
                    // the configuration's https jobs name no CA of their own.
                    .withEnv("SSL_CERT_DIR", "/etc/ssl/certs:/" + SERVICE_ACCOUNT)
                    .withExtraHost(API_SERVER_HOST, nodeAddress);
        }
        if (!flociJoinsNetworks) {
            // It names Floci by the Docker host, which the VPC network's gateway leads to.
            spec.withHostDockerInternalOnLinux().withEmbeddedDns();
        }
        if (cloudWatch) {
            // At debug level, which its configuration sets, it logs each failed scrape, which AMP's vended logs carry.
            return spec.withCmd(List.of("--config=/" + CloudWatchCollector.CONFIG_FILE));
        }
        // At debug level the agent logs each failed scrape, which AMP's vended logs carry.
        return spec.withCmd(List.of("--agent", "--config.file=/" + CONFIG_FILE, "--log.format=json",
                        "--log.level=debug",
                        // Its own web API, which nothing Floci does reads, answers on the container's loopback only.
                        "--web.listen-address=" + WEB_LISTEN_ADDRESS))
                .withEnv("AWS_CONFIG_FILE", "/" + AWS_CONFIG_FILE);
    }

    /**
     * The labels of the collector's containers, its own and its exporter's: the scraper's identity, and the component
     * and owner a sweep of leftovers selects them by.
     */
    private Map<String, String> labels(String scraperId, String accountId, String region) {
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.resourceIdentityLabels(SERVICE,
                scraperId, accountId, region));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        labels.putAll(FlociOwnership.labels(config, labels));
        return labels;
    }

    /**
     * Whether Docker resolves container names on {@code network}, null for Docker's default: only on a user-defined
     * one, not on its default bridge, named {@code bridge} or not. Package-private for tests.
     */
    static boolean resolvesContainerNames(String network) {
        return ContainerSpec.acceptsLinkLocalIps(network);
    }

    /**
     * Resolves the scraper's OpenSearch domain, as AWS does "when you create the scraper", once per create or update:
     * the domain created when it records is the one its exporter collects from until the next update, so one created
     * again under its name meanwhile is not. The reason it cannot be collected from, or empty. Package-private for
     * tests.
     */
    Optional<String> resolveDomain(String accountId, Scraper scraper, ManagedExporter exporter) {
        String domainArn = exporter.configuration().path("domainArn").asString();
        Optional<String> foreign = otherAccount(accountId, "OpenSearch Service domain", domainArn);
        if (foreign.isPresent() || scraper.getOpenSearchDomainCreatedAt() != null) {
            return foreign;
        }
        Domain domain = openSearch.findDomainForAccount(accountId, domainArn).filter(d -> !d.isDeleted())
                .orElse(null);
        Optional<String> unmet = OpenSearchExporter.unmetPrerequisite(domainArn, domain);
        if (unmet.isEmpty()) {
            scraper.setOpenSearchDomainCreatedAt(domain.getCreatedAt());
        }
        return unmet;
    }

    /**
     * {@link #exporterRun(String, String, String, ManagedExporter, Instant, ExporterRun)} for the collector's scraper,
     * its exporter's run as it is while the broker cannot list.
     */
    private Optional<ExporterRun> exporterRun(Collector collector) {
        return exporterRun(collector.accountId, collector.region, collector.serviceRoleArn, collector.exporter,
                collector.openSearchDomainCreatedAt, collector.exporterRun);
    }

    /**
     * How a scraper's exporter runs against what it collects from as that runs now: the broker of the scraper's Kafka
     * cluster, as far as the cluster's policy lets the scraper's service-linked role, {@code serviceRoleArn}, read it
     * ({@link #kafkaAccess}), or the host of the OpenSearch domain the scraper resolved, created at
     * {@code openSearchDomainCreatedAt}, while it runs a node. Empty while there is none to reach or the policy lets it
     * read nothing. While the broker cannot list what the policy is decided on, the run stays {@code current}, the one
     * running against that broker, or none, so a listing that fails once does not stop an exporter that runs.
     */
    private Optional<ExporterRun> exporterRun(String accountId, String region, String serviceRoleArn,
                                              ManagedExporter exporter, Instant openSearchDomainCreatedAt,
                                              ExporterRun current) {
        JsonNode configuration = exporter.configuration();
        return switch (exporter.kind()) {
            case KAFKA -> msk.getClusterForAccount(accountId, configuration.path("clusterArn").asString())
                    .flatMap(cluster -> redpanda.siblingBroker(cluster).flatMap(broker -> {
                        try {
                            return kafkaAccess(region, serviceRoleArn, exporter, cluster).map(access ->
                                    new ExporterRun(config.services().aps().kafkaExporterImage(),
                                            KafkaExporter.command(broker.bootstrap(), access), broker,
                                            keptByLabel(access)));
                        } catch (KafkaExporter.Unlisted e) {
                            LOG.debugv("AMP keeps the managed Kafka exporter of MSK cluster {0} as it runs: {1}",
                                    cluster.getClusterName(), e.getMessage());
                            return Optional.ofNullable(current).filter(run -> broker.equals(run.broker()));
                        }
                    }));
            case OPENSEARCH -> openSearch.findDomainForAccount(accountId, configuration.path("domainArn").asString())
                    .filter(domain -> !domain.isDeleted() && domain.getCreatedAt() != null
                            && domain.getCreatedAt().equals(openSearchDomainCreatedAt)
                            && domain.getContainerId() != null)
                    .map(openSearch::servedHost)
                    .map(host -> new ExporterRun(config.services().aps().opensearchExporterImage(),
                            OpenSearchExporter.command(host, floci.port()), null, Map.of(), host));
        };
    }

    /**
     * What the managed Kafka exporter may read of {@code cluster}, as the AMP user guide says: the cluster's policy has
     * to allow the scraper's service-linked role, {@code serviceRoleArn}, the actions it lists
     * ({@link IamAuthorizedActions#exporterGrants}), "even if the scraper uses roleConfiguration to send metrics to a
     * workspace in another account", each decided as a service acting as that role is
     * ({@link RoleResourceAccessAuthorizer#resourceRefusal}), with what its broker lists
     * ({@link KafkaExporter#access}). Without IAM enforcement nothing is decided and the configuration's filters stand.
     */
    private Optional<KafkaExporter.Access> kafkaAccess(String region, String serviceRoleArn, ManagedExporter exporter,
                                                       MskCluster cluster) {
        List<IamAuthorizedActions.ExporterGrant> grants = IamAuthorizedActions.exporterGrants(exporter.kind().member());
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.of(KafkaExporter.unchecked(grants, exporter.configuration()));
        }
        return KafkaExporter.access(grants, cluster.getClusterArn(), exporter.configuration(),
                KafkaExporter.listing(redpanda, cluster),
                (action, arn) -> roleAccess.resourceRefusal(serviceRoleArn, action, arn, region).isEmpty());
    }

    /**
     * The resources {@code access} allows, by label, each label's names as a relabel regex matching exactly them once
     * Prometheus anchors it ({@link KafkaExporter#anyOf}); empty when nothing was decided.
     */
    static Map<String, String> keptByLabel(KafkaExporter.Access access) {
        Map<String, String> kept = new LinkedHashMap<>();
        access.keptByLabel().forEach((label, names) -> kept.put(label, KafkaExporter.anyOf(new TreeSet<>(names))));
        return kept;
    }

    /**
     * Starts the scraper's exporter in the collector's network namespace, where the configuration's job of its name
     * finds it at its target and from where it reaches what it collects from, holding the certificates it answers that
     * job alone with where it has them ({@link ExporterTls}); the ID of its container.
     */
    private String startExporter(Collector collector, ExporterRun run) {
        ContainerSpec spec = exporterContainer(collector.scraperId, collector.accountId, collector.region,
                collector.containerId, collector.exporter.kind(), run).build();
        ExporterTls tls = collector.exporterTls;
        if (tls == null) {
            return lifecycleManager.createAndStart(spec).containerId();
        }
        return lifecycleManager.createAndStart(spec, id -> {
            copy(id, ExporterTls.AUTHORITY_FILE, tls.authorityPem().getBytes(StandardCharsets.UTF_8));
            copy(id, ExporterTls.CERTIFICATE_FILE, tls.serverCertificatePem().getBytes(StandardCharsets.UTF_8));
            copy(id, ExporterTls.KEY_FILE, tls.serverKeyPem().getBytes(StandardCharsets.UTF_8));
        }).containerId();
    }

    /**
     * A managed exporter's container, run as {@code run}: in the network namespace of the collector
     * {@code collectorContainerId}, so it publishes no port and joins no network of its own, and handed no session.
     * Its metrics answer on that namespace's loopback ({@link #exporterListenAddress}), where the collector scrapes
     * them.
     */
    ContainerBuilder.Builder exporterContainer(String scraperId, String accountId, String region,
                                               String collectorContainerId, ManagedExporter.Kind kind,
                                               ExporterRun run) {
        List<String> command = new ArrayList<>(run.command());
        // Its listener, which only its collector reads, answers on the shared namespace's loopback only. One that
        // answers its job alone is given it with its certificates (ExporterTls.serverFlags), and takes it once.
        if (!kind.answersOverTls()) {
            command.add(LISTEN_ADDRESS + exporterListenAddress(kind));
        } else if (!command.contains(LISTEN_ADDRESS + exporterListenAddress(kind))) {
            throw new IllegalStateException("The " + kind.title() + " exporter's command does not keep its listener"
                    + " on the loopback");
        }
        return containerBuilder.newContainer(run.image())
                .withName(exporterName(scraperId))
                .withLabels(labels(scraperId, accountId, region))
                .withNetworkMode("container:" + collectorContainerId)
                .withCmd(command)
                .withLogRotation();
    }

    /**
     * Where an exporter's metrics listen: the loopback of the network namespace it shares with its collector, which
     * scrapes it at its {@link ManagedExporter.Kind#target() target}, so no other container reaches it.
     */
    static String exporterListenAddress(ManagedExporter.Kind kind) {
        return "127.0.0.1" + kind.target().substring(kind.target().indexOf(':'));
    }

    /** Why a scraper with a managed exporter of {@code kind} is refused; empty for one Floci runs. */
    static Optional<String> exporterRefused(ManagedExporter.Kind kind) {
        return switch (kind) {
            case KAFKA -> Optional.of(KAFKA_EXPORTER_REFUSED);
            case OPENSEARCH -> Optional.empty();
        };
    }

    /**
     * Hands a CloudWatch collector the writer's session as keys, which hold until the session ends: the collector
     * restarts with the next one once it rotates ({@link #renew}). The container credentials endpoint is served to it
     * on no network. A container reaches that endpoint only from a link-local address of its own, which it is given on
     * the network it is created on ({@link ContainerSpec#acceptsLinkLocalIps}): here Docker's default bridge, which
     * takes none and which the collector leaves. The VPC's network, the one it keeps, it joins through EC2 at its VPC
     * address alone. So no endpoint proxy is put on the VPC's network for it, and none is served to it on Floci's
     * shared network, which it is never on.
     */
    private void handWriterSession(Collector collector, ContainerBuilder.Builder spec,
                                   SessionCredential writerSession) {
        ContainerCredentialsEndpoint.asKeys(writerSession).forEach(spec::withEnv);
        collector.keysHanded = true;
    }

    /**
     * Has the collector's container leave every network it was created on, {@code createdOn}, so it runs on the VPC
     * network it joined alone, and gives the base URL it reaches Floci at there: Floci's own address on that network
     * when Floci runs in a container that joins networks ({@code flociJoinsNetworks}), as Floci joins each VPC's
     * network; otherwise the Docker host, as every container Floci starts reaches it natively.
     *
     * @return the VPC network, Floci's own address on it (null with Floci native or on host networking) and that URL
     * @throws OffItsVpcNetwork when the container did not join exactly one network, Docker keeps it on another, or
     *     Floci has no address on the VPC network: the collector is then not started, never put on another network
     */
    VpcPlacement vpcNetworkOnly(String containerId, Set<String> createdOn, boolean flociJoinsNetworks) {
        Set<String> joined = new HashSet<>(lifecycleManager.networksOf(containerId).keySet());
        joined.removeAll(createdOn);
        if (joined.size() != 1) {
            throw new OffItsVpcNetwork("The collector did not join its VPC's Docker network alone (it joined "
                    + joined + "), so it is not started.");
        }
        String vpcNetwork = joined.iterator().next();
        for (String network : createdOn) {
            if (!lifecycleManager.disconnectFromNetwork(containerId, network)) {
                throw new OffItsVpcNetwork("Docker kept the collector on network " + network + " beside its VPC's"
                        + " network " + vpcNetwork + ", so it is not started.");
            }
        }
        if (!flociJoinsNetworks) {
            return new VpcPlacement(vpcNetwork, null, floci.baseUrl(false));
        }
        String address = networks.flociAddressOn(vpcNetwork).orElseThrow(() -> new OffItsVpcNetwork("Floci has no"
                + " address on its VPC's Docker network " + vpcNetwork + " for the collector to send samples to, as"
                + " with isolated VPC address spaces, so the collector is not started."));
        return new VpcPlacement(vpcNetwork, address,
                "http://" + (address.contains(":") ? "[" + address + "]" : address) + ":" + floci.port());
    }

    /**
     * Why a static IP target of the configuration, a literal, is outside the scraper's VPC as EC2 holds its range now:
     * the IPv4 range its VPC's Docker network uses, which a substituted CIDR moves off the declared one. An IPv6
     * literal is checked once the network is joined ({@link #staticTargetOnTheHostSide}). Empty when none is.
     *
     * @param vpcSource whether the scraper's source is a VPC, whose refusal names it rather than a cluster's VPC
     */
    private Optional<String> staticTargetOutsideItsVpc(String accountId, String region, Scraper scraper,
                                                       List<String> subnetIds, boolean vpcSource) {
        List<StaticTarget> targets = staticTargets(scraper).stream()
                .filter(target -> target.ip() && !target.ipv6()).toList();
        if (targets.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> range = vpcOfSubnets(accountId, region, subnetIds)
                .flatMap(vpcId -> ec2.effectiveVpcCidr(accountId, region, vpcId));
        for (StaticTarget target : targets) {
            if (range.isEmpty()) {
                return Optional.of(target.refused("Floci does not know the IPv4 range of its VPC's Docker network,"
                        + " so it takes no static IP target"));
            }
            if (!BridgeGatewayRelay.inAnySubnet(target.host(), List.of(range.get()))) {
                return Optional.of(target.refused("an AWS managed collector's static targets are IP addresses "
                        + (vpcSource ? IN_ITS_VPC : IN_ITS_CLUSTERS_VPC) + ", " + range.get()));
            }
        }
        return Optional.empty();
    }

    /** The VPC of the scraper's subnets, as EC2 holds them; empty for none. */
    private Optional<String> vpcOfSubnets(String accountId, String region, List<String> subnetIds) {
        if (subnetIds.isEmpty()) {
            return Optional.empty();
        }
        return RequestScopes.callAs(accountId, region, () -> ec2.describeSubnets(region, subnetIds, Map.of()).stream()
                .map(Subnet::getVpcId).filter(vpcId -> vpcId != null).findFirst());
    }

    /**
     * Why a static IP target of the configuration would reach the host Floci runs on from the collector's VPC network
     * {@code vpcNetwork}, though it may sit inside the VPC's range: the network's gateway, which leads to the host, or
     * Floci's own address there. An IPv6 literal must also be inside the network's IPv6 range, and with no IPv6 range
     * none is taken. Read as Docker holds the network on this start. Empty when no target does.
     *
     * @param flociAddress Floci's own IPv4 address on {@code vpcNetwork}, or null with Floci native or on host
     *     networking, where the gateway is the host's side
     */
    Optional<String> staticTargetOnTheHostSide(Scraper scraper, String vpcNetwork, String flociAddress) {
        List<StaticTarget> targets = staticTargets(scraper).stream().filter(StaticTarget::ip).toList();
        if (targets.isEmpty()) {
            return Optional.empty();
        }
        Network network;
        try {
            network = lifecycleManager.getDockerClient().inspectNetworkCmd().withNetworkId(vpcNetwork).exec();
        } catch (RuntimeException e) {
            return Optional.of("Floci could not read its VPC's Docker network " + vpcNetwork + " (" + e.getMessage()
                    + ") to check the scrape configuration's static targets, so the collector is not started.");
        }
        List<String> ipv6Ranges = new ArrayList<>();
        List<String> gateways = new ArrayList<>();
        List<Network.Ipam.Config> ipams = network == null || network.getIpam() == null
                || network.getIpam().getConfig() == null ? List.of() : network.getIpam().getConfig();
        for (Network.Ipam.Config ipam : ipams) {
            String subnet = ipam.getSubnet();
            if (subnet != null && subnet.contains(":")) {
                ipv6Ranges.add(subnet);
            }
            if (ipam.getGateway() != null && !ipam.getGateway().isBlank()) {
                gateways.add(withoutPrefix(ipam.getGateway()));
            } else if (subnet != null && !subnet.contains(":")) {
                // Docker gives a bridge's first address to the host when the network names no gateway.
                Cidr4.parse(subnet).flatMap(range -> range.addressAt(1)).ifPresent(gateways::add);
            }
        }
        List<String> flocis = new ArrayList<>();
        boolean flociIpv6Known = flociAddress == null;
        if (flociAddress != null) {
            flocis.add(flociAddress);
            // Floci's IPv6 address there, if any: its endpoint is the one holding its IPv4 address.
            Map<String, Network.ContainerNetworkConfig> endpoints = network == null || network.getContainers() == null
                    ? Map.of() : network.getContainers();
            for (Network.ContainerNetworkConfig endpoint : endpoints.values()) {
                if (endpoint != null && sameAddress(withoutPrefix(endpoint.getIpv4Address()), flociAddress)) {
                    flociIpv6Known = true;
                    String ipv6 = withoutPrefix(endpoint.getIpv6Address());
                    if (ipv6 != null && !ipv6.isBlank()) {
                        flocis.add(ipv6);
                    }
                }
            }
        }
        for (StaticTarget target : targets) {
            String host = target.host();
            if (target.ipv6()) {
                if (ipv6Ranges.isEmpty()) {
                    return Optional.of(target.refused("its VPC's Docker network " + vpcNetwork + " has no IPv6 range,"
                            + " so an AWS managed collector's static targets there are IPv4 addresses"));
                }
                if (!BridgeGatewayRelay.inAnySubnet(host, ipv6Ranges)) {
                    return Optional.of(target.refused("an AWS managed collector's static IPv6 targets are addresses"
                            + " in its VPC, " + String.join(" or ", ipv6Ranges)));
                }
                if (!flociIpv6Known) {
                    return Optional.of(target.refused("Floci cannot tell its own IPv6 address on its VPC's Docker"
                            + " network " + vpcNetwork + ", so it takes no static IPv6 target"));
                }
            }
            if (gateways.stream().anyMatch(gateway -> sameAddress(gateway, host))) {
                return Optional.of(target.refused("the gateway of its VPC's Docker network " + vpcNetwork
                        + ", which leads to the host Floci runs on, is no address in its VPC"));
            }
            if (flocis.stream().anyMatch(own -> sameAddress(own, host))) {
                return Optional.of(target.refused("Floci's own address on its VPC's Docker network " + vpcNetwork
                        + " is no address in its VPC"));
            }
        }
        return Optional.empty();
    }

    /** Each static target the configuration's jobs name, with its job; none when the configuration is no mapping. */
    static List<StaticTarget> staticTargets(Scraper scraper) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(scraper.getConfigurationBlob()));
        } catch (IllegalArgumentException e) {
            return List.of();
        }
        List<StaticTarget> targets = new ArrayList<>();
        if (root instanceof MappingNode mapping && member(mapping, "scrape_configs") instanceof SequenceNode jobs) {
            for (MappingNode job : mappings(jobs)) {
                String name = String.valueOf(scalarOf(member(job, "job_name")));
                for (MappingNode statics : mappings(member(job, "static_configs"))) {
                    if (member(statics, "targets") instanceof SequenceNode addresses) {
                        for (Node target : addresses.getValue()) {
                            String value = scalarOf(target);
                            if (value != null) {
                                targets.add(new StaticTarget(name, value));
                            }
                        }
                    }
                }
            }
        }
        return targets;
    }

    /** {@code address} without the prefix length Docker writes after it; null for none. */
    private static String withoutPrefix(String address) {
        if (address == null) {
            return null;
        }
        int slash = address.indexOf('/');
        return slash < 0 ? address : address.substring(0, slash);
    }

    /** Whether two IP literals are the same address, however each is written. */
    private static boolean sameAddress(String one, String other) {
        if (!isIpLiteral(one) || !isIpLiteral(other)) {
            return false;
        }
        try {
            return Arrays.equals(InetAddress.getByName(one).getAddress(), InetAddress.getByName(other).getAddress());
        } catch (UnknownHostException expected) {
            // A literal Java cannot parse names no address of the network's, so it is not the one compared against.
            return false;
        }
    }

    private static boolean isIpLiteral(String host) {
        return host != null && (IPV4.matcher(host).matches() || IPV6.matcher(host).matches());
    }

    /**
     * Joins the VPC network at an address of the first of {@code subnetIds} that has one, as AWS needs "at least one
     * IP address available in each subnet", taking back the address the scraper's collector had when its subnet still
     * holds it, as a restarted collector keeps its network interface; the subnet joined, or null when none has an
     * address.
     */
    private String join(Collector collector, String vpcId, List<String> subnetIds, String containerId,
                        Scraper scraper) {
        List<String> ordered = new ArrayList<>(subnetIds);
        if (ordered.remove(scraper.getCollectorSubnetId())) {
            ordered.addFirst(scraper.getCollectorSubnetId());
        }
        for (String subnetId : ordered) {
            String preferred = subnetId.equals(scraper.getCollectorSubnetId()) ? scraper.getCollectorAddress() : null;
            if (vpcLeases.join(collector.accountId, collector.region, vpcId, subnetId, containerId,
                    scraper.getScraperId(), preferred).isPresent()) {
                return subnetId;
            }
        }
        return null;
    }

    private Closeable followLog(Collector collector, CompletableFuture<Optional<String>> loaded) {
        Consumer<String> watch = collector.cloudWatch
                ? CloudWatchCollector.loadWatch(loaded) : line -> watchLoad(line, loaded);
        try {
            return logShipper.follow(collector.accountId, collector.region, collector.scraperId,
                    collector.containerId, watch);
        } catch (RuntimeException e) {
            loaded.complete(Optional.of("The collector's log could not be read: " + e.getMessage()));
            return null;
        }
    }

    /** Settles {@code loaded} from the agent's line that says its configuration loaded, or why it did not. */
    static void watchLoad(String line, CompletableFuture<Optional<String>> loaded) {
        if (loaded.isDone()) {
            return;
        }
        JsonNode entry;
        try {
            entry = JSON.readTree(line);
        } catch (JacksonException expected) {
            // Not one of the agent's JSON lines.
            return;
        }
        String message = entry.path("msg").asString("");
        if (message.equals(LOADED)) {
            loaded.complete(Optional.empty());
        } else if (message.startsWith(LOAD_FAILED)) {
            String error = entry.path("err").asString(message);
            loaded.complete(Optional.of("The scrape configuration is not valid: " + error));
        }
    }

    private Optional<String> awaitLoaded(Collector collector, CompletableFuture<Optional<String>> loaded) {
        try {
            return loaded.get(LOAD_WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return Optional.of(lifecycleManager.probeContainer(collector.containerId) == ContainerLiveness.NOT_RUNNING
                    ? "The collector stopped before it loaded its configuration."
                    : "The collector did not load its configuration within " + LOAD_WAIT.toSeconds() + " seconds.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.of("The collector's start was interrupted.");
        } catch (ExecutionException e) {
            return Optional.of("The collector did not start: " + e.getCause().getMessage());
        }
    }

    @Override
    public void stop(String accountId, String region, Scraper scraper) {
        loggedRefusals.removeIf(logged -> logged.startsWith(refusalPrefix(scraper.getArn())));
        Collector collector = running.remove(scraper.getArn());
        if (collector != null) {
            discard(collector);
        }
        if (!leftoversGone && mayRunACollector(accountId, region, scraper)) {
            // An earlier Floci may have left the scraper's collector running under its name, its exporter beside it:
            // throws while Docker cannot confirm them gone, so the scraper waits.
            lifecycleManager.removeIfExistsStrict(exporterName(scraper.getScraperId()));
            lifecycleManager.removeIfExistsStrict(containerName(scraper.getScraperId()));
        }
        Unremoved left = unremoved.get(scraper.getArn());
        if (left != null) {
            // Throws while Docker still cannot remove it, so the scraper waits for it.
            remove(scraper.getArn(), left);
        }
    }

    /**
     * Removes a collector Docker did not remove before, its exporter first, throwing while it still cannot, then gives
     * its address back.
     */
    private void remove(String scraperArn, Unremoved left) {
        if (left.exporterContainerId() != null) {
            lifecycleManager.stopAndRemoveStrict(left.exporterContainerId(), null);
        }
        lifecycleManager.stopAndRemoveStrict(left.containerId(), left.logFollow());
        unremoved.remove(scraperArn, left);
        vpcLeases.releaseIfGone(left.containerId());
        forgetItsAddress(left.containerId());
        endpoint.release(left.endpointOwner());
    }

    /**
     * Removes the scraper's earlier collector by its name, throwing while Docker cannot confirm it gone; one Docker did
     * not confirm removed before went with it, so what it still held is given back here, before this scraper's next
     * collector can be kept in its place. Package-private for tests.
     */
    void removeEarlier(String scraperArn, String containerName) {
        lifecycleManager.removeIfExistsStrict(containerName + EXPORTER_SUFFIX);
        lifecycleManager.removeIfExistsStrict(containerName);
        Unremoved left = unremoved.get(scraperArn);
        if (left != null) {
            remove(scraperArn, left);
        }
    }

    /**
     * Registers a collector of {@code scraper} running in {@code containerId}, acting as the roles its role
     * configuration names, or the scraper's own role, with sessions issued now; package-private for tests that renew
     * one.
     *
     * @param keysHanded whether a CloudWatch collector was handed its session as keys
     */
    void keepRunning(String accountId, String region, Scraper scraper, Cluster cluster, String containerId,
                     boolean cloudWatch, boolean keysHanded) {
        keepRunning(accountId, region, scraper, cluster, containerId, cloudWatch, keysHanded, null, null);
    }

    /**
     * {@link #keepRunning} with the scraper's managed exporter in {@code exporterContainerId}, run as {@code run}, or
     * running none while that is null.
     */
    void keepRunning(String accountId, String region, Scraper scraper, Cluster cluster, String containerId,
                     boolean cloudWatch, boolean keysHanded, String exporterContainerId, ExporterRun run) {
        // The writer's session is limited as start's is, to what its collector writes and where.
        JsonNode destination = scraper.getDestination() == null ? JSON.createObjectNode()
                : JSON.readTree(scraper.getDestination());
        String destinationArn = cloudWatch
                ? destination.path("cloudWatchConfiguration").path("datasetArn").asString()
                : destination.path("ampConfiguration").path("workspaceArn").asString();

        String targetRoleArn = configuredRole(scraper, "targetRoleArn");
        Role source = role(scraper, configuredRole(scraper, "sourceRoleArn"), "source", null);
        Collector collector = new Collector(accountId, region, scraper.getScraperId(), scraper.getArn(), cluster,
                writerRole(scraper, targetRoleArn, cloudWatch, destinationArn), source,
                renewable(accountId, region, scraper, source.roleArn(), targetRoleArn), cloudWatch,
                ManagedExporter.of(scraper.getExporters()), scraper.getOpenSearchDomainCreatedAt(),
                scraper.getRoleArn());
        Instant now = clock.instant();
        collector.containerId = containerId;
        collector.exporterContainerId = exporterContainerId;
        collector.exporterRun = run;
        collector.keysHanded = keysHanded;
        collector.tokenMintedAt = now;
        collector.writerKeyId = collector.writer.current(sessions, collector.renewable, now)
                .map(SessionCredential::getAccessKeyId).orElse(null);
        running.put(scraper.getArn(), collector);
    }

    /**
     * Keeps a collector Docker did not confirm removed for a later pass to remove; package-private for tests that seed
     * one.
     */
    void keepUnremoved(String scraperArn, String scraperId, String containerId, Closeable logFollow,
                       String endpointOwner) {
        keepUnremoved(scraperArn, scraperId, containerId, logFollow, endpointOwner, null);
    }

    /** {@link #keepUnremoved(String, String, String, Closeable, String)} with the collector's Kafka exporter. */
    void keepUnremoved(String scraperArn, String scraperId, String containerId, Closeable logFollow,
                       String endpointOwner, String exporterContainerId) {
        unremoved.put(scraperArn, new Unremoved(scraperId, containerId, logFollow, endpointOwner,
                exporterContainerId));
    }

    /**
     * Whether a collector may run for the scraper: it stored the subnet of the one it ran, or its cluster runs an API
     * server, or it is of a VPC source and Docker answers, so one may have been starting when an earlier Floci stopped.
     * The scraper of a cluster without one, as in EKS's metadata-only mode and so without Docker, never runs a
     * collector.
     */
    private boolean mayRunACollector(String accountId, String region, Scraper scraper) {
        if (scraper.getCollectorSubnetId() != null) {
            return true;
        }
        if (scraper.getSource() == null) {
            return false;
        }
        JsonNode eksSource = JSON.readTree(scraper.getSource()).path("eksConfiguration");
        if (!eksSource.isObject()) {
            // A VPC source needs no cluster for its collector, only Docker.
            return lifecycleManager.isDockerReachable();
        }
        String clusterArn = eksSource.path("clusterArn").asString();
        return cluster(eks, accountId, region, clusterArn).map(cluster -> cluster.getContainerId() != null)
                .orElse(false);
    }

    @Override
    public void removeLeftovers() {
        if (!unremoved.isEmpty() && lifecycleManager.isDockerReachable()) {
            // Whether or not their scrapers remain: a reset wipes them, and no delete stops these again.
            for (Map.Entry<String, Unremoved> left : unremoved.entrySet()) {
                try {
                    remove(left.getKey(), left.getValue());
                } catch (RuntimeException e) {
                    LOG.debugv(e, "The collector of AMP scraper {0} is still not removed", left.getValue().scraperId());
                }
            }
        }
        if (leftoversGone) {
            return;
        }
        if (!lifecycleManager.isDockerReachable()) {
            // Tried again next time: a daemon that comes back may still run an earlier Floci's collectors.
            return;
        }
        // This deployment's collectors only: another Floci on the same Docker daemon keeps its own.
        leftoversGone = leftovers.reconcile(
                FlociOwnership.filter(config, Map.of(ContainerStorageHelper.SERVICE_LABEL, SERVICE)),
                container -> container.getLabels() != null
                        && COMPONENT.equals(container.getLabels().get(ContainerStorageHelper.COMPONENT_LABEL))
                        && running.values().stream().noneMatch(collector -> container.getId().equals(
                                collector.containerId) || container.getId().equals(collector.exporterContainerId)));
    }

    /**
     * Removes the collector's container, gives its addresses back and revokes its sessions. A container Docker did not
     * confirm removed is kept in {@link #unremoved}, for {@link #stop} to remove before the scraper is deleted, and for
     * {@link #removeLeftovers} to remove on a later pass in any case; it keeps its link-local address until then, so no
     * other container takes one it may still answer at. Its Kafka exporter goes first, as it holds the collector's
     * network namespace, and those addresses with it, while it runs; the collector stays until it is gone.
     */
    private void discard(Collector collector) {
        boolean exporterGone = collector.exporterContainerId == null
                || lifecycleManager.stopAndConfirmRemoved(collector.exporterContainerId, null, 5, true);
        boolean gone = exporterGone;
        if (collector.containerId != null) {
            gone = exporterGone
                    && lifecycleManager.stopAndConfirmRemoved(collector.containerId, collector.logFollow, 5, true);
            if (!gone) {
                keepUnremoved(collector.scraperArn, collector.scraperId, collector.containerId, collector.logFollow,
                        collector.endpointOwner, exporterGone ? null : collector.exporterContainerId);
            }
            vpcLeases.releaseIfGone(collector.containerId);
            forgetItsAddress(collector.containerId);
        } else if (collector.logFollow != null) {
            close(collector.logFollow);
        }
        if (gone) {
            endpoint.release(collector.endpointOwner);
        }
        collector.writer.revoke(sessions);
        collector.source.revoke(sessions);
    }

    @Override
    public boolean runs(String scraperArn) {
        Collector collector = running.get(scraperArn);
        return collector != null
                && lifecycleManager.probeContainer(collector.containerId) != ContainerLiveness.NOT_RUNNING;
    }

    @Override
    public void refresh() {
        Instant now = clock.instant();
        for (Collector collector : running.values()) {
            RequestScopes.runAs(collector.accountId, collector.region, () -> {
                try {
                    renew(collector, now);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Could not renew the sessions of AMP scraper {0}", collector.scraperId);
                }
            });
        }
    }

    /**
     * Copies in the writer's session once {@link EcsTaskRoleCredentials} rotated it, and a new cluster token once the
     * one the collector has is {@link #TOKEN_RENEWAL} old. A session of a role deleted since is not renewed, so the
     * collector's requests fail as AWS's would. A CloudWatch collector reads its session from the container
     * credentials endpoint, which rotates it; one handed keys is stopped once they rotate, which keys carry no expiry
     * its SDK could renew on, and the reconcile that called this starts it again with the new session. A collector
     * whose exporter stopped, or reads what it collects from where that no longer runs, at another address or none,
     * or other than its policy now lets it read, or that waits for it and finds it, is stopped too, to start again
     * against it as it runs now.
     */
    private void renew(Collector collector, Instant now) {
        if (collector.exporter != null) {
            Optional<ExporterRun> run = exporterRun(collector);
            boolean stale = collector.exporterContainerId == null ? run.isPresent()
                    : !run.equals(Optional.ofNullable(collector.exporterRun))
                            || lifecycleManager.probeContainer(collector.exporterContainerId)
                                    == ContainerLiveness.NOT_RUNNING;
            if (stale) {
                if (running.remove(collector.scraperArn, collector)) {
                    LOG.infov("Restarting the collector of AMP scraper {0} with its {1} exporter against what it "
                            + "collects from as that runs now", collector.scraperId, collector.exporter.kind().title());
                    discard(collector);
                }
                return;
            }
        }
        if (!collector.cloudWatch || collector.keysHanded) {
            Optional<SessionCredential> writerSession = collector.writer.current(sessions, collector.renewable, now);
            if (writerSession.isPresent() && !writerSession.get().getAccessKeyId().equals(collector.writerKeyId)) {
                if (collector.cloudWatch) {
                    if (running.remove(collector.scraperArn, collector)) {
                        LOG.infov("Restarting the collector of AMP scraper {0} with its role''s next session",
                                collector.scraperId);
                        discard(collector);
                    }
                    return;
                }
                copy(collector.containerId, CREDENTIALS_FILE, credentialsFile(writerSession.get()));
                collector.writerKeyId = writerSession.get().getAccessKeyId();
            }
        }
        if (collector.cluster == null || Duration.between(collector.tokenMintedAt, now).compareTo(TOKEN_RENEWAL) < 0) {
            return;
        }
        Optional<SessionCredential> sourceSession = collector.source.current(sessions, collector.renewable, now);
        if (sourceSession.isPresent()) {
            copy(collector.containerId, SERVICE_ACCOUNT + "/token",
                    token(collector.cluster, collector.region, sourceSession.get(), now)
                            .getBytes(StandardCharsets.UTF_8));
            collector.tokenMintedAt = now;
        }
    }

    @Override
    public void beginShutdown() {
        shuttingDown = true;
    }

    @Override
    public void stopManagedContainers() {
        synchronized (registration) {
            generation++;
            purgedAccounts.clear();
        }
        accountsWithCollectors.clear();
        loggedRefusals.clear();
        ContainerTeardowns.stopContainers(List.copyOf(running.keySet()), arn -> {
            Collector collector = running.remove(arn);
            if (collector != null) {
                LOG.infov("Stopping the collector of AMP scraper {0}", collector.scraperId);
                discard(collector);
            }
        }, "Could not stop every AMP scraper collector");
    }

    /**
     * Stops the account's collectors and removes their containers: the ones this process runs, those Docker did not
     * confirm removed, and any other that carries the account's labels. Throws while a start of the account is in
     * progress, which brings up nothing more once the account is purged, and while Docker cannot remove a container, so
     * the purge is tried again. A collector is stopped with its sessions revoked and its addresses given back; the
     * scrapers' records are deleted with the account's storage.
     */
    @Override
    public void purgeAccount(String accountId) {
        synchronized (registration) {
            // Under the lock a start registers with, so its collector is either found below or never kept.
            purgedAccounts.add(accountId);
        }
        AccountPurgeable.purgeEach(running.values().stream()
                .filter(collector -> accountId.equals(collector.accountId)).toList(), collector -> {
                    if (running.remove(collector.scraperArn, collector)) {
                        discard(collector);
                    }
                });
        // After the running ones: a collector Docker did not confirm removed is kept here, and removed strictly.
        AccountPurgeable.purgeEach(List.copyOf(unremoved.entrySet()), left -> {
            if (accountId.equals(AwsArnUtils.parse(left.getKey()).accountId())) {
                remove(left.getKey(), left.getValue());
            }
        });
        if (accountsWithCollectors.contains(accountId)) {
            new AccountContainers(lifecycleManager, config, SERVICE, accountId).removeContainers(COMPONENT::equals);
        }
        if (isStarting(accountId)) {
            throw new IllegalStateException("Collectors of the account are still starting");
        }
        accountsWithCollectors.remove(accountId);
    }

    /** Whether a start of a collector of the account is in progress. */
    boolean isStarting(String accountId) {
        return starts.stream().anyMatch(start -> accountId.equals(start.accountId));
    }

    /** A collector's address is in its subnet, so DeleteSubnet refuses the subnet while the collector runs. */
    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return vpcLeases.holdsSubnet(regionResolver.getAccountId(), region, subnetId);
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return vpcLeases.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    // ── Helpers ──

    /** The cluster of {@code eks} that {@code clusterArn} names, when it is {@code accountId}'s in {@code region}. */
    static Optional<Cluster> cluster(EksService eks, String accountId, String region, String clusterArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(clusterArn);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!arn.accountId().equals(accountId) || !arn.region().equals(region)
                || !"cluster".equals(arn.resourceType())) {
            return Optional.empty();
        }
        return eks.findAuthenticationCluster(accountId, region, arn.resourceId())
                .filter(cluster -> clusterArn.equals(cluster.getArn()));
    }

    /**
     * Why the subnets or security groups the scraper names cannot hold its collector: one of them does not exist (the
     * user guide's "Required AWS resources don't exist").
     */
    private Optional<String> missingNetwork(String accountId, String region, List<String> subnetIds,
                                            List<String> securityGroupIds) {
        return RequestScopes.callAs(accountId, region, () -> {
            Set<String> subnets = new HashSet<>();
            try {
                ec2.describeSubnets(region, subnetIds, Map.of()).forEach(subnet -> subnets.add(subnet.getSubnetId()));
            } catch (AwsException e) {
                return Optional.of(e.getMessage());
            }
            for (String subnetId : subnetIds) {
                if (!subnets.contains(subnetId)) {
                    return Optional.of("The subnet " + subnetId + " does not exist.");
                }
            }
            if (securityGroupIds.isEmpty()) {
                return Optional.<String>empty();
            }
            Set<String> groups = new HashSet<>();
            try {
                ec2.describeSecurityGroups(region, securityGroupIds, List.of(), Map.of())
                        .forEach(group -> groups.add(group.getGroupId()));
            } catch (AwsException e) {
                return Optional.of(e.getMessage());
            }
            for (String groupId : securityGroupIds) {
                if (!groups.contains(groupId)) {
                    return Optional.of("The security group " + groupId + " does not exist.");
                }
            }
            return Optional.<String>empty();
        });
    }

    /**
     * The scraper's configuration with Floci's {@code remote_write} in place of any it has: the workspace's remote
     * write endpoint, signed SigV4 in the workspace's Region, and, for a scraper with a managed exporter, the
     * exporter's job {@link ManagedExporter#pointJob pointed} at it, every response held to the user guide's size
     * ({@link ScraperLimits#limitResponses}), and every job {@link #withoutRedirects set} to follow no redirect.
     * Empty when the configuration is no YAML mapping.
     */
    static Optional<String> configuration(Scraper scraper, String workspaceArn, String flociBaseUrl,
                                          ManagedExporter exporter) {
        return configuration(scraper, workspaceArn, flociBaseUrl, exporter, Map.of(), null);
    }

    /**
     * As {@link #configuration(Scraper, String, String, ManagedExporter)}, the exporter's job keeping only the metrics
     * naming what {@code kept} holds and reaching the exporter with {@code tls}, or none
     * ({@link ManagedExporter#pointJob(MappingNode, Map, ExporterTls)}).
     */
    static Optional<String> configuration(Scraper scraper, String workspaceArn, String flociBaseUrl,
                                          ManagedExporter exporter, Map<String, String> kept, ExporterTls tls) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(scraper.getConfigurationBlob()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!(root instanceof MappingNode mapping)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn workspace = AwsArnUtils.parse(workspaceArn);
        String url = flociBaseUrl + "/workspaces/" + workspace.resourceId() + "/api/v1/remote_write";
        MappingNode remoteWrite = (MappingNode) CortexYaml.compose("remote_write:\n  - url: " + url
                + "\n    sigv4:\n      region: " + workspace.region() + "\n");
        List<NodeTuple> members = new ArrayList<>();
        for (NodeTuple member : mapping.getValue()) {
            if (!isRemoteWrite(member)) {
                members.add(member);
            }
        }
        members.add(CortexYaml.tuple(remoteWrite, "remote_write"));
        mapping.setValue(members);
        if (exporter != null) {
            exporter.pointJob(mapping, kept, tls);
        }
        ScraperLimits.limitResponses(mapping);
        withoutRedirects(mapping);
        return Optional.of(CortexYaml.serialize(mapping));
    }

    /**
     * Has every job of the configuration's {@code scrape_configs} follow no redirect, with {@code follow_redirects:
     * false} in place of any setting it has ({@link #egressSetting} refused any other): a target could otherwise
     * redirect a scrape to Floci's gateway, which a collector reaches on its VPC network.
     */
    static void withoutRedirects(MappingNode configuration) {
        if (!(member(configuration, "scrape_configs") instanceof SequenceNode jobs)) {
            return;
        }
        for (Node job : jobs.getValue()) {
            if (job instanceof MappingNode scrapeConfig) {
                List<NodeTuple> members = new ArrayList<>();
                for (NodeTuple member : scrapeConfig.getValue()) {
                    if (!FOLLOW_REDIRECTS.equals(scalarOf(member.getKeyNode()))) {
                        members.add(member);
                    }
                }
                // A tuple of its own for each job, as a node written twice is written as an alias.
                members.add(CortexYaml.tuple((MappingNode) CortexYaml.compose(FOLLOW_REDIRECTS + ": false\n"),
                        FOLLOW_REDIRECTS));
                scrapeConfig.setValue(members);
            }
        }
    }

    /**
     * The configuration a collector starts with, reaching Floci at {@code flociBaseUrl}: a
     * {@link CloudWatchCollector}'s ({@code cloudWatch}), exporting for its dataset {@code destinationArn}, or the
     * agent's, writing to the workspace {@code destinationArn}, either with the job of its managed
     * {@code exporter}, null for none, pointed at it, keeping only the metrics naming what {@code kept} holds and
     * reaching it with {@code tls}, or none ({@link ManagedExporter#pointJob(MappingNode, Map, ExporterTls)}). Built
     * only from a scrape configuration {@link #configurationRefusal} took.
     */
    static String collectorConfiguration(Scraper scraper, boolean cloudWatch, String destinationArn, String accountId,
                                         String region, String flociBaseUrl, ManagedExporter exporter,
                                         Map<String, String> kept, ExporterTls tls) {
        Optional<String> configuration = cloudWatch
                ? CloudWatchCollector.configuration(scraper, destinationArn, accountId, region, flociBaseUrl,
                        exporter, kept, tls)
                : configuration(scraper, destinationArn, flociBaseUrl, exporter, kept, tls);
        return configuration.orElseThrow(() -> new IllegalStateException(NOT_A_MAPPING));
    }

    /**
     * Why the scraper's configuration cannot run: Floci cannot read it in full as one YAML document, it is no
     * mapping, Prometheus's parser may read it otherwise than Floci's
     * ({@link ApsAlertManagerDefinitionRules#requireRead(Node, String)}: a tag, such as a {@code !!binary} key
     * Prometheus decodes to a name the checks below would not see, a key that is not text, the merge key, a member
     * given twice), or it reaches outside its cluster. The checks below read only what both parsers read alike.
     */
    static Optional<String> configurationRefusal(Scraper scraper) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(scraper.getConfigurationBlob()));
        } catch (IllegalArgumentException e) {
            return Optional.of(UNREADABLE);
        }
        if (!(root instanceof MappingNode mapping)) {
            return Optional.of(NOT_A_MAPPING);
        }
        try {
            ApsAlertManagerDefinitionRules.requireRead(mapping, "the scrape configuration");
        } catch (AwsException e) {
            return Optional.of(e.getMessage());
        }
        return outsideItsCluster(mapping, ofAVpcSource(scraper));
    }

    /** Whether the scraper's source is a VPC's, {@code vpcConfiguration}, rather than an EKS cluster's. */
    private static boolean ofAVpcSource(Scraper scraper) {
        return scraper.getSource() != null
                && JSON.readTree(scraper.getSource()).path("vpcConfiguration").isObject();
    }

    /**
     * Why the configuration reaches outside the scraper's Amazon EKS cluster, which an AWS managed collector's never
     * does, or empty: "you create a scraper that discovers and pulls metrics in your Amazon EKS cluster", whose source
     * is fixed ("to update the source of the metrics (for example, to a different Amazon EKS cluster), you must delete
     * the scraper and recreate it"). From the user guide's limitations:
     * <ul>
     *   <li>"the only service discovery config ({@code <*_sd_config>}) supported is the
     *   {@code <kubernetes_sd_config>}", and it discovers in the cluster itself: "the only server name that is
     *   recognized in this config is the
     *   Kubernetes api server, {@code kubernetes.default.svc}", so no {@code api_server} elsewhere and no
     *   {@code kubeconfig_file};</li>
     *   <li>"Targets in the {@code static_config} must be specified as IP addresses";</li>
     *   <li>"the authorization must be {@code Bearer}, and must point to the file
     *   {@code /var/run/secrets/kubernetes.io/serviceaccount/token}": no job reads another file, the cluster's CA
     *   beside it aside, so none hands a target what else is in the container, the writer's session among it;</li>
     *   <li>the configuration is the scraper's alone: no {@code scrape_config_files}, a section the user guide's
     *   "complete list of config sections allowed" does not hold.</li>
     * </ul>
     * No job sets a proxy or an {@code oauth2} block ({@link #egressSetting}). An EKS source's relabeling may still set
     * a target's address, as AWS's own sample does; where it leads is bounded by the VPC network the collector runs
     * on. A VPC source's configuration ({@code vpcSource}) is held to the same limits, a refusal names the scope that
     * applies to it, the scraper's VPC, the VPC of its subnets, and it may not rewrite where a target is scraped
     * ({@link #addressRewrite}). Its one other service discovery is the Amazon MSK user guide's, {@code dns_sd_configs}
     * of type {@code A} on the DNS name of a cluster or a broker ({@link #dnsDiscoveryOutsideMsk}), which that guide
     * gives a VPC source's scraper and no EKS guide gives a cluster's.
     */
    static Optional<String> outsideItsCluster(MappingNode root, boolean vpcSource) {
        if (member(root, "scrape_config_files") != null) {
            return Optional.of("The scrape configuration names scrape_config_files: an AWS managed collector reads"
                    + " its own scrape configuration only.");
        }
        Node jobs = member(root, "scrape_configs");
        if (!(jobs instanceof SequenceNode list)) {
            return Optional.empty();
        }
        for (Node job : list.getValue()) {
            if (job instanceof MappingNode scrapeConfig) {
                Optional<String> refusal = jobOutsideItsCluster(scrapeConfig, vpcSource);
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> jobOutsideItsCluster(MappingNode job, boolean vpcSource) {
        String name = String.valueOf(scalarOf(member(job, "job_name")));
        String scope = vpcSource ? IN_ITS_VPC : IN_ITS_CLUSTER;
        String discoversAt = vpcSource ? scope : scope + ", at " + API_SERVER_HOST;
        for (NodeTuple member : job.getValue()) {
            String key = scalarOf(member.getKeyNode());
            if (key == null || !key.endsWith("_sd_configs") || KUBERNETES_SD_CONFIGS.equals(key)) {
                continue;
            }
            if (vpcSource && DNS_SD_CONFIGS.equals(key)) {
                Optional<String> dns = dnsDiscoveryOutsideMsk(name, member.getValueNode());
                if (dns.isPresent()) {
                    return dns;
                }
                continue;
            }
            return Optional.of("The scrape job " + name + " uses " + key + ": an AWS managed collector discovers"
                    + " targets with " + (vpcSource ? "kubernetes_sd_configs and dns_sd_configs" : KUBERNETES_SD_CONFIGS)
                    + " only, " + scope + ".");
        }
        for (MappingNode discovery : mappings(member(job, KUBERNETES_SD_CONFIGS))) {
            String apiServer = scalarOf(member(discovery, "api_server"));
            if (apiServer != null && !apiServer.isBlank() && !API_SERVER_HOST.equals(hostOf(apiServer))) {
                return Optional.of("The scrape job " + name + " discovers through the API server " + apiServer
                        + ": an AWS managed collector discovers " + discoversAt + ".");
            }
            if (member(discovery, "kubeconfig_file") != null) {
                return Optional.of("The scrape job " + name + " names a kubeconfig_file: an AWS managed collector"
                        + " discovers " + discoversAt + ".");
            }
        }
        for (MappingNode statics : mappings(member(job, "static_configs"))) {
            Node targets = member(statics, "targets");
            if (targets instanceof SequenceNode addresses) {
                for (Node target : addresses.getValue()) {
                    String value = scalarOf(target);
                    if (value == null) {
                        continue;
                    }
                    if (vpcSource && !new StaticTarget(name, value).ip()) {
                        // A VPC source has no API server to name.
                        return Optional.of(new StaticTarget(name, value).refused("an AWS managed collector's static"
                                + " targets are IP addresses " + IN_ITS_VPC));
                    }
                    if (!isClusterTarget(value)) {
                        return Optional.of("The scrape job " + name + " targets " + value + ": an AWS managed"
                                + " collector's static targets are IP addresses, or " + API_SERVER_HOST + ".");
                    }
                }
            }
        }
        Optional<String> file = fileOutsideTheServiceAccount(name, job, 0);
        if (file.isPresent()) {
            return file;
        }
        Optional<String> egress = egressSetting(name, job, 0);
        if (egress.isPresent()) {
            return egress;
        }
        return vpcSource ? addressRewrite(name, job) : Optional.empty();
    }

    /**
     * Why a VPC source's {@code dns_sd_configs} is not the one the Amazon MSK user guide has: "{@code names}" the
     * cluster's DNS name or a broker's, "{@code type: A}", with its port. Floci answers those names for the
     * collector's VPC network, so none other is taken: no name of Floci's own, of another service's endpoint or of a
     * host. Empty when each entry of the job's configuration is one.
     */
    private static Optional<String> dnsDiscoveryOutsideMsk(String job, Node discoveries) {
        for (MappingNode discovery : mappings(discoveries)) {
            String type = scalarOf(member(discovery, "type"));
            if (!"A".equals(type)) {
                return Optional.of("The scrape job " + job + " uses dns_sd_configs of type "
                        + (type == null ? "SRV, the default" : type) + ": an AWS managed collector of a VPC finds"
                        + " Amazon MSK brokers by their A records, type: A.");
            }
            if (!(member(discovery, "names") instanceof SequenceNode names) || names.getValue().isEmpty()) {
                return Optional.of("The scrape job " + job + " uses dns_sd_configs with no names: an AWS managed"
                        + " collector of a VPC finds Amazon MSK brokers by the DNS name of their cluster or of a"
                        + " broker.");
            }
            for (Node entry : names.getValue()) {
                String name = scalarOf(entry);
                if (name == null || !isMskName(name)) {
                    return Optional.of("The scrape job " + job + " uses dns_sd_configs with the name " + name
                            + ": an AWS managed collector of a VPC finds Amazon MSK brokers by the DNS name of their"
                            + " cluster or of a broker.");
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Whether {@code name} is under {@code kafka.<region>.<dnsSuffix>}, where an Amazon MSK cluster's DNS name
     * ({@code <clusterName>.<id>.c1.kafka.<region>.<dnsSuffix>}) and its brokers' are, as the Region's partition
     * has the suffix.
     */
    private static boolean isMskName(String name) {
        String host = (name.endsWith(".") ? name.substring(0, name.length() - 1) : name).toLowerCase(Locale.ROOT);
        int label = host.indexOf(MSK_LABEL);
        if (label <= 0) {
            return false;
        }
        String regional = host.substring(label + MSK_LABEL.length());
        int end = regional.indexOf('.');
        return end > 0 && regional.equals(regional.substring(0, end) + "."
                + AwsRegions.dnsSuffixFor(regional.substring(0, end)));
    }

    /** Whether a job of the scraper's configuration, already read, discovers targets by DNS. */
    private static boolean discoversByDns(Scraper scraper) {
        try {
            Node root = CortexYaml.compose(Base64.getDecoder().decode(scraper.getConfigurationBlob()));
            if (root instanceof MappingNode mapping && member(mapping, "scrape_configs") instanceof SequenceNode jobs) {
                for (Node job : jobs.getValue()) {
                    if (job instanceof MappingNode scrapeConfig && member(scrapeConfig, DNS_SD_CONFIGS) != null) {
                        return true;
                    }
                }
            }
            return false;
        } catch (IllegalArgumentException unreadable) {
            // Not read as it is by configurationRefusal, which refused it before a collector was launched.
            return false;
        }
    }

    /**
     * A setting anywhere in a job, its service discovery's included, that sends its requests somewhere other than
     * their target: a proxy ({@link #EGRESS_SETTINGS}), or an {@code oauth2} block, whose token request goes to a URL
     * of its own, or a {@code follow_redirects} that is not {@code false}: a target could redirect a scrape to Floci's
     * gateway. Refused for every collector, as each runs on its VPC network alone.
     */
    private static Optional<String> egressSetting(String job, Node node, int depth) {
        if (depth > MAX_DEPTH) {
            return Optional.of("The scrape job " + job + " is nested deeper than a scrape configuration is.");
        }
        if (node instanceof SequenceNode list) {
            for (Node item : list.getValue()) {
                Optional<String> refusal = egressSetting(job, item, depth + 1);
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
            return Optional.empty();
        }
        if (!(node instanceof MappingNode mapping)) {
            return Optional.empty();
        }
        for (NodeTuple member : mapping.getValue()) {
            String key = scalarOf(member.getKeyNode());
            if (key != null && EGRESS_SETTINGS.contains(key)) {
                return Optional.of("The scrape job " + job + " sets " + key + ": Floci takes no proxy or oauth2"
                        + " setting, so a collector's requests go from its VPC network to their targets alone.");
            }
            if (FOLLOW_REDIRECTS.equals(key) && !CortexYaml.isFalse(member.getValueNode())) {
                return Optional.of("The scrape job " + job + " sets " + FOLLOW_REDIRECTS + " to a value other than"
                        + " false: a target could redirect a scrape to Floci's gateway, so Floci takes"
                        + " follow_redirects: false only, which it writes into every job that leaves it out.");
            }
            Optional<String> nested = egressSetting(job, member.getValueNode(), depth + 1);
            if (nested.isPresent()) {
                return nested;
            }
        }
        return Optional.empty();
    }

    /**
     * Why a VPC source's job rewrites where a target is scraped: a {@code relabel_configs} rule writing
     * {@code __address__} or {@code __scheme__}, whatever its action ({@code replace}, the default, {@code hashmod},
     * {@code lowercase}, {@code uppercase}, {@code keepequal}, {@code dropequal}), any {@code labelmap} rule, which may
     * write either, or a static target labelled with either. {@code metric_relabel_configs},
     * {@code __metrics_path__} and {@code __param_*} are left as they are. An EKS source keeps its relabeling, as the
     * user guide's own sample sets {@code __address__} for in-cluster discovery.
     */
    private static Optional<String> addressRewrite(String job, MappingNode node) {
        for (MappingNode rule : mappings(member(node, "relabel_configs"))) {
            String action = scalarOf(member(rule, "action"));
            if (action != null && "labelmap".equalsIgnoreCase(action.strip())) {
                return Optional.of("The scrape job " + job + " has a labelmap rule: " + VPC_TARGETS_AS_NAMED + ".");
            }
            String target = scalarOf(member(rule, "target_label"));
            if (target != null && ADDRESS_LABELS.contains(target)) {
                return Optional.of("The scrape job " + job + " relabels " + target + " (action "
                        + (action == null ? "replace" : action) + "): " + VPC_TARGETS_AS_NAMED + ".");
            }
        }
        for (MappingNode statics : mappings(member(node, "static_configs"))) {
            if (member(statics, "labels") instanceof MappingNode labels) {
                for (NodeTuple label : labels.getValue()) {
                    String key = scalarOf(label.getKeyNode());
                    if (key != null && ADDRESS_LABELS.contains(key)) {
                        return Optional.of("The scrape job " + job + " labels a static target " + key + ": "
                                + VPC_TARGETS_AS_NAMED + ".");
                    }
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Why a VPC source's scrape configuration rewrites where a target is scraped ({@link #addressRewrite}), as
     * CreateScraper and UpdateScraper refuse it; empty when none does, or when the configuration cannot be read, which
     * start refuses with the strict read before it checks this again.
     */
    static Optional<String> vpcSourceAddressRewrite(String configurationBlob) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(configurationBlob));
        } catch (IllegalArgumentException expected) {
            // Not base64 or not YAML Floci reads: start refuses it as unreadable.
            return Optional.empty();
        }
        if (!(root instanceof MappingNode mapping)
                || !(member(mapping, "scrape_configs") instanceof SequenceNode jobs)) {
            return Optional.empty();
        }
        for (MappingNode job : mappings(jobs)) {
            Optional<String> rewrite = addressRewrite(String.valueOf(scalarOf(member(job, "job_name"))), job);
            if (rewrite.isPresent()) {
                return rewrite;
            }
        }
        return Optional.empty();
    }

    /**
     * A file a job reads, a {@code *_file} member or a {@code files} list anywhere in it, that is not the cluster's.
     * A job nested deeper than any Prometheus setting, as a recursive alias makes it, is refused unread.
     */
    private static Optional<String> fileOutsideTheServiceAccount(String job, Node node, int depth) {
        if (depth > MAX_DEPTH) {
            return Optional.of("The scrape job " + job + " is nested deeper than a scrape configuration is.");
        }
        if (node instanceof SequenceNode list) {
            for (Node item : list.getValue()) {
                Optional<String> refusal = fileOutsideTheServiceAccount(job, item, depth + 1);
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
            return Optional.empty();
        }
        if (!(node instanceof MappingNode mapping)) {
            return Optional.empty();
        }
        for (NodeTuple member : mapping.getValue()) {
            String key = scalarOf(member.getKeyNode());
            List<String> files = new ArrayList<>();
            if (key != null && key.endsWith("_file")) {
                files.add(scalarOf(member.getValueNode()));
            } else if ("files".equals(key) && member.getValueNode() instanceof SequenceNode named) {
                named.getValue().forEach(file -> files.add(scalarOf(file)));
            }
            for (String file : files) {
                if (file != null && !file.isBlank() && !SERVICE_ACCOUNT_FILES.contains(file)) {
                    return Optional.of("The scrape job " + job + " reads the file " + file + ": an AWS managed"
                            + " collector reads only " + String.join(" and ", SERVICE_ACCOUNT_FILES.stream().sorted()
                            .toList()) + ".");
                }
            }
            Optional<String> nested = fileOutsideTheServiceAccount(job, member.getValueNode(), depth + 1);
            if (nested.isPresent()) {
                return nested;
            }
        }
        return Optional.empty();
    }

    /** A static target an AWS managed collector takes: an IP address, or the API server's name, with a port or not. */
    static boolean isClusterTarget(String target) {
        String host = target.strip();
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            return end > 1 && IPV6.matcher(host.substring(1, end)).matches()
                    && (end == host.length() - 1 || host.charAt(end + 1) == ':');
        }
        int colon = host.lastIndexOf(':');
        if (colon >= 0 && host.indexOf(':') == colon) {
            host = host.substring(0, colon);
        } else if (colon >= 0) {
            return IPV6.matcher(host).matches();
        }
        return API_SERVER_HOST.equals(host) || IPV4.matcher(host).matches();
    }

    /** The host an {@code api_server} value names, with or without its scheme, port and path. */
    private static String hostOf(String url) {
        String rest = url.strip();
        int scheme = rest.indexOf("://");
        if (scheme >= 0) {
            rest = rest.substring(scheme + 3);
        }
        int path = rest.indexOf('/');
        if (path >= 0) {
            rest = rest.substring(0, path);
        }
        int port = rest.lastIndexOf(':');
        return port >= 0 && rest.indexOf(':') == port ? rest.substring(0, port) : rest;
    }

    /** The member {@code name} of a mapping, which gives each member once; null for none. */
    private static Node member(MappingNode mapping, String name) {
        for (NodeTuple member : mapping.getValue()) {
            if (name.equals(scalarOf(member.getKeyNode()))) {
                return member.getValueNode();
            }
        }
        return null;
    }

    /** {@code node} as the mappings it holds: itself when one, a list's mappings, or none. */
    private static List<MappingNode> mappings(Node node) {
        if (node instanceof MappingNode mapping) {
            return List.of(mapping);
        }
        List<MappingNode> mappings = new ArrayList<>();
        if (node instanceof SequenceNode list) {
            for (Node item : list.getValue()) {
                if (item instanceof MappingNode mapping) {
                    mappings.add(mapping);
                }
            }
        }
        return mappings;
    }

    private static String scalarOf(Node node) {
        return node instanceof ScalarNode scalar ? scalar.getValue() : null;
    }

    /**
     * Why a scraper of {@code accountId} cannot write to its destination, the {@code kind} named
     * {@code destinationArn}, as the roles it writes and scrapes as, {@code writerRoleArn} and {@code sourceRoleArn}:
     * its role configuration's target and source roles, or its own service-linked role for one it does not name. The
     * user guide's cross-account setup has the source role in the scraper's account and the target role in the
     * destination's. A source role of another account is not one a scraper can be given: IAM's guide has a role passed
     * only "to a service that shares the same AWS account". A destination of another account than the role writing to
     * it would be written to across accounts, which Floci's data plane does not do yet. Empty when both hold.
     */
    static Optional<String> crossAccountRefusal(String accountId, String kind, String destinationArn,
                                                String writerRoleArn, String sourceRoleArn) {
        if (sourceRoleArn != null && !accountId.equals(accountOf(sourceRoleArn))) {
            return Optional.of("The role " + sourceRoleArn + " is not in account " + accountId
                    + ": a role can only be passed to a service of its own account.");
        }
        String writerAccount = writerRoleArn == null ? accountId : accountOf(writerRoleArn);
        if (writerAccount == null || !writerAccount.equals(accountOf(destinationArn))) {
            return Optional.of("The " + kind + " " + destinationArn + " is not in the account of the role "
                    + writerRoleArn + " the scraper writes as: Floci does not write to another account's " + kind
                    + " yet.");
        }
        return Optional.empty();
    }

    /**
     * Why a scraper cannot write to its workspace, created with the customer managed key {@code kmsKeyArn}, as the
     * roles its role configuration names, {@code sourceRoleArn} and {@code targetRoleArn}: the AMP user guide's
     * encryption page says "Workspaces created with customer managed keys cannot use AWS managed collectors for
     * ingestion", and its Amazon EKS page has a scraper for such a workspace created with "the --role-configuration
     * with both the source and target set to the same account". AWS does not say how it refuses another, so the
     * scraper fails with this reason, as for a workspace that does not exist; it names neither ARN, to stay whole
     * within a status reason's 256 characters. Empty for a workspace without such a key, or both roles named in one
     * account.
     */
    static Optional<String> customerKeyRefusal(String kmsKeyArn, String sourceRoleArn, String targetRoleArn) {
        Optional<String> sourceAccount = partitionedAccountOf(sourceRoleArn);
        boolean oneAccount = sourceAccount.isPresent() && sourceAccount.equals(partitionedAccountOf(targetRoleArn));
        if (kmsKeyArn == null || oneAccount) {
            return Optional.empty();
        }
        return Optional.of("Workspaces created with customer managed keys cannot use AWS managed collectors for"
                + " ingestion: give the scraper a role configuration with both the source and target set to the same"
                + " account.");
    }

    /**
     * Why the scraper cannot collect from the {@code kind} named {@code arn}: it is not in {@code accountId}, the
     * scraper's. The user guide's cross-account setups keep what a scraper collects from in its own account, with only
     * the workspace in another.
     */
    static Optional<String> otherAccount(String accountId, String kind, String arn) {
        if (!accountId.equals(accountOf(arn))) {
            return Optional.of("The " + kind + " " + arn + " is not in account " + accountId
                    + ": Floci collects only from the scraper's own account.");
        }
        return Optional.empty();
    }

    // The partition and account an ARN names, as one account ID is a different account in each partition.
    private static Optional<String> partitionedAccountOf(String arn) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            return Optional.of(parsed.partition() + ":" + parsed.accountId());
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // No role named, or not an ARN: no account to be one with the other role's.
            return Optional.empty();
        }
    }

    private static String accountOf(String arn) {
        try {
            return AwsArnUtils.parse(arn).accountId();
        } catch (IllegalArgumentException | NullPointerException e) {
            return null;
        }
    }

    private static boolean isRemoteWrite(NodeTuple member) {
        return member.getKeyNode() instanceof ScalarNode key
                && "remote_write".equals(key.getValue());
    }

    /**
     * Why the scraper may not act as its roles, as AMP takes them: the role it scrapes as, {@code sourceRoleArn}, has
     * to trust AMP's scraper principal for the scraper ({@link ServiceRoleAuthorizer}), and the role it writes as, when
     * its role configuration names one, has to let the role it scrapes as assume it with the request a scraper makes
     * for it ({@link IamAuthorizedActions#requestFor}), its trust and the scraping role's own policies deciding as
     * for any role a service has assume another ({@link RoleAssumptionAuthorizer}). Empty when IAM is not enforced,
     * or when both hold.
     */
    Optional<String> roleRefusal(String accountId, String region, Scraper scraper, String sourceRoleArn,
                                 String targetRoleArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        Optional<String> untrusted = serviceRoles.refusal(sourceRoleArn, accountId, ApsScraperService.SCRAPER_SERVICE,
                scraper.getArn(), List.of());
        if (untrusted.isPresent() || targetRoleArn == null) {
            return untrusted;
        }
        Optional<IamAuthorizedActions.ResourceRequest> request = IamAuthorizedActions.requestFor(scraper.getArn());
        if (request.isEmpty()) {
            return Optional.of("The role " + targetRoleArn + " cannot be assumed: no AWS guide gives the request a"
                    + " scraper makes for it.");
        }
        Map<String, List<String>> keys = new LinkedHashMap<>();
        request.get().keys().keySet().forEach(key -> keys.put(key, List.of(scraper.getArn())));
        return roleAssumptions.refusal(sourceRoleArn, request.get().action(), targetRoleArn, region, keys);
    }

    /**
     * Whether a collector of {@code scraper} may be issued its roles' next sessions, asked as each session after its
     * first is due: as the scraper takes a role again for each session, and the IAM user guide has a role's users
     * "reauthenticate and request new credentials" while "Temporary security credentials are valid until they
     * expire", the next one is decided as {@link #roleRefusal} decides a start, on the trusts as they are then.
     */
    private BooleanSupplier renewable(String accountId, String region, Scraper scraper, String sourceRoleArn,
                                      String targetRoleArn) {
        return () -> RequestScopes.callAs(accountId, region, () -> {
            Optional<String> refused = roleRefusal(accountId, region, scraper, sourceRoleArn, targetRoleArn);
            // Asked again at each refresh while refused, so not logged at info.
            refused.ifPresent(reason -> LOG.debugv("AMP scraper {0} is not issued its roles'' next sessions: {1}",
                    scraper.getScraperId(), reason));
            return refused.isEmpty();
        });
    }

    /** The role the scraper's role configuration names as {@code member}, or null for none. */
    static String configuredRole(Scraper scraper, String member) {
        return scraper.getRoleConfiguration() == null ? null
                : JSON.readTree(scraper.getRoleConfiguration()).path(member).asString(null);
    }

    /**
     * The role a collector acts as: {@code roleArn}, from the scraper's role configuration, or the scraper's own
     * service-linked role when it gives none. Package-private for tests that take its sessions.
     */
    static Role role(Scraper scraper, String roleArn, String use, String sessionPolicy) {
        String arn = roleArn == null ? scraper.getRoleArn() : roleArn;
        return new Role(scraper.getArn() + "#" + use + "#" + arn, arn, scraper.getScraperId(), sessionPolicy);
    }

    /**
     * The role a collector of {@code scraper} writes as, with its session policy ({@link #writerPolicy}): to
     * {@code destinationArn}, its workspace, or, for a {@link CloudWatchCollector} ({@code cloudWatch}), its dataset.
     */
    private static Role writerRole(Scraper scraper, String targetRoleArn, boolean cloudWatch, String destinationArn) {
        return role(scraper, targetRoleArn, "writer", writerPolicy(cloudWatch, destinationArn));
    }

    /**
     * The writer session a collector of {@code scraper} copies into its container, issued and renewed as the collector
     * issues and renews it: a session of {@code targetRoleArn}, or the scraper's own role when it is null, limited by
     * {@link #remoteWriteOnly}. Empty for no such role of {@code accountId}.
     */
    public static Optional<SessionCredential> writerSession(EcsTaskRoleCredentials sessions, Scraper scraper,
                                                            String targetRoleArn, String workspaceArn,
                                                            String accountId, Instant now) {
        return writerSession(sessions, scraper, targetRoleArn, false, workspaceArn, accountId, now);
    }

    /**
     * As {@link #writerSession(EcsTaskRoleCredentials, Scraper, String, String, String, Instant)}, for a collector
     * writing to a CloudWatch dataset ({@code cloudWatch}, {@code destinationArn} the dataset's) too: limited by
     * {@link #putMetricDataOnly} on the dataset then, the session a {@link CloudWatchCollector} is handed as keys.
     */
    public static Optional<SessionCredential> writerSession(EcsTaskRoleCredentials sessions, Scraper scraper,
                                                            String targetRoleArn, boolean cloudWatch,
                                                            String destinationArn, String accountId, Instant now) {
        return writerRole(scraper, targetRoleArn, cloudWatch, destinationArn).current(sessions, null, now);
    }

    /**
     * The session policy of a collector's writer session: {@code aps:RemoteWrite} on the scraper's workspace and
     * nothing else, so the credential copied into the agent's container writes that workspace's samples only, whatever
     * else the role it is minted from may do.
     */
    public static String remoteWriteOnly(String workspaceArn) {
        ObjectNode policy = JSON.createObjectNode();
        policy.put("Version", "2012-10-17");
        ObjectNode statement = policy.putArray("Statement").addObject();
        statement.put("Effect", "Allow");
        statement.put("Action", "aps:RemoteWrite");
        statement.put("Resource", workspaceArn);
        return JSON.writeValueAsString(policy);
    }

    /**
     * The session policy of a {@link CloudWatchCollector}'s writer session: {@code cloudwatch:PutMetricData} on the
     * dataset it writes to, which Floci's CloudWatch OTLP endpoint is authorized on, in the dataset's Region
     * ({@code aws:RequestedRegion}, the Region every request is decided in), and nothing else, so the credential
     * handed to the collector writes that dataset's metrics only, whatever else the role it is minted from may do.
     */
    public static String putMetricDataOnly(String datasetArn) {
        ObjectNode policy = JSON.createObjectNode();
        policy.put("Version", "2012-10-17");
        ObjectNode statement = policy.putArray("Statement").addObject();
        statement.put("Effect", "Allow");
        statement.put("Action", "cloudwatch:PutMetricData");
        statement.put("Resource", datasetArn);
        statement.putObject("Condition").putObject("StringEquals")
                .put("aws:RequestedRegion", AwsArnUtils.parse(datasetArn).region());
        return JSON.writeValueAsString(policy);
    }

    /**
     * The writer session's policy: for a CloudWatch collector, {@link #putMetricDataOnly} on {@code destinationArn},
     * its dataset, in whose Region the collector signs; else {@link #remoteWriteOnly} on {@code destinationArn}, its
     * workspace.
     */
    static String writerPolicy(boolean cloudWatch, String destinationArn) {
        return cloudWatch ? putMetricDataOnly(destinationArn) : remoteWriteOnly(destinationArn);
    }

    private static String token(Cluster cluster, String region, SessionCredential session, Instant now) {
        return EksTokens.mint(cluster.getName(), region, session.getAccessKeyId(), session.getSecretAccessKey(),
                session.getSessionToken(), now);
    }

    /** The session as the JSON a {@code credential_process} prints, which the agent's AWS SDK reads. */
    static byte[] credentialsFile(SessionCredential session) {
        ObjectNode file = JSON.createObjectNode();
        file.put("Version", 1);
        file.put("AccessKeyId", session.getAccessKeyId());
        file.put("SecretAccessKey", session.getSecretAccessKey());
        file.put("SessionToken", session.getSessionToken());
        file.put("Expiration", session.getExpiration().toString());
        return JSON.writeValueAsBytes(file);
    }

    private void copy(String containerId, String path, byte[] content) {
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, "/", path, content, 0444);
    }

    private String containerName(String scraperId) {
        return ContainerStorageHelper.dockerName(config, COMPONENT + "-" + scraperId);
    }

    private String exporterName(String scraperId) {
        return containerName(scraperId) + EXPORTER_SUFFIX;
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    private static void close(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException e) {
            LOG.debugv(e, "Could not close the follow of a collector's log");
        }
    }

    /**
     * A role a collector acts as, with the workload its session is issued under: one per scraper and use, so the
     * writer's and the source's sessions rotate and end on their own. The session is named after the scraper.
     */
    record Role(String workload, String roleArn, String sessionName, String sessionPolicy) {

        /**
         * The role's current session, a new one when there is none or it nears its end and {@code renewable} holds;
         * empty for no such role, or once its session ended unrenewed. The session is one of the role's own account,
         * which for the target role of a cross-account scraper is its destination's, not the scraper's. A session
         * policy, where the role has one, limits the session to what it allows.
         */
        Optional<SessionCredential> current(EcsTaskRoleCredentials sessions, BooleanSupplier renewable, Instant now) {
            return issue(sessions, renewable, now).flatMap(path -> sessions.resolveByPath(path, now));
        }

        /**
         * The container credentials endpoint's path to the role's session, the same across its rotations, each of which
         * is limited by the role's session policy where it has one, and is minted only while {@code renewable} holds.
         * Null keeps the check the workload's session was issued with.
         */
        Optional<String> issue(EcsTaskRoleCredentials sessions, BooleanSupplier renewable, Instant now) {
            return sessions.issue(workload, roleArn, accountOf(roleArn), sessionName, sessionPolicy, renewable, now);
        }

        void revoke(EcsTaskRoleCredentials sessions) {
            sessions.revoke(workload);
        }
    }

    /** A start of a collector in progress; two alike are two, so it is compared by identity. */
    private static final class ActiveStart {
        final String accountId;

        ActiveStart(String accountId) {
            this.accountId = accountId;
        }
    }

    /** A collector Floci started, and what it renews. */
    private static final class Collector {
        final String accountId;
        final String region;
        final String scraperId;
        final String scraperArn;
        final Cluster cluster;
        final Role writer;
        final Role source;
        /** Whether its roles' next sessions may be issued ({@link #renewable}). */
        final BooleanSupplier renewable;
        /** Whether it writes to a CloudWatch dataset, as a {@link CloudWatchCollector}. */
        final boolean cloudWatch;
        /** The scraper's managed exporter, or null when it has none. */
        final ManagedExporter exporter;
        /** When the OpenSearch domain its exporter collects from was created, as the scraper resolved it. */
        final Instant openSearchDomainCreatedAt;
        /** What its link-local address on the container credentials endpoint's network is held under. */
        final String endpointOwner;
        /** The scraper's service-linked role, which its managed exporter reads what it collects from as. */
        final String serviceRoleArn;
        volatile String containerId;
        volatile Closeable logFollow;
        volatile Instant tokenMintedAt;
        volatile String writerKeyId;
        /** Whether a CloudWatch collector was handed its session as keys, the endpoint being out of its reach. */
        volatile boolean keysHanded;
        /** Its exporter's container, or null while it runs none. */
        volatile String exporterContainerId;
        /** How its exporter runs, or null while it runs none. */
        volatile ExporterRun exporterRun;
        /** The certificates its exporter answers its job alone with, or null while it runs none that does. */
        volatile ExporterTls exporterTls;

        Collector(String accountId, String region, String scraperId, String scraperArn, Cluster cluster, Role writer,
                  Role source, BooleanSupplier renewable, boolean cloudWatch, ManagedExporter exporter,
                  Instant openSearchDomainCreatedAt, String serviceRoleArn) {
            this.accountId = accountId;
            this.region = region;
            this.scraperId = scraperId;
            this.scraperArn = scraperArn;
            this.cluster = cluster;
            this.writer = writer;
            this.source = source;
            this.renewable = renewable;
            this.cloudWatch = cloudWatch;
            this.exporter = exporter;
            this.openSearchDomainCreatedAt = openSearchDomainCreatedAt;
            this.endpointOwner = scraperArn + "#collector#" + UUID.randomUUID();
            this.serviceRoleArn = serviceRoleArn;
        }
    }

    /**
     * How a collector's managed exporter runs: its image and arguments, the Kafka broker it reads, which the collector
     * names in its hosts file where Docker resolves no container names, or null, the metrics the collector keeps,
     * by the label naming what the resource's policy allows and a regex of those values, which its configuration is
     * written with, none when nothing was decided, and the host of the OpenSearch domain it reads, which the
     * collector's hosts file names, or null. Equal while what it collects from runs where it did and the policy lets it
     * read the same.
     */
    record ExporterRun(String image, List<String> command, RedpandaManager.SiblingBroker broker,
                       Map<String, String> kept, String domainHost) {

        /** The run of an exporter that reads no OpenSearch domain. */
        ExporterRun(String image, List<String> command, RedpandaManager.SiblingBroker broker,
                    Map<String, String> kept) {
            this(image, command, broker, kept, null);
        }
    }

    /**
     * A collector's container Docker did not confirm removed, what to close once it is, its address's holder, and its
     * exporter's container when Docker did not confirm that one removed either.
     */
    private record Unremoved(String scraperId, String containerId, Closeable logFollow, String endpointOwner,
                             String exporterContainerId) {
    }

    /** The collector could not run on its VPC's network alone, reaching Floci there; it is not started. */
    static final class OffItsVpcNetwork extends IllegalStateException {
        OffItsVpcNetwork(String message) {
            super(message);
        }
    }

    /** A static target of the collector's configuration is the host's side of its VPC network; it is not started. */
    static final class HostSideTarget extends IllegalStateException {
        HostSideTarget(String message) {
            super(message);
        }
    }

    /**
     * Where a collector runs: its VPC's Docker network, Floci's own address there (null with Floci native or on host
     * networking), and the base URL it reaches Floci at.
     */
    record VpcPlacement(String network, String flociAddress, String flociBaseUrl) {
    }

    /** A collector whose DNS queries are answered the MSK names of its own VPC alone, and where that VPC is. */
    private record Confined(String containerId, String accountId, String region, String vpcId) {
    }

    /**
     * A collector whose exporter reads an OpenSearch domain, the one created at {@code domainCreatedAt}, and what the
     * domain's security groups see of it: its account, its VPC and its own groups.
     */
    private record DomainReader(String containerId, String scraperId, String scraperArn, String domainArn,
                                Instant domainCreatedAt, String accountId, String vpcId, Set<String> groupIds) {
    }

    /** A static target a job of the configuration names, as written. */
    record StaticTarget(String job, String target) {

        /** The host it names: an IP literal without its brackets or port, or a name without its port. */
        String host() {
            String host = target.strip();
            if (host.startsWith("[")) {
                int end = host.indexOf(']');
                return end > 1 ? host.substring(1, end) : host;
            }
            int colon = host.lastIndexOf(':');
            return colon >= 0 && host.indexOf(':') == colon ? host.substring(0, colon) : host;
        }

        boolean ipv6() {
            return host().contains(":");
        }

        boolean ip() {
            return isIpLiteral(host());
        }

        /** The reason the target is refused: {@code why}, after the job and the target. */
        String refused(String why) {
            return "The scrape job " + job + " targets " + target + ": " + why + ".";
        }
    }

    /** No subnet of the scraper had an address to give the collector. */
    private static final class NoAddress extends IllegalStateException {
        NoAddress(List<String> subnetIds) {
            super("Insufficient IP address space: no subnet of " + subnetIds + " has an IP address available.");
        }
    }
}
