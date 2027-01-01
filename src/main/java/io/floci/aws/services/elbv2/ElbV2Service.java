package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.BoundedMaps;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.KeptMembers;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmCertificateReferenceProvider.CertificateReference;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.EmulatorOriginSource;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.VpcAddressRelays;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.ClientCertificateIdentityFilter;
import io.floci.aws.services.elbv2.model.DrainingTarget;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.floci.aws.services.elbv2.model.ReservedCapacity;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.RuleTransform;
import io.floci.aws.services.elbv2.model.SubnetAddresses;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.elbv2.model.TargetHealth;
import io.floci.aws.services.elbv2.model.TrustStore;
import io.floci.aws.services.iam.ServerCertificateReferenceProvider;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class ElbV2Service implements ResourceProvider, ServerCertificateReferenceProvider, VpcDependencyProvider,
        EmulatorOriginSource {

    private static final List<String> CONDITION_FIELDS = List.of("http-header", "http-request-method",
            "host-header", "query-string", "path-pattern", "source-ip");
    /** The fields of which a rule has "zero or one", as the Application Load Balancers guide says. */
    private static final List<String> SINGLE_CONDITION_FIELDS = List.of("host-header", "http-request-method",
            "path-pattern", "source-ip");
    private static final int MOST_CONDITIONS = 5;
    private static final int MOST_CONDITION_VALUES = 5;
    private static final int MOST_CONDITION_WILDCARDS = 6;
    /** A host-header value has a dot and, beside letters, digits, dots and hyphens, only wildcards. */
    private static final Pattern CONDITION_HOST_NAME = Pattern.compile("[A-Za-z0-9.*?-]*\\.[A-Za-z0-9.*?-]*");
    private static final Pattern CONDITION_METHOD = Pattern.compile("[A-Z_-]+");
    private static final Logger LOG = Logger.getLogger(ElbV2Service.class);
    private static final String ONE_CERTIFICATE_REQUIRED = "You must provide exactly one certificate.";
    static final String DEFAULT_SSL_POLICY = "ELBSecurityPolicy-2016-08";
    /** The protocol of a listener created without one, on any load balancer but a Gateway Load Balancer. */
    static final String DEFAULT_PROTOCOL = "HTTP";
    private static final String DEFAULT_GRPC_MATCHER = "12";
    private static final String DEFAULT_GRPC_HEALTH_CHECK_PATH = "/AWS.ALB/healthcheck";
    private static final Pattern GRPC_MATCHER = Pattern.compile("[0-9]{1,2}(?:-[0-9]{1,2})?(?:,[0-9]{1,2}(?:-[0-9]{1,2})?)*");
    private static final Pattern SECURITY_GROUP_ID = Pattern.compile("sg-(?:[0-9a-f]{8}|[0-9a-f]{17})");
    /** {@code targetgroup/<name>/<id>}. */
    private static final Pattern TARGET_GROUP_RESOURCE = Pattern.compile("targetgroup/[^/]+/[^/]+");
    /**
     * "Certificates per Application Load Balancer (excluding default certificates)", the one
     * certificate quota the reference publishes a number for, and the number
     * {@code DescribeAccountLimits} reports.
     */
    public static final int CERTIFICATES_PER_LOAD_BALANCER = 25;
    private static final int REMEMBERED_DELETED_LISTENERS = 10_000;
    static final int LISTENERS_PER_LOAD_BALANCER = 50;
    /** {@code LoadBalancerTypeEnum}, in the model's order. */
    private static final List<String> LOAD_BALANCER_TYPES = List.of("application", "network", "gateway");
    private static final List<String> TARGET_TYPES = List.of("lambda", "ip", "instance", "alb");
    private static final List<String> PREFIX_FOR_IPV6_SOURCE_NAT_VALUES = List.of("on", "off");
    private static final List<String> PRIVATE_LINK_RULES_VALUES = List.of("on", "off");
    private static final Pattern IPAM_POOL_ID = Pattern.compile("ipam-pool-[a-zA-Z0-9]+");
    /** The daily decreases that DescribeProvisionedCapacity counts from. */
    private static final int LEGACY_DECREASES_PER_DAY = 4;
    private static final String WITHOUT_PUBLIC_IPV4 = "dualstack-without-public-ipv4";
    private static final List<String> IP_ADDRESS_TYPES = List.of("ipv4", "dualstack", WITHOUT_PUBLIC_IPV4);
    private static final String NETWORK = "network";
    private static final int MAX_IDENTITY_FILTERS = 100;
    private static final int MAX_IDENTITY_FILTER_VALUE_LENGTH = 256;
    /** How often a load balancer that has left tries to give its network interfaces back, before Floci starts again. */
    private static final int RELEASE_ATTEMPTS = 5;
    /** From when on the log says how long such an interface stayed in use. */
    Duration slowRelease = Duration.ofSeconds(10);

    private final ElbV2VpcNetworkManager vpcNetworks;

    public ElbV2Service(ElbV2VpcNetworkManager vpcNetworks) {
        this(vpcNetworks, null);
    }

    @Inject
    public ElbV2Service(ElbV2VpcNetworkManager vpcNetworks, ElbV2LoadBalancerAddresses addresses) {
        this.vpcNetworks = vpcNetworks;
        this.addresses = addresses;
    }

    String dedicatedListenerHost() {
        return addresses == null ? "127.0.0.1" : addresses.dedicatedListenerHost();
    }

    /** {@link ElbV2LoadBalancerAddresses#relaysNameClients}, for a listener's own socket on {@code host}. */
    boolean relaysNameClients(String host) {
        return addresses != null && ElbV2LoadBalancerAddresses.relaysNameClients(host);
    }

    /** {@link ElbV2LoadBalancerAddresses#isNodeRelay}. */
    boolean isNodeRelay(String containerId, int port) {
        return addresses != null && addresses.isNodeRelay(containerId, port);
    }

    /** {@link ElbV2LoadBalancerAddresses#isNodeAddress}. */
    boolean isNodeAddress(String address, int port) {
        return addresses != null && addresses.isNodeAddress(address, port);
    }
    /** The longest {@code deregistration_delay.timeout_seconds} AWS takes. */
    private static final long MAX_DEREGISTRATION_DELAY_SECONDS = 3600;

    @Inject
    ElbV2DataPlane dataPlane;

    @Inject
    ElbV2HealthChecker healthChecker;

    @Inject
    RegionResolver regionResolver;

    @Inject
    Ec2Service ec2Service;

    /** Left null by the unit tests, which wire this service without IPAM: a pool is not looked up then. */
    @Inject
    Ec2IpamService ipam;

    @Inject
    StorageFactory storageFactory;

    @Inject
    EmulatorConfig config;

    /**
     * Left null by the unit tests, which wire this service without IAM or ACM. A referrer with no
     * resolver keeps the behaviour it had before the check existed, rather than refusing every
     * certificate because it cannot look one up.
     */
    @Inject
    CertificateReferenceResolver certificateResolver;

    /** Left null by the unit tests, which wire this service without EC2 security-group enforcement. */
    @Inject
    Instance<SecurityGroupFirewallManager> securityGroupFirewall;
    @Inject
    ElbV2AccessLogs accessLogs;

    /** Left null by the unit tests, which wire this service without trust stores: none is found then. */
    @Inject
    ElbV2TrustStores trustStores;

    /**
     * Left null by the unit tests that wire this service without it: a deregistered target then leaves its group at
     * once, as it did before targets drained.
     */
    @Inject
    ElbV2TargetDrains drains;

    /** Null for the unit tests that wire this service without load balancer addresses in the VPC. */
    private final ElbV2LoadBalancerAddresses addresses;

    // region → ARN → resource
    private Map<String, Map<String, LoadBalancer>> loadBalancers = new ConcurrentHashMap<>();
    private Map<String, Map<String, TargetGroup>> targetGroups = new ConcurrentHashMap<>();
    private Map<String, Map<String, Listener>> listeners = new ConcurrentHashMap<>();
    private Map<String, Map<String, Rule>> rules = new ConcurrentHashMap<>();
    /** Load balancers that DeleteLoadBalancer has taken away and whose network interfaces are still to be released. */
    private Map<String, Map<String, LoadBalancer>> leavingLoadBalancers = new ConcurrentHashMap<>();

    // The stores behind the maps above, which only see the current account; null without a StorageFactory
    private AccountAwareStorageBackend<Map<String, LoadBalancer>> loadBalancerStore;
    private AccountAwareStorageBackend<Map<String, TargetGroup>> targetGroupStore;
    private AccountAwareStorageBackend<Map<String, Listener>> listenerStore;
    private AccountAwareStorageBackend<Map<String, Rule>> ruleStore;
    private AccountAwareStorageBackend<Map<String, LoadBalancer>> leavingLoadBalancerStore;
    private AccountAwareStorageBackend<Map<String, String>> tagStore;

    // indexes
    private final Map<String, List<String>> lbToListeners   = new ConcurrentHashMap<>(); // LB-ARN → listener ARNs
    private final Map<String, List<String>> listenerToRules  = new ConcurrentHashMap<>(); // Listener-ARN → rule ARNs
    private final Map<String, Set<String>>  tgToLbs          = new ConcurrentHashMap<>(); // TG-ARN → LB-ARNs
    private final Map<String, Boolean> deletedListeners = BoundedMaps.firstInFirstOut(REMEMBERED_DELETED_LISTENERS);
    /** Held while a target group's name is checked and taken, so that two creates at once make one group. */
    private final Object targetGroupNames = new Object();

    // tags: resource-ARN → {key → value}
    private Map<String, Map<String, String>> tags = new ConcurrentHashMap<>();

    /** The accounts of {@code floci.services.elbv2.single-zone-alb-accounts}; see {@link #minimumAlbZones}. */
    private Set<String> singleZoneAlbAccounts = Set.of();

    public ElbV2Service() {
        this(null, null);
    }

    public ElbV2Service(ElbV2LoadBalancerAddresses addresses) {
        this(null, addresses);
    }

    /** DNS selects the resource owner independently of a management request's account. */
    List<LoadBalancer> findByDnsName(String name) {
        if (name == null || name.isBlank()) {
            return List.of();
        }
        String normalized = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        if (normalized.regionMatches(true, 0, "dualstack.", 0, "dualstack.".length())) {
            normalized = normalized.substring("dualstack.".length());
        }
        String target = normalized;
        Collection<Map<String, LoadBalancer>> regions =
                loadBalancerStore != null ? loadBalancerStore.scanAllAccounts() : loadBalancers.values();
        return regions.stream().flatMap(region -> region.values().stream())
                .filter(lb -> target.equalsIgnoreCase(lb.getDnsName()))
                .toList();
    }

    /**
     * Reads {@code floci.services.elbv2.single-zone-alb-accounts} and refuses, at startup, a value that
     * is not a 12-digit account id, so a typo cannot silently leave the exception off.
     */
    void readSingleZoneAlbAccounts() {
        if (config == null) {
            singleZoneAlbAccounts = Set.of();
            return;
        }
        // Entries are trimmed, and a blank one (an empty value or a trailing comma) lists nothing, so
        // "111111111111, 222222222222" lists both and blanking the setting turns it off.
        List<String> accounts = config.services().elbv2().singleZoneAlbAccounts().orElse(List.of()).stream()
                .filter(account -> account != null && !account.isBlank())
                .map(String::trim)
                .toList();
        for (String account : accounts) {
            if (!account.matches("[0-9]{12}")) {
                throw new IllegalStateException("floci.services.elbv2.single-zone-alb-accounts must list 12-digit"
                        + " account ids, not '" + account + "'");
            }
        }
        singleZoneAlbAccounts = Set.copyOf(accounts);
    }

    /**
     * The fewest Availability Zones an Application Load Balancer of the calling account takes in
     * {@code region}. An explicit {@code floci.services.elbv2.alb-zone-rule-by-region} entry for the region
     * decides first, {@code aws} included, for every account. Otherwise Floci lowers the minimum to one for
     * the accounts {@code floci.services.elbv2.single-zone-alb-accounts} lists, and then the global rule and
     * the default decide ({@link #requiresTwoAlbZones}). Nothing is listed by default.
     */
    private int minimumAlbZones(String region) {
        if (!singleZoneAlbAccounts.isEmpty() && regionalAlbZoneRule(region) == null
                && singleZoneAlbAccounts.contains(regionResolver.getAccountId())) {
            return 1;
        }
        return requiresTwoAlbZones(region) ? 2 : 1;
    }

    /** The region's explicit {@code floci.services.elbv2.alb-zone-rule-by-region} entry, or null. */
    private EmulatorConfig.AlbZoneRule regionalAlbZoneRule(String region) {
        if (config == null) {
            return null;
        }
        Map<String, EmulatorConfig.AlbZoneRule> regions = config.services().elbv2().albZoneRuleByRegion();
        return regions == null ? null : regions.get(region);
    }

    @PostConstruct
    void initializeStorage()
    {
        readSingleZoneAlbAccounts();
        if (storageFactory == null) {
            return;
        }
        this.loadBalancerStore = storageFactory.create("elbv2", "elbv2-load-balancers.json",
                new TypeReference<Map<String, Map<String, LoadBalancer>>>() {});
        this.loadBalancers = new StorageBackedMap<>(loadBalancerStore);
        this.targetGroupStore = storageFactory.create("elbv2", "elbv2-target-groups.json",
                new TypeReference<Map<String, Map<String, TargetGroup>>>() {});
        this.targetGroups = new StorageBackedMap<>(targetGroupStore);
        this.listenerStore = storageFactory.create("elbv2", "elbv2-listeners.json",
                new TypeReference<Map<String, Map<String, Listener>>>() {});
        this.listeners = new StorageBackedMap<>(listenerStore);
        this.ruleStore = storageFactory.create("elbv2", "elbv2-rules.json",
                new TypeReference<Map<String, Map<String, Rule>>>() {});
        this.rules = new StorageBackedMap<>(ruleStore);
        this.leavingLoadBalancerStore = storageFactory.create("elbv2", "elbv2-leaving-load-balancers.json",
                new TypeReference<Map<String, Map<String, LoadBalancer>>>() {});
        this.leavingLoadBalancers = new StorageBackedMap<>(leavingLoadBalancerStore);
        this.tagStore = storageFactory.create("elbv2", "elbv2-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.tags = new StorageBackedMap<>(tagStore);
        normalizeStoredRegions(loadBalancers, loadBalancerStore);
        normalizeStoredRegions(targetGroups, targetGroupStore);
        normalizeStoredRegions(listeners, listenerStore);
        normalizeStoredRegions(rules, ruleStore);
        normalizeStoredRegions(leavingLoadBalancers, leavingLoadBalancerStore);
        normalizeRegionMaps(tags);
        rebuildIndexes();
    }

    private <V> void normalizeRegionMaps(Map<String, Map<String, V>> resources) {
        for (Map.Entry<String, Map<String, V>> entry : new ArrayList<>(resources.entrySet())) {
            if (!(entry.getValue() instanceof ConcurrentHashMap)) {
                resources.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
            }
        }
    }

    private record StoredRegion<V>(String accountId, String region, Map<String, V> resources) {}

    private <V> List<StoredRegion<V>> storedRegions(Map<String, Map<String, V>> resources,
                                                  AccountAwareStorageBackend<Map<String, V>> store) {
        List<StoredRegion<V>> stored = new ArrayList<>();
        if (store == null) {
            resources.forEach((region, values) -> stored.add(new StoredRegion<>(null, region, values)));
            return stored;
        }
        store.scanAllAccountsWithRawKeys().forEach((rawKey, values) -> {
            int slash = rawKey.indexOf('/');
            if (slash < 0 && store.getForAccount(config.defaultAccountId(), rawKey).isPresent()) {
                return;
            }
            String accountId = slash < 0 ? config.defaultAccountId() : rawKey.substring(0, slash);
            String region = slash < 0 ? rawKey : rawKey.substring(slash + 1);
            stored.add(new StoredRegion<>(accountId, region, values));
        });
        return stored;
    }

    private <V> void normalizeStoredRegions(Map<String, Map<String, V>> resources,
                                           AccountAwareStorageBackend<Map<String, V>> store) {
        if (store == null) {
            normalizeRegionMaps(resources);
            return;
        }
        for (StoredRegion<V> stored : storedRegions(resources, store)) {
            Map<String, V> concurrent = stored.resources() instanceof ConcurrentHashMap
                    ? stored.resources() : new ConcurrentHashMap<>(stored.resources());
            store.putForAccount(stored.accountId(), stored.region(), concurrent);
            store.deleteRaw(stored.region());
        }
    }

    /**
     * Drops one entry from an ARN index. The list has to be looked up rather than defaulted:
     * {@code getOrDefault(key, List.of())} hands back an immutable list whose {@code remove}
     * throws, which the Query path reports as an {@code InternalFailure}.
     */
    private static void removeFromIndex(Map<String, List<String>> index, String key, String value) {
        List<String> entries = index.get(key);
        if (entries != null) {
            entries.remove(value);
        }
    }

    private <V> void persistRegion(Map<String, Map<String, V>> resources, String region) {
        Map<String, V> regionResources = resources.get(region);
        if (regionResources != null) {
            resources.put(region, regionResources);
        }
    }

    /**
     * Rebuilds the in-memory indexes from the storage-backed maps. Pure and in-process on purpose:
     * nothing reachable from {@link #initializeStorage()} may call an injected collaborator, because
     * {@link ElbV2DataPlane} calls back into this service and CDI has not registered the instance in
     * the ApplicationScoped context yet — re-entering bean creation instead (issue #1913). Runtime
     * side effects belong in {@link #restorePersistedRuntime()}.
     */
    private void rebuildIndexes()
    {
        lbToListeners.clear();
        listenerToRules.clear();
        tgToLbs.clear();

        for (Map<String, Listener> regionListeners : allAccounts(listeners, listenerStore)) {
            for (Listener listener : regionListeners.values()) {
                lbToListeners.computeIfAbsent(listener.getLoadBalancerArn(), k -> new CopyOnWriteArrayList<>())
                        .add(listener.getListenerArn());
            }
        }
        for (Map<String, Rule> regionRules : allAccounts(rules, ruleStore)) {
            for (Rule rule : regionRules.values()) {
                listenerToRules.computeIfAbsent(rule.getListenerArn(), k -> new CopyOnWriteArrayList<>())
                        .add(rule.getRuleArn());
            }
        }
        for (Map<String, TargetGroup> regionTargetGroups : allAccounts(targetGroups, targetGroupStore)) {
            for (TargetGroup targetGroup : regionTargetGroups.values()) {
                tgToLbs.computeIfAbsent(targetGroup.getTargetGroupArn(), k -> ConcurrentHashMap.newKeySet())
                        .addAll(targetGroup.getLoadBalancerArns());
            }
        }
    }

    List<TargetGroup> everyAccountsTargetGroups() {
        return allAccounts(targetGroups, targetGroupStore).stream().flatMap(region -> region.values().stream()).toList();
    }

    /** Every account's region maps; the indexes are keyed by ARN, which already names the account. */
    private static <V> Collection<Map<String, V>> allAccounts(Map<String, Map<String, V>> resources,
                                                              AccountAwareStorageBackend<Map<String, V>> store) {
        return store == null ? resources.values() : store.scanAllAccounts();
    }

    /**
     * Brings the data plane and health checks back up for state restored from disk. Invoked from
     * {@link ElbV2StartupHook} once the bean is fully constructed, alongside the other services that
     * restore persisted runtime after {@code storageFactory.loadAll()}. Startup has no request, so each
     * account that stored anything is restored as itself rather than as the default account.
     */
    public void restorePersistedRuntime()
    {
        if (config != null) {
            ElbV2DataPlane.validateConfiguration(config.services().elbv2());
        }
        if (addresses != null) {
            addresses.recoverRelays();
        }
        refreshCanonicalHostedZones();
        dropMissingTargets();
        if (vpcNetworks != null) {
            for (StoredRegion<LoadBalancer> stored : storedRegions(leavingLoadBalancers, leavingLoadBalancerStore)) {
                stored.resources().values().forEach(balancer ->
                        releaseInBackground(stored.accountId(), stored.region(), balancer));
            }
            for (StoredRegion<LoadBalancer> stored : storedRegions(loadBalancers, loadBalancerStore)) {
                Runnable persist = () -> persistStoredLoadBalancers(stored);
                for (LoadBalancer balancer : stored.resources().values()) {
                    try {
                        if (vpcNetworks.enabled()
                                && ElbV2VpcNetworkManager.needsBackendInterfaces(balancer.getType())) {
                            balancer.setState("provisioning");
                            persist.run();
                        }
                        vpcNetworks.reconcile(balancer, persist);
                        if (vpcNetworks.enabled()
                                && ElbV2VpcNetworkManager.needsBackendInterfaces(balancer.getType())) {
                            balancer.setState("active");
                            persist.run();
                        }
                    } catch (RuntimeException failure) {
                        if (vpcNetworks.enabled()
                                && ElbV2VpcNetworkManager.needsBackendInterfaces(balancer.getType())) {
                            balancer.setState("failed");
                            persist.run();
                        }
                        LOG.warnv(failure, "ELBv2 backend network could not be restored for {0}",
                                balancer.getLoadBalancerArn());
                    }
                }
            }
        }
        if (healthChecker != null) {
            for (StoredRegion<TargetGroup> stored : storedRegions(targetGroups, targetGroupStore)) {
                for (TargetGroup targetGroup : stored.resources().values()) {
                    healthChecker.startMonitoring(targetGroup);
                    if (!targetGroup.getTargets().isEmpty()) {
                        healthChecker.addTargets(targetGroup.getTargetGroupArn(), targetGroup.getTargets(), targetGroup);
                    }
                }
            }
        }
        if (drains != null) {
            for (StoredRegion<TargetGroup> stored : storedRegions(targetGroups, targetGroupStore)) {
                stored.resources().values().forEach(targetGroup -> resumeDrains(stored.region(), targetGroup));
            }
        }
        if (dataPlane != null) {
            for (StoredRegion<Listener> stored : storedRegions(listeners, listenerStore)) {
                String region = stored.region();
                for (Listener listener : stored.resources().values()) {
                    try {
                        RequestScopes.runAs(stored.accountId(), region,
                                () -> restoreListener(region, listener.getListenerArn()));
                    } catch (RuntimeException failure) {
                        LOG.warnv("ELBv2 saved listener {0} could not be restored ({1}: {2}); its configuration is retained",
                                listener.getListenerArn(), failure.getClass().getSimpleName(), failure.getMessage());
                    }
                }
            }
            for (StoredRegion<Listener> stored : storedRegions(listeners, listenerStore)) {
                stored.resources().values().forEach(listener -> awaitPort(listener.getPort()));
            }
        }
        for (StoredRegion<LoadBalancer> stored : storedRegions(loadBalancers, loadBalancerStore)) {
            for (String loadBalancerArn : List.copyOf(stored.resources().keySet())) {
                RequestScopes.runAs(stored.accountId(), stored.region(),
                        () -> serveNodes(stored.region(), loadBalancerArn, Set.of()));
            }
        }
        if (vpcNetworks != null && vpcNetworks.frontendsEnabled()) {
            ec2Service.restorePrivateLinkFrontends();
        }
    }

    /**
     * Serves the load balancer's nodes in its VPC, with addresses in the VPC on, each relaying every listener port
     * of the load balancer to that listener's own socket, after removing its nodes in {@code subnetsLeft} that it
     * has left. Runs after each change to the load balancer's subnets or listeners, under its node lock, so the
     * listeners of the last change are the ones served whatever order concurrent changes finish in. A listener whose
     * socket cannot start is logged and left out, and the next change tries again.
     */
    private void serveNodes(String region, String loadBalancerArn, Collection<String> subnetsLeft) {
        if (addresses == null) {
            return;
        }
        synchronized (addresses.lock(loadBalancerArn)) {
            LoadBalancer lb = loadBalancers.getOrDefault(region, Map.of()).get(loadBalancerArn);
            Set<String> left = new HashSet<>(subnetsLeft);
            if (lb != null) {
                lb.getAvailabilityZones().forEach(zone -> left.remove(zone.getSubnetId()));
            }
            addresses.discard(loadBalancerArn, left);
            if (lb == null || dataPlane == null) {
                return;
            }
            boolean protectedFrontend = vpcNetworks != null && vpcNetworks.frontendsEnabled()
                    && "application".equals(lb.getType());
            if (!addresses.inVpc(lb) || protectedFrontend) {
                dataPlane.closeDedicatedSocketsForLoadBalancer(loadBalancerArn);
                if (protectedFrontend) {
                    addresses.discard(loadBalancerArn, lb.getAvailabilityZones().stream()
                            .map(AvailabilityZone::getSubnetId).toList());
                    if (lb.getAvailabilityZones().stream().anyMatch(zone -> zone.getNodeAddress() != null)) {
                        lb.getAvailabilityZones().forEach(zone -> zone.setNodeAddress(null));
                        persistRegion(loadBalancers, region);
                    }
                }
                return;
            }
            List<Listener> served = listeners.getOrDefault(region, Map.of()).values().stream()
                    .filter(listener -> loadBalancerArn.equals(listener.getLoadBalancerArn())
                            && listener.getPort() != null)
                    .sorted(Comparator.comparing(Listener::getPort))
                    .toList();
            List<VpcAddressRelays.Forward> forwards = new ArrayList<>();
            for (Listener listener : served) {
                try {
                    int port = dataPlane.dedicatedPort(listener.getListenerArn(), addresses::targetsPort);
                    if (port > 0) {
                        forwards.add(new VpcAddressRelays.Forward(listener.getPort(), port, null,
                                dataPlane.readsPreface(listener.getListenerArn(), port)));
                    }
                } catch (RuntimeException e) {
                    LOG.warnv(e, "ELBv2 listener {0} is not served at its load balancer''s addresses",
                            listener.getListenerArn());
                }
            }
            if (addresses.serve(lb, AwsArnUtils.parse(loadBalancerArn).accountId(), region, forwards,
                    relaysHaveItsAddresses(lb))) {
                persistRegion(loadBalancers, region);
            }
        }
    }

    // ── Load Balancers ────────────────────────────────────────────────────────

    /**
     * The subnets a CreateLoadBalancer or SetSubnets request names: {@code Subnets}, or else the subnet
     * of each {@code SubnetMappings} entry. The two are alternatives, so a request that names subnets
     * both ways is refused with the error AWS gives; an empty one does not count.
     */
    public static List<String> requestedSubnets(List<String> subnets, List<String> mappingSubnetIds) {
        if (!subnets.isEmpty() && !mappingSubnetIds.isEmpty()) {
            throw new AwsException("ValidationError",
                    "You can specify either subnets or subnet mappings, not both", 400);
        }
        return mappingSubnetIds.isEmpty() ? subnets : mappingSubnetIds;
    }

    /**
     * Resolving the subnets and publishing the balancer happen under EC2's subnet lock, so a
     * DeleteSubnet cannot pass its dependency check in between and leave the balancer on a subnet
     * that is gone. A {@code Type} outside the model's enum is refused, as AWS refuses it, rather
     * than read as an application load balancer, which is not the one IAM checks the request for.
     */
    public LoadBalancer createLoadBalancer(String region, String name, String scheme,
                                           String type, String ipAddressType,
                                           List<String> subnets, List<String> securityGroups,
                                           Map<String, String> initialTags) {
        return createLoadBalancer(region, name, scheme, type, ipAddressType, subnets, securityGroups, initialTags,
                Map.of());
    }

    /** With the {@code addresses} that {@code SubnetMappings} give the subnets, by subnet. */
    public LoadBalancer createLoadBalancer(String region, String name, String scheme,
                                           String type, String ipAddressType,
                                           List<String> subnets, List<String> securityGroups,
                                           Map<String, String> initialTags,
                                           Map<String, SubnetAddresses> addresses) {
        return createLoadBalancer(region, name, scheme, type, ipAddressType, subnets, securityGroups,
                initialTags, false, null, addresses, null);
    }

    /**
     * CreateLoadBalancer as a client sends it. AWS documents the call as idempotent: a request
     * naming an existing load balancer with the same type, scheme, IP address type, subnets,
     * security groups and tags succeeds and returns that load balancer, so an SDK or Terraform
     * retry after a lost response does not fail. A request that changes any of them gets
     * DuplicateLoadBalancerName with the message AWS gives for different settings. Internal callers keep {@link #createLoadBalancer}, which always
     * refuses a taken name, because CloudFormation tells a balancer it created from one it found
     * by that error. They also wait until its nodes run in its VPC. A client doesn't: while many containers start, that
     * takes longer than it may wait. As on AWS, the load balancer is {@code provisioning} until then.
     */
    public LoadBalancer createLoadBalancerRequest(String region, String name, String scheme,
                                                  String type, String ipAddressType,
                                                  List<String> subnets, List<String> securityGroups,
                                                  Map<String, String> initialTags) {
        return createLoadBalancerRequest(region, name, scheme, type, ipAddressType, subnets, securityGroups,
                initialTags, null);
    }

    /**
     * The same request with its {@code EnablePrefixForIpv6SourceNat} setting, which is on or off, and
     * on only for a load balancer whose IP address type is dualstack. A retry that names an existing
     * load balancer counts the setting among the settings that must match, an omitted one as off.
     */
    public LoadBalancer createLoadBalancerRequest(String region, String name, String scheme,
                                                  String type, String ipAddressType,
                                                  List<String> subnets, List<String> securityGroups,
                                                  Map<String, String> initialTags,
                                                  String enablePrefixForIpv6SourceNat) {
        return createLoadBalancerRequest(region, name, scheme, type, ipAddressType, subnets, securityGroups,
                initialTags, enablePrefixForIpv6SourceNat, Map.of(), null);
    }

    /**
     * As above, with the {@code addresses} its {@code SubnetMappings} give the subnets and the IPAM pool of its
     * {@code IpamPools}, null for none, which must match too.
     */
    LoadBalancer createLoadBalancerRequest(String region, String name, String scheme,
                                           String type, String ipAddressType,
                                           List<String> subnets, List<String> securityGroups,
                                           Map<String, String> initialTags, String enablePrefixForIpv6SourceNat,
                                           Map<String, SubnetAddresses> addresses, String ipv4IpamPoolId) {
        return createLoadBalancer(region, name, scheme, type, ipAddressType, subnets, securityGroups,
                initialTags, true, enablePrefixForIpv6SourceNat, addresses, ipv4IpamPoolId);
    }

    private LoadBalancer createLoadBalancer(String region, String name, String scheme,
                                            String type, String ipAddressType,
                                            List<String> subnets, List<String> securityGroups,
                                            Map<String, String> initialTags, boolean returnMatching,
                                            String enablePrefixForIpv6SourceNat,
                                            Map<String, SubnetAddresses> addresses, String ipv4IpamPoolId) {
        if (type != null && !LOAD_BALANCER_TYPES.contains(type)) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(type, "type", LOAD_BALANCER_TYPES));
        }
        requirePrefixForIpv6SourceNat(enablePrefixForIpv6SourceNat, ipAddressType != null ? ipAddressType : "ipv4");
        AtomicBoolean existed = new AtomicBoolean();
        LoadBalancer balancer = ec2Service.supplyWithSubnetReferencesHeld(region, () -> createLoadBalancerWithSubnetsHeld(
                region, name, scheme, type, ipAddressType, subnets, securityGroups, initialTags,
                returnMatching, existed, enablePrefixForIpv6SourceNat, addresses, ipv4IpamPoolId));
        if (vpcNetworks != null) {
            synchronized (balancer) {
                if (!isStored(region, balancer)) {
                    throw new AwsException("LoadBalancerNotFound", "The load balancer was deleted.", 400);
                }
                if (!"active".equals(balancer.getState())) {
                    boolean forClient = returnMatching && vpcNetworks.needsNetwork(balancer);
                    if (forClient && existed.get() && "provisioning".equals(balancer.getState())) {
                        return balancer;
                    }
                    try {
                        if (forClient) {
                            startNetwork(region, balancer);
                            return balancer;
                        }
                        vpcNetworks.reconcile(balancer, () -> persistRegion(loadBalancers, region));
                        balancer.setState("active");
                        persistRegion(loadBalancers, region);
                    } catch (RuntimeException failure) {
                        balancer.setState("failed");
                        persistRegion(loadBalancers, region);
                        if (existed.get()) {
                            throw failure;
                        }
                        try {
                            deleteLoadBalancer(region, balancer.getLoadBalancerArn());
                        } catch (RuntimeException cleanupFailure) {
                            failure.addSuppressed(cleanupFailure);
                        }
                        throw failure;
                    }
                }
            }
        }
        if (!existed.get()) {
            serveNodes(region, balancer.getLoadBalancerArn(), Set.of());
        }
        return balancer;
    }

    private boolean isStored(String region, LoadBalancer balancer) {
        return loadBalancers.getOrDefault(region, Map.of()).get(balancer.getLoadBalancerArn()) == balancer;
    }

    /** Makes the load balancer's network interfaces, and its nodes in a thread of its own, which no client waits for. */
    private void startNetwork(String region, LoadBalancer balancer) {
        String account = regionResolver.getAccountId();
        balancer.setState("provisioning");
        vpcNetworks.start(balancer, () -> persistRegion(loadBalancers, region), () -> isStored(region, balancer),
                failure -> RequestScopes.runAs(account, region, () -> finishCreation(region, balancer, failure)));
        persistRegion(loadBalancers, region);
    }

    /** The end of {@link #startNetwork}: the load balancer is {@code active}, or {@code failed} and can be deleted. */
    private void finishCreation(String region, LoadBalancer balancer, RuntimeException networkFailure) {
        String arn = balancer.getLoadBalancerArn();
        RuntimeException failure = networkFailure;
        if (failure == null) {
            try {
                serveNodes(region, arn, Set.of());
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        synchronized (balancer) {
            if (isStored(region, balancer)) {
                if ("provisioning".equals(balancer.getState())) {
                    balancer.setState(failure == null ? "active" : "failed");
                    persistRegion(loadBalancers, region);
                }
                if (failure != null) {
                    LOG.errorv(failure, "Could not make the network of load balancer {0}; it has failed and can be deleted",
                            arn);
                }
                return;
            }
        }
        // It was deleted, its account was purged, or everything was reset, while its network was made.
        try {
            vpcNetworks.release(balancer, () -> { });
        } catch (RuntimeException e) {
            LOG.debugv(e, "The network of {0}, which is gone, could not be released", arn);
        }
    }

    private LoadBalancer createLoadBalancerWithSubnetsHeld(String region, String name, String scheme,
                                                           String type, String ipAddressType,
                                                           List<String> subnets, List<String> securityGroups,
                                                           Map<String, String> initialTags,
                                                           boolean returnMatching, AtomicBoolean existed,
                                                           String enablePrefixForIpv6SourceNat,
                                                           Map<String, SubnetAddresses> addresses,
                                                           String ipv4IpamPoolId) {
        validateName(name, "load balancer");
        String lbType = type != null ? type : "application";
        String lbScheme = scheme != null ? scheme : "internet-facing";
        String ipType = ipAddressType != null ? ipAddressType : "ipv4";
        Map<String, LoadBalancer> regionLbs = loadBalancers.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
        // A name is taken per type: a network load balancer can have the name of an application one.
        LoadBalancer existing = regionLbs.values().stream()
                .filter(lb -> lb.getLoadBalancerName().equals(name) && lbType.equals(lb.getType()))
                .findFirst()
                .orElse(null);
        if (existing != null) {
            if (returnMatching) {
                if (sameCreateSettings(region, existing, lbType, lbScheme, ipType, subnets, securityGroups,
                                initialTags)
                        && ElbV2MappedAddresses.of(existing.getAvailabilityZones()).equals(addresses)
                        && Objects.equals(existing.getIpv4IpamPoolId(), ipv4IpamPoolId)
                        && Objects.equals(prefixForIpv6SourceNat(existing), enablePrefixForIpv6SourceNat == null
                                ? "off" : enablePrefixForIpv6SourceNat)) {
                    existed.set(true);
                    return existing;
                }
            }
            throw new AwsException("DuplicateLoadBalancerName",
                    "A load balancer with the same name '" + name + "' exists, but with different settings", 400);
        }

        String typePrefix = lbTypePrefix(lbType);
        String id = randomHex16();
        String arn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), ElbResourceType.LOAD_BALANCER.prefix() + typePrefix + "/" + name + "/" + id).toString();
        String dnsName = loadBalancerDnsName(name, id, lbType, lbScheme, region);
        requireSubnets(region, lbType, subnets);
        String vpcId = resolveSubnetVpcId(region, lbType, subnets);
        requireSecurityGroups(region, vpcId, securityGroups);

        LoadBalancer lb = new LoadBalancer();
        lb.setLoadBalancerArn(arn);
        lb.setDnsName(dnsName);
        lb.setCanonicalHostedZoneId(canonicalHostedZoneId(lbType, region));
        lb.setCreatedTime(Instant.now());
        lb.setLoadBalancerName(name);
        lb.setScheme(lbScheme);
        lb.setVpcId(vpcId);
        lb.setState(vpcNetworks != null && vpcNetworks.enabled()
                && ElbV2VpcNetworkManager.needsBackendInterfaces(lbType)
                ? "provisioning" : "active");
        lb.setType(lbType);
        lb.setIpAddressType(ipType);
        lb.setEnablePrefixForIpv6SourceNat(enablePrefixForIpv6SourceNat);
        lb.setRegion(region);
        if (securityGroups != null) lb.setSecurityGroups(new ArrayList<>(securityGroups));
        if (ipv4IpamPoolId != null) {
            requireIpamPool(region, lb, ipv4IpamPoolId, initialTags);
            lb.setIpv4IpamPoolId(ipv4IpamPoolId);
        }

        List<AvailabilityZone> zones = resolveAvailabilityZones(region, subnets);
        requireIpv6Blocks(region, lb, ipType, zones);
        ElbV2MappedAddresses.requireSupported(lb, ipType, addresses.values());
        requireNoPrivateAddressInSharedSubnet(region, addresses);
        giveAddresses(region, lb, zones, addresses, () -> {
            regionLbs.put(arn, lb);
            loadBalancers.put(region, regionLbs);
        });
        lbToListeners.put(arn, new ArrayList<>());
        if (!initialTags.isEmpty()) {
            tags.put(arn, new LinkedHashMap<>(initialTags));
        }
        emulatorOriginsChanged(lb);
        return lb;
    }

    private boolean sameCreateSettings(String region, LoadBalancer existing, String type, String scheme,
                                       String ipAddressType, List<String> subnets,
                                       List<String> securityGroups, Map<String, String> requestedTags) {
        Set<String> existingSubnets = existing.getAvailabilityZones() == null ? Set.of()
                : existing.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId)
                        .collect(Collectors.toSet());
        Set<String> existingGroups = existing.getSecurityGroups() == null ? Set.of()
                : new HashSet<>(existing.getSecurityGroups());
        List<String> requestedSubnets = subnets == null ? List.of() : subnets;
        if (new HashSet<>(requestedSubnets).size() != requestedSubnets.size()) {
            return false;
        }
        return type.equals(existing.getType())
                && scheme.equals(existing.getScheme())
                && ipAddressType.equals(existing.getIpAddressType())
                && existingSubnets.equals(new HashSet<>(requestedSubnets))
                && (existingGroups.equals(securityGroups == null ? Set.of() : new HashSet<>(securityGroups))
                        || (securityGroups == null || securityGroups.isEmpty())
                                && hasOnlyDefaultGroup(region, existing, existingGroups))
                && tags.getOrDefault(existing.getLoadBalancerArn(), Map.of())
                        .equals(requestedTags == null ? Map.of() : requestedTags);
    }

    /** Whether it has the group {@link ElbV2VpcNetworkManager} gives an Application Load Balancer made without one. */
    private boolean hasOnlyDefaultGroup(String region, LoadBalancer lb, Set<String> groups) {
        return "application".equals(lb.getType()) && lb.getVpcId() != null
                && ec2Service.defaultSecurityGroupOf(region, lb.getVpcId())
                        .filter(group -> groups.equals(Set.of(group.getGroupId()))).isPresent();
    }

    /**
     * Every load balancer type takes {@code Subnets} or {@code SubnetMappings}, and an Application Load
     * Balancer takes at least two by default, so a CreateLoadBalancer with fewer is refused before anything is
     * created, with the message AWS gives an Application or a Network Load Balancer. A Gateway Load
     * Balancer, which takes subnets the way a Network Load Balancer does, gets the Network one. AWS
     * counts before it looks a subnet up, so one subnet that does not exist gets this error too, not
     * SubnetNotFound. On create this runs after the duplicate-name check, because a CloudFormation stack
     * update finds the balancer it keeps through DuplicateLoadBalancerName, whatever subnets its
     * template names. SetSubnets takes the same subnets, so {@link #setSubnetsFromRequest} runs this on
     * a SetSubnets that names none, and {@link #setSubnets} on a list that names some, once it has the
     * balancer's type; whether the subnets span two Availability Zones is checked after they are looked
     * up. No public report shows what AWS answers a SetSubnets with one subnet, so it gets the create
     * message and order. For an account granted single-zone ALBs ({@link #minimumAlbZones}) one subnet
     * is enough, and none still gets the Application Load Balancer message. Where the regional zone
     * policy ({@link #requiresTwoAlbZones}) accepts one zone, one subnet is enough for every account
     * and none gets the Network Load Balancer message.
     */
    private void requireSubnets(String region, String lbType, List<String> subnets) {
        int count = subnets == null ? 0 : subnets.size();
        if ("application".equals(lbType) && requiresTwoAlbZones(region) && count < minimumAlbZones(region)) {
            throw new AwsException("ValidationError",
                    "At least two subnets in two different Availability Zones must be specified", 400);
        }
        if (count == 0) {
            throw new AwsException("ValidationError", "At least one subnet must be specified", 400);
        }
    }

    /**
     * The regional ALB zone policy: {@code floci.services.elbv2.alb-zone-rule-by-region} for the
     * region, then {@code floci.services.elbv2.alb-zone-rule}, then the default requirement for two Availability Zones.
     */
    public boolean requiresTwoAlbZones(String region) {
        EmulatorConfig.AlbZoneRule rule = EmulatorConfig.AlbZoneRule.AWS;
        if (config != null) {
            EmulatorConfig.ElbV2ServiceConfig settings = config.services().elbv2();
            if (settings.albZoneRule() != null) {
                rule = settings.albZoneRule();
            }
            EmulatorConfig.AlbZoneRule regional = regionalAlbZoneRule(region);
            if (regional != null) {
                rule = regional;
            }
        }
        return switch (rule) {
            case AWS -> true;
            case ALLOW_SINGLE_ZONE -> false;
            case REQUIRE_TWO_ZONES -> true;
        };
    }

    /** Checks a replacement ALB subnet set before its existing load balancer is removed. */
    public void validateAlbSubnets(String region, List<String> subnetIds) {
        requireSubnets(region, "application", subnetIds);
        resolveSubnetVpcId(region, "application", subnetIds);
    }

    /**
     * Puts the load balancer on the zones with their addresses, or refuses and leaves it as it is. EC2's addresses are
     * held until {@code publish} has made it visible, so none is released or given to another resource in between.
     */
    private void giveAddresses(String region, LoadBalancer lb, List<AvailabilityZone> zones,
                               Map<String, SubnetAddresses> addresses, Runnable publish) {
        Runnable change = () -> {
            if (!addresses.isEmpty()) {
                ElbV2MappedAddresses.give(ec2Service, lb, zones, addresses,
                        loadBalancers.getOrDefault(region, Map.of()).values(),
                        subnetId -> relaysHaveItsAddresses(lb) ? this.addresses.address(lb, subnetId)
                                : Optional.empty());
            }
            lb.setAvailabilityZones(zones);
            publish.run();
        };
        if (addresses.isEmpty()) {
            change.run();
        } else {
            ec2Service.runWithAddressesHeld(change);
        }
    }

    /**
     * Whether the relays of the load balancer's nodes take the private addresses it was given. With VPC networks its
     * network interfaces have them.
     */
    private boolean relaysHaveItsAddresses(LoadBalancer lb) {
        return addresses != null && addresses.inVpc(lb) && (vpcNetworks == null || !vpcNetworks.needsNetwork(lb));
    }

    /** The association of an Elastic IP that a load balancer has in one of its subnets. */
    @Override
    public Optional<String> elasticIpAssociation(String region, String allocationId) {
        return loadBalancers.getOrDefault(region, Map.of()).values().stream()
                .flatMap(lb -> lb.getAvailabilityZones().stream())
                .filter(zone -> allocationId.equals(zone.getAllocationId()))
                .map(AvailabilityZone::getAssociationId).findFirst();
    }

    @Override
    public Map<String, Set<String>> privateIpsBySubnet(String region) {
        Map<String, Set<String>> held = new HashMap<>();
        zonesWithoutInterface(region).filter(zone -> zone.getPrivateIpv4Address() != null)
                .forEach(zone -> held.computeIfAbsent(zone.getSubnetId(), ignored -> new HashSet<>())
                        .add(zone.getPrivateIpv4Address()));
        return held;
    }

    @Override
    public Set<String> ipv6Addresses(String region) {
        return zonesWithoutInterface(region).map(AvailabilityZone::getIpv6Address).filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    /** A load balancer with a network of its own has its static addresses on its interfaces, which EC2 knows. */
    private Stream<AvailabilityZone> zonesWithoutInterface(String region) {
        return loadBalancers.getOrDefault(region, Map.of()).values().stream()
                .filter(lb -> vpcNetworks == null || !vpcNetworks.needsNetwork(lb))
                .flatMap(lb -> lb.getAvailabilityZones().stream());
    }

    /**
     * A subnet is in use while a load balancer is configured with it. Account-scoped through the
     * request-scoped storage, and a target group does not count: it pins nothing in AWS either.
     */
    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return loadBalancers.getOrDefault(region, Map.of()).values().stream()
                .anyMatch(lb -> lb.getAvailabilityZones().stream()
                        .anyMatch(zone -> subnetId.equals(zone.getSubnetId())));
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return loadBalancers.getOrDefault(region, Map.of()).values().stream()
                .anyMatch(lb -> vpcId.equals(lb.getVpcId()));
    }

    /**
     * As {@link #hasSubnetDependency}, for the load balancers that accounts other than the caller's have; not those
     * of an account that holds a subnet of that id itself, whose balancer is in its own.
     */
    @Override
    public boolean hasSubnetDependencyOfOtherAccounts(String region, String subnetId,
                                                      Predicate<String> accountHoldsSubnet) {
        String caller = regionResolver.getAccountId();
        Collection<Map<String, LoadBalancer>> regions =
                loadBalancerStore != null ? loadBalancerStore.scanAllAccounts() : List.of();
        return regions.stream().flatMap(regionLbs -> regionLbs.values().stream())
                .filter(lb -> region.equals(lb.getRegion()) && accountOf(lb) != null
                        && !caller.equals(accountOf(lb)) && !accountHoldsSubnet.test(accountOf(lb)))
                .anyMatch(lb -> lb.getAvailabilityZones().stream()
                        .anyMatch(zone -> subnetId.equals(zone.getSubnetId())));
    }

    private static String accountOf(LoadBalancer lb) {
        return AwsArnUtils.looksLikeArn(lb.getLoadBalancerArn())
                ? AwsArnUtils.parse(lb.getLoadBalancerArn()).accountId() : null;
    }

    private String loadBalancerDnsSuffix() {
        if (config == null) {
            return EmbeddedDnsServer.DEFAULT_SUFFIX;
        }
        return config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX);
    }

    /**
     * The DNS name a new load balancer gets, in the form {@code floci.services.elbv2.dns-name-strategy}
     * selects. The AWS form is the documented one: an Application Load Balancer's name ends in a
     * decimal number and the region comes before {@code elb}, with {@code internal-} in front for an
     * internal scheme; a Network or Gateway Load Balancer's name ends in the id its ARN carries and
     * {@code elb} comes before the region.
     */
    private String loadBalancerDnsName(String name, String id, String type, String scheme, String region) {
        if (!awsDnsNames()) {
            return name + "-" + id + ".elb." + loadBalancerDnsSuffix();
        }
        String suffix = AwsRegions.dnsSuffixFor(region);
        if ("application".equals(type)) {
            String prefix = "internal".equals(scheme) ? "internal-" : "";
            long number = ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);
            return prefix + name + "-" + number + "." + region + ".elb." + suffix;
        }
        return name + "-" + id + ".elb." + region + "." + suffix;
    }

    boolean awsDnsNames() {
        if (config == null || config.services() == null || config.services().elbv2() == null) {
            return false;
        }
        return config.services().elbv2().dnsNameStrategy() == EmulatorConfig.ElbV2ServiceConfig.DnsNameStrategy.AWS;
    }

    /** DNS inspects the selected load balancer's listeners across management accounts. */
    List<Listener> findListenersForLoadBalancer(String loadBalancerArn) {
        Collection<Map<String, Listener>> regions =
                listenerStore != null ? listenerStore.scanAllAccounts() : listeners.values();
        return regions.stream().flatMap(region -> region.values().stream())
                .filter(listener -> loadBalancerArn.equals(listener.getLoadBalancerArn()))
                .toList();
    }

    public List<LoadBalancer> describeLoadBalancers(String region, List<String> arns, List<String> names,
                                                     String marker, Integer pageSize) {
        Map<String, LoadBalancer> regionLbs = loadBalancers.getOrDefault(region, Map.of());
        List<LoadBalancer> result = new ArrayList<>(regionLbs.values());

        if (arns != null && !arns.isEmpty()) {
            Set<String> arnSet = new HashSet<>(arns);
            result = result.stream().filter(lb -> arnSet.contains(lb.getLoadBalancerArn())).collect(Collectors.toList());
            if (result.size() != arnSet.size()) {
                throw ElbV2NotFound.loadBalancers();
            }
        }
        if (names != null && !names.isEmpty()) {
            Set<String> missing = new LinkedHashSet<>(names);
            result = result.stream().filter(lb -> names.contains(lb.getLoadBalancerName()))
                    .collect(Collectors.toList());
            // Load balancers of two types can have one name.
            result.forEach(lb -> missing.remove(lb.getLoadBalancerName()));
            if (!missing.isEmpty()) {
                throw ElbV2NotFound.loadBalancersNamed(List.copyOf(missing));
            }
        }
        return result;
    }

    /** An Application Load Balancer and the account and region that own it. */
    record ApplicationBalancer(String accountId, String region, String loadBalancerArn) {}

    /** Every account's Application Load Balancers, for the CloudWatch metrics each publishes. */
    List<ApplicationBalancer> applicationLoadBalancers() {
        List<ApplicationBalancer> balancers = new ArrayList<>();
        for (StoredRegion<LoadBalancer> stored : storedRegions(loadBalancers, loadBalancerStore)) {
            for (LoadBalancer balancer : List.copyOf(stored.resources().values())) {
                if ("application".equals(balancer.getType())) {
                    String arn = balancer.getLoadBalancerArn();
                    balancers.add(new ApplicationBalancer(AwsArnUtils.parse(arn).accountId(), stored.region(), arn));
                }
            }
        }
        return balancers;
    }

    /**
     * Deletes the load balancer with its listeners and its network interfaces. When that fails, it stays for another
     * attempt. One with deletion protection on is refused and stays as it is.
     */
    public void deleteLoadBalancer(String region, String arn) {
        removeLoadBalancer(region, arn, lb -> {
            if (vpcNetworks != null) {
                vpcNetworks.release(lb, () -> persistRegion(loadBalancers, region));
            }
        });
    }

    /**
     * {@link #deleteLoadBalancer} for DeleteLoadBalancer, which doesn't wait for the network. The load balancer and its
     * listeners are gone when this returns. Its network interfaces go afterwards, as those that an AWS service made do
     * once their resource is deleted, and until then they keep their subnets and security groups in use.
     */
    void startLoadBalancerDeletion(String region, String arn) {
        List<LoadBalancer> leaving = new ArrayList<>();
        removeLoadBalancer(region, arn, lb -> {
            if (vpcNetworks == null) {
                return;
            }
            if (lb.getBackendNetworkInterfaceIds().isEmpty()) {
                vpcNetworks.release(lb, () -> { });
                return;
            }
            leavingLoadBalancers.computeIfAbsent(region, ignored -> new ConcurrentHashMap<>()).put(arn, lb);
            persistRegion(leavingLoadBalancers, region);
            leaving.add(lb);
        });
        leaving.forEach(lb -> releaseInBackground(AwsArnUtils.parse(arn).accountId(), region, lb));
    }

    private void releaseInBackground(String account, String region, LoadBalancer lb) {
        Thread.ofVirtual().name("load-balancer-deletion-" + lb.getLoadBalancerName())
                .start(() -> RequestScopes.runAs(account, region, () -> releaseLeaving(region, lb)));
    }

    /** Tries again after a failure, a few times now and once more whenever Floci starts, and gives up when a reset forgets it. */
    private void releaseLeaving(String region, LoadBalancer lb) {
        String arn = lb.getLoadBalancerArn();
        long began = System.nanoTime();
        Set<String> held = new LinkedHashSet<>(lb.getBackendNetworkInterfaceIds());
        for (int attempt = 1; leavingLoadBalancers.getOrDefault(region, Map.of()).containsKey(arn); attempt++) {
            try {
                vpcNetworks.release(lb, () -> {
                    persistRegion(leavingLoadBalancers, region);
                    reportSlowRelease(arn, held, lb.getBackendNetworkInterfaceIds(), began);
                });
                Map<String, LoadBalancer> leaving = leavingLoadBalancers.get(region);
                if (leaving != null) {
                    leaving.remove(arn);
                    persistRegion(leavingLoadBalancers, region);
                }
            } catch (RuntimeException failure) {
                if (attempt == RELEASE_ATTEMPTS) {
                    LOG.errorv(failure, "Load balancer {0} is deleted, but its network interfaces {1} could not be released",
                            arn, lb.getBackendNetworkInterfaceIds());
                    return;
                }
                LOG.warnv(failure, "The network interfaces {0} of the deleted load balancer {1} are still in use after"
                        + " {2} s, and attempt {3} of {4} to release them failed",
                        // A copy, as the line can be written after the next attempt has emptied the list.
                        List.copyOf(lb.getBackendNetworkInterfaceIds()), arn, secondsSince(began), attempt,
                        RELEASE_ATTEMPTS);
                try {
                    Thread.sleep(Duration.ofSeconds(attempt));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Names those of {@code held} that are free now, each once, if that took long since {@code began}: the deletion, or
     * the start of Floci that resumed it.
     */
    private void reportSlowRelease(String arn, Set<String> held, List<String> left, long began) {
        Set<String> free = new LinkedHashSet<>(held);
        left.forEach(free::remove);
        held.removeAll(free);
        if (!free.isEmpty() && System.nanoTime() - began >= slowRelease.toNanos()) {
            LOG.infov("The network interfaces {0} of the deleted load balancer {1} became free after {2} s",
                    free, arn, secondsSince(began));
        }
    }

    private static long secondsSince(long began) {
        return Duration.ofNanos(System.nanoTime() - began).toSeconds();
    }

    /** Takes the load balancer and its listeners away once {@code network} has dealt with its network interfaces. */
    private void removeLoadBalancer(String region, String arn, Consumer<LoadBalancer> network) {
        Map<String, LoadBalancer> regionLbs = loadBalancers.get(region);
        if (regionLbs == null) {
            return; // AWS silently ignores non-existent LBs on delete
        }
        LoadBalancer lb = regionLbs.get(arn);
        if (lb == null) {
            return;
        }
        List<String> listenerArns;
        synchronized (lb) {
            if (regionLbs.get(arn) != lb) {
                return;
            }
            if ("true".equals(lb.getAttributes().get(ElbV2DefaultAttributes.DELETION_PROTECTION))) {
                throw new AwsException("OperationNotPermitted",
                        "Load balancer '" + arn + "' cannot be deleted because deletion protection is enabled", 400);
            }
            network.accept(lb);
            if (!regionLbs.remove(arn, lb)) {
                return;
            }
            listenerArns = listeners.getOrDefault(region, Map.of()).values().stream()
                    .filter(listener -> arn.equals(listener.getLoadBalancerArn()))
                    .map(Listener::getListenerArn).toList();
            lbToListeners.remove(arn);
        }
        for (String listenerArn : listenerArns) {
            deleteListener(region, listenerArn);
            deletedListeners.remove(listenerArn);
        }
        serveNodes(region, arn, lb.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId)
                .filter(Objects::nonNull).toList());
        // remove from TG index
        tgToLbs.values().forEach(lbSet -> lbSet.remove(arn));
        tags.remove(arn);
        loadBalancers.put(region, regionLbs);
        emulatorOriginsChanged(lb);
    }

    /**
     * Every network load balancer with security groups in a VPC, in every account. Floci sends its
     * health checks and forwarded connections from its own address, so a target's rule that admits one
     * of these groups admits that address. An application load balancer is not one: it reaches its
     * targets from its own VPC interfaces (ElbV2VpcNetworkManager).
     */
    @Override
    public List<SecurityGroupNftCompiler.EmulatorOrigin> emulatorOrigins() {
        if (config != null && config.services().elbv2().mock()) {
            // A mock ELBv2 sends no traffic, so it admits nothing.
            return List.of();
        }
        Collection<Map<String, LoadBalancer>> regions = loadBalancerStore != null
                ? loadBalancerStore.scanAllAccounts() : loadBalancers.values();
        List<SecurityGroupNftCompiler.EmulatorOrigin> origins = new ArrayList<>();
        for (Map<String, LoadBalancer> regionLbs : regions) {
            for (LoadBalancer lb : regionLbs.values()) {
                AwsArnUtils.Arn arn;
                try {
                    arn = AwsArnUtils.looksLikeArn(lb.getLoadBalancerArn())
                            ? AwsArnUtils.parse(lb.getLoadBalancerArn()) : null;
                } catch (IllegalArgumentException e) {
                    // One unreadable record must not hide every other load balancer's groups.
                    continue;
                }
                String accountId = arn != null ? arn.accountId() : null;
                String region = lb.getRegion() != null ? lb.getRegion() : arn != null ? arn.region() : null;
                List<String> groups = lb.getSecurityGroups();
                if (NETWORK.equals(lb.getType()) && accountId != null && region != null && lb.getVpcId() != null
                        && groups != null && !groups.isEmpty()) {
                    origins.add(new SecurityGroupNftCompiler.EmulatorOrigin(accountId, region,
                            lb.getVpcId(), groups.stream().filter(Objects::nonNull).collect(Collectors.toSet())));
                }
            }
        }
        return origins;
    }

    private void emulatorOriginsChanged(LoadBalancer lb) {
        if (NETWORK.equals(lb.getType()) && lb.getVpcId() != null && securityGroupFirewall != null && securityGroupFirewall.isResolvable()) {
            securityGroupFirewall.get().emulatorOriginsChanged();
        }
    }

    public Map<String, String> describeLoadBalancerAttributes(String region, String arn) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        return ElbV2DefaultAttributes.merge(ElbV2DefaultAttributes.forLoadBalancer(lb), lb.getAttributes());
    }

    public void modifyLoadBalancerAttributes(String region, String arn, Map<String, String> newAttrs) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        requireValidAttributeValue(newAttrs, ElbV2ForwardedHeaders.XFF_MODE_ATTRIBUTE, ElbV2ForwardedHeaders.XFF_MODES);
        ElbV2AttributeRules.requireForLoadBalancer(lb, newAttrs);
        requireDeliverableAccessLogs(region, lb, newAttrs);
        lb.getAttributes().putAll(newAttrs);
        persistRegion(loadBalancers, region);
    }

    /** Restores only attributes changed by a failed CloudFormation update; null means previously absent. */
    public void restoreLoadBalancerAttributes(String region, String arn, Map<String, String> previous) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        previous.forEach((key, value) -> {
            if (value == null) {
                lb.getAttributes().remove(key);
            } else {
                lb.getAttributes().put(key, value);
            }
        });
        persistRegion(loadBalancers, region);
    }

    /**
     * A change to a load balancer's access logs that leaves them on is refused when it names no bucket or a prefix in
     * the {@code AWSLogs} folder, or, with delivery on, unless Elastic Load Balancing could deliver them, which it
     * checks by writing its test file to the bucket; the attributes then stay as they were.
     */
    private void requireDeliverableAccessLogs(String region, LoadBalancer lb, Map<String, String> newAttrs) {
        Map<String, String> defaults = ElbV2DefaultAttributes.forLoadBalancer(lb);
        if (!defaults.containsKey(ElbV2AccessLogs.ENABLED_ATTRIBUTE)
                || newAttrs.keySet().stream().noneMatch(ElbV2AccessLogs.ATTRIBUTES::contains)) {
            return;
        }
        Map<String, String> after = ElbV2DefaultAttributes.merge(defaults, lb.getAttributes());
        after.putAll(newAttrs);
        ElbV2AccessLogs.requireValid(after);
        if (!config.services().elbv2().accessLogsEnabled()) {
            return;
        }
        String arn = lb.getLoadBalancerArn();
        ElbV2AccessLogs.logOf(AwsArnUtils.parse(arn).accountId(), region, arn, after)
                .ifPresent(accessLogs::requireDeliverable);
    }

    private static void requireValidAttributeValue(Map<String, String> attributes, String key, Set<String> allowed) {
        String value = attributes.get(key);
        if (value != null && !allowed.contains(value)) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Load balancer attribute '" + key + "' cannot have the value '" + value + "'", 400);
        }
    }

    public LoadBalancer getLoadBalancer(String region, String arn) {
        return loadBalancers.getOrDefault(region, Map.of()).get(arn);
    }

    /** The load balancer {@code arn} names, in the account it names, whichever account the calling thread acts as. */
    public Optional<LoadBalancer> findLoadBalancer(String arn) {
        return AwsArnUtils.isArn(arn)
                ? Optional.ofNullable(getLoadBalancerForListener(AwsArnUtils.parse(arn).region(), arn, arn))
                : Optional.empty();
    }

    /**
     * Whether the load balancer is a Network Load Balancer with nodes in its VPC, which serve its TLS listeners. It is
     * read in the account its ARN names, whichever account the calling thread acts as.
     */
    boolean hasNetworkNodes(String region, String arn) {
        LoadBalancer lb = getLoadBalancerForListener(region, arn, arn);
        return addresses != null && lb != null && "network".equals(lb.getType()) && addresses.inVpc(lb);
    }

    /**
     * The security groups of the load balancer that {@code arn} (a load balancer or listener ARN)
     * belongs to, in any account; empty when it has none or is unknown. Floci checks a protected
     * target's ingress against these before its NLB traffic dials it.
     */
    Set<String> originSecurityGroups(String arn) {
        if (arn == null || !AwsArnUtils.isArn(arn)) {
            return Set.of();
        }
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            return Set.of();
        }
        String resource = parsed.resource();
        if (resource.startsWith(ElbResourceType.LISTENER.prefix())) {
            String[] parts = resource.split("/");
            if (parts.length < 5) {
                return Set.of();
            }
            arn = arn.substring(0, arn.indexOf(resource)) + ElbResourceType.LOAD_BALANCER.prefix() + parts[1] + "/" + parts[2] + "/" + parts[3];
        }
        Map<String, LoadBalancer> regionLbs = loadBalancerStore == null ? loadBalancers.get(parsed.region())
                : loadBalancerStore.getForAccount(parsed.accountId(), parsed.region()).orElse(null);
        LoadBalancer lb = regionLbs == null ? null : regionLbs.get(arn);
        return lb == null || lb.getSecurityGroups() == null ? Set.of()
                : lb.getSecurityGroups().stream().filter(Objects::nonNull).collect(Collectors.toUnmodifiableSet());
    }

    Listener getListener(String region, String arn) {
        return listeners.getOrDefault(region, Map.of()).get(arn);
    }

    TargetGroup getTargetGroupForListener(String region, String listenerArn, String targetGroupArn) {
        return dataPlaneResource(targetGroups, targetGroupStore, region, listenerArn, targetGroupArn);
    }

    LoadBalancer getLoadBalancerForListener(String region, String listenerArn, String loadBalancerArn) {
        return dataPlaneResource(loadBalancers, loadBalancerStore, region, listenerArn, loadBalancerArn);
    }

    Listener getDataPlaneListener(String region, String listenerArn) {
        return dataPlaneResource(listeners, listenerStore, region, listenerArn, listenerArn);
    }

    private <V> V dataPlaneResource(Map<String, Map<String, V>> resources,
                                   AccountAwareStorageBackend<Map<String, V>> store,
                                   String region, String listenerArn, String resourceArn) {
        if (!AwsArnUtils.isArn(listenerArn) || !AwsArnUtils.isArn(resourceArn)) {
            return null;
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(listenerArn);
        AwsArnUtils.Arn resource = AwsArnUtils.parse(resourceArn);
        if (!"elasticloadbalancing".equals(owner.service()) || !owner.service().equals(resource.service())
                || !region.equals(owner.region()) || !region.equals(resource.region())
                || !owner.partition().equals(resource.partition())
                || !owner.partition().equals(AwsRegions.partitionFor(region))
                || owner.accountId().isBlank() || !owner.accountId().equals(resource.accountId())) {
            return null;
        }
        Map<String, V> regionResources = store == null ? resources.get(region)
                : store.getForAccount(owner.accountId(), region).orElse(null);
        return regionResources == null ? null : regionResources.get(resourceArn);
    }

    /**
     * Capacity reservation status for a load balancer, with the {@code zones} its capacity is spread over. All fields
     * are {@code null}, and there are no zones, when no capacity is reserved.
     */
    public record CapacityReservation(Integer decreaseRequestsRemaining,
                                      Integer minimumCapacityUnits,
                                      Instant lastModifiedTime, Set<String> zones) {

        CapacityReservation(Integer decreaseRequestsRemaining, Integer minimumCapacityUnits, Instant lastModifiedTime) {
            this(decreaseRequestsRemaining, minimumCapacityUnits, lastModifiedTime, Set.of());
        }

        /** The units of each zone: "Capacity is reserved at the regional level and is evenly distributed". */
        double unitsPerZone() {
            return minimumCapacityUnits == null || zones.isEmpty() ? 0 : (double) minimumCapacityUnits / zones.size();
        }
    }

    public CapacityReservation describeCapacityReservation(String region, String arn) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        ReservedCapacity reserved = lb.getReservedCapacity();
        return reserved == null ? new CapacityReservation(null, null, null)
                : new CapacityReservation(
                        ElbV2CapacityReservations.DECREASES_PER_DAY - reserved.decreasesOn(Instant.now()),
                        reserved.capacityUnits(), reserved.lastModified(), ElbV2CapacityReservations.zones(lb));
    }

    /** ModifyCapacityReservation: reserves {@code capacityUnits}, or with {@code reset} and none gives them up. */
    public CapacityReservation modifyCapacityReservation(String region, String arn, Integer capacityUnits,
                                                         boolean reset) {
        if (capacityUnits == null && !reset) {
            throw new AwsException("ValidationError",
                    "Either MinimumLoadBalancerCapacity or ResetCapacityReservation must be specified", 400);
        }
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            lb.setReservedCapacity(capacityUnits == null ? null : ElbV2CapacityReservations.reserve(lb, capacityUnits,
                    describeListeners(region, arn, null).stream().anyMatch(on -> "TLS".equals(on.getProtocol())),
                    Instant.now()));
            persistRegion(loadBalancers, region);
        }
        return describeCapacityReservation(region, arn);
    }

    /** Puts back the reservation a failed CloudFormation update changed, which is no request that lowers one. */
    public void restoreReservedCapacity(String region, String arn, ReservedCapacity previous) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            lb.setReservedCapacity(previous);
            persistRegion(loadBalancers, region);
        }
    }

    /** ModifyIpPools: the IPAM pool of the load balancer's public addresses; null takes away the one it has. */
    public void setIpv4IpamPool(String region, String arn, String ipamPoolId) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            if (ipamPoolId != null) {
                requireIpamPool(region, lb, ipamPoolId, tags.getOrDefault(arn, Map.of()));
            }
            lb.setIpv4IpamPoolId(ipamPoolId);
            persistRegion(loadBalancers, region);
        }
    }

    /** Puts back the pool a failed CloudFormation update changed, null for none, without looking it up. */
    public void restoreIpv4IpamPool(String region, String arn, String previous) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            lb.setIpv4IpamPoolId(previous);
            persistRegion(loadBalancers, region);
        }
    }

    public String ipv4IpamPool(String region, String arn) {
        return requireLoadBalancer(region, arn).getIpv4IpamPoolId();
    }

    /**
     * IPAM pools are for Application Load Balancers, and "IPAM IPv4 address pools are not supported with internal load
     * balancers or the dualstack-without-public-ipv4 IP address type".
     */
    private void requireIpamPool(String region, LoadBalancer lb, String ipamPoolId, Map<String, String> lbTags) {
        if (!"application".equals(lb.getType()) || !"internet-facing".equals(lb.getScheme())
                || WITHOUT_PUBLIC_IPV4.equals(lb.getIpAddressType())) {
            throw new AwsException("InvalidConfigurationRequest", "An IPAM pool can only be used by an internet-facing"
                    + " Application Load Balancer with public IPv4 addresses.", 400);
        }
        if (!IPAM_POOL_ID.matcher(ipamPoolId).matches()) {
            throw new AwsException("ValidationError", "'" + ipamPoolId + "' is not a valid IPAM pool ID", 400);
        }
        if (ipam != null) {
            ipam.requirePublicIpv4Pool(region, ipamPoolId, lbTags.entrySet().stream()
                    .map(tag -> new Tag(tag.getKey(), tag.getValue())).toList());
        }
    }

    public record ProvisionedCapacity(int minimumLBCapacityUnits, String status, int decreasesRemaining) {}

    /** Legacy capacity view for an application load balancer. */
    public ProvisionedCapacity describeProvisionedCapacity(String region, String arn) {
        return provisionedCapacity(requireLegacyCapacityLoadBalancer(region, arn));
    }

    /**
     * The legacy ModifyProvisionedCapacity: sets the minimum capacity units an application load balancer keeps, in the
     * same reservation ModifyCapacityReservation sets, so DescribeProvisionedCapacity and DescribeCapacityReservation
     * both report it. Deliberately not the public limits of ModifyCapacityReservation (100 to 15,000 LCUs, two decreases
     * a day): this internal action takes any non-negative minimum, which callers that prewarm a replacement load
     * balancer from its predecessor's traffic set as low as 1, and four decreases a day, as DescribeProvisionedCapacity
     * reports. 0 gives the reservation up.
     */
    public ProvisionedCapacity modifyProvisionedCapacity(String region, String arn, int minimumLBCapacityUnits) {
        LoadBalancer lb = requireLegacyCapacityLoadBalancer(region, arn);
        if (minimumLBCapacityUnits < 0) {
            throw new AwsException("ValidationError", "MinimumLBCapacityUnits must not be negative.", 400);
        }
        synchronized (lb) {
            Instant now = Instant.now();
            ReservedCapacity reserved = lb.getReservedCapacity();
            boolean lowers = reserved != null && minimumLBCapacityUnits < reserved.capacityUnits();
            if (lowers && reserved.decreasesOn(now) >= LEGACY_DECREASES_PER_DAY) {
                throw new AwsException("MinimumLBCapacityUnitsDecreaseThrottling",
                        "The minimum capacity units of this load balancer were lowered too often today.", 400);
            }
            // shortcut: giving the reservation up (0) also forgets today's decreases; upgrade when a test needs them kept.
            lb.setReservedCapacity(minimumLBCapacityUnits == 0 ? null : reserved == null
                    ? new ReservedCapacity(minimumLBCapacityUnits, now, 0, null)
                    : reserved.changedTo(minimumLBCapacityUnits, now));
            persistRegion(loadBalancers, region);
            return provisionedCapacity(lb);
        }
    }

    private static ProvisionedCapacity provisionedCapacity(LoadBalancer lb) {
        ReservedCapacity reserved = lb.getReservedCapacity();
        return reserved == null ? new ProvisionedCapacity(0, "disabled", LEGACY_DECREASES_PER_DAY)
                : new ProvisionedCapacity(reserved.capacityUnits(), "provisioned",
                        LEGACY_DECREASES_PER_DAY - reserved.decreasesOn(Instant.now()));
    }

    private LoadBalancer requireLegacyCapacityLoadBalancer(String region, String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationError", "A valid LoadBalancerArn must be specified.", 400);
        }
        if (!"elasticloadbalancing".equals(parsed.service())
                || !parsed.accountId().matches("[0-9]{12}")
                || !parsed.resource().matches(ElbResourceType.APPLICATION_LOAD_BALANCER.resource("[A-Za-z0-9-]{1,32}/[0-9a-f]{16}"))
                || !region.equals(parsed.region())
                // Match createLoadBalancer's ARN derivation, including persisted custom-region ARNs.
                || !AwsRegions.partitionFor(region).equals(parsed.partition())) {
            throw new AwsException("ValidationError",
                    "LoadBalancerArn must identify an application load balancer in the request region.", 400);
        }
        if (!regionResolver.getAccountId().equals(parsed.accountId())) {
            throw ElbV2NotFound.loadBalancer(arn);
        }
        LoadBalancer lb = requireLoadBalancer(region, arn);
        if (!"application".equals(lb.getType())) {
            throw new AwsException("ValidationError", "LoadBalancerArn must identify an application load balancer.", 400);
        }
        return lb;
    }

    /**
     * The SetSecurityGroups action. AWS refuses it with no group, and on a Network Load Balancer created without one,
     * which in Floci is one that has none, as no request takes the last one away.
     */
    public void setSecurityGroups(String region, String arn, List<String> sgIds) {
        setSecurityGroups(region, arn, sgIds, false);
    }

    /** Puts a load balancer back on the security groups CloudFormation saved, none if it had none. */
    public void restoreSecurityGroups(String region, String arn, List<String> sgIds) {
        setSecurityGroups(region, arn, sgIds, true);
    }

    /**
     * SetSecurityGroups with its {@code EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic}, on or off, which only a
     * Network Load Balancer has; null leaves it as it is.
     */
    public void setSecurityGroups(String region, String arn, List<String> sgIds, String enforceOnPrivateLink) {
        if (enforceOnPrivateLink != null && !PRIVATE_LINK_RULES_VALUES.contains(enforceOnPrivateLink)) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(enforceOnPrivateLink,
                    "enforceSecurityGroupInboundRulesOnPrivateLinkTraffic", PRIVATE_LINK_RULES_VALUES));
        }
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            setSecurityGroups(region, arn, sgIds, false);
            if (enforceOnPrivateLink != null && "network".equals(lb.getType())) {
                restoreInboundRulesOnPrivateLink(region, arn, enforceOnPrivateLink);
            }
        }
    }

    /**
     * Whether the security groups of a Network Load Balancer apply to what comes through AWS PrivateLink: "Applies only
     * if the load balancer has an associated security group. The default is on." Null where it does not apply.
     */
    public static String inboundRulesOnPrivateLink(LoadBalancer lb) {
        if (!"network".equals(lb.getType()) || lb.getSecurityGroups() == null || lb.getSecurityGroups().isEmpty()) {
            return null;
        }
        String value = lb.getEnforceSecurityGroupInboundRulesOnPrivateLinkTraffic();
        return value == null ? "on" : value;
    }

    public String inboundRulesOnPrivateLink(String region, String arn) {
        return inboundRulesOnPrivateLink(requireLoadBalancer(region, arn));
    }

    /** Puts back what a failed CloudFormation update changed; null means no request had set it. */
    public void restoreInboundRulesOnPrivateLink(String region, String arn, String previous) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            lb.setEnforceSecurityGroupInboundRulesOnPrivateLinkTraffic(previous);
            persistRegion(loadBalancers, region);
        }
    }

    private void setSecurityGroups(String region, String arn, List<String> sgIds, boolean restoreSnapshot) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            List<String> previous = lb.getSecurityGroups();
            if (!restoreSnapshot) {
                if (sgIds.isEmpty()) {
                    throw new AwsException("ValidationError", "A security group must be specified", 400);
                }
                if ("network".equals(lb.getType()) && (previous == null || previous.isEmpty())) {
                    throw new AwsException("InvalidConfigurationRequest", "You cannot set security groups on a Network"
                            + " Load Balancer which was created without any security groups.", 400);
                }
            }
            // With EC2's references held, no group is deleted between the check and its use, as for the subnets.
            updateBackendNetwork(region, lb, () -> ec2Service.runWithSubnetReferencesHeld(region, () -> {
                if (!restoreSnapshot) {
                    requireSecurityGroups(region, lb.getVpcId(), sgIds);
                }
                lb.setSecurityGroups(new ArrayList<>(sgIds));
            }), () -> lb.setSecurityGroups(previous));
        }
        emulatorOriginsChanged(lb);
    }

    private void updateBackendNetwork(String region, LoadBalancer lb, Runnable change, Runnable rollback) {
        if (loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) != lb) {
            throw new AwsException("LoadBalancerNotFound", "The load balancer was deleted.", 400);
        }
        change.run();
        try {
            if (vpcNetworks != null) {
                vpcNetworks.reconcile(lb, () -> persistRegion(loadBalancers, region));
            }
            persistRegion(loadBalancers, region);
        } catch (RuntimeException failure) {
            rollback.run();
            try {
                if (vpcNetworks != null) {
                    vpcNetworks.reconcile(lb, () -> persistRegion(loadBalancers, region));
                }
                persistRegion(loadBalancers, region);
            } catch (RuntimeException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
                retainFailedBackend(lb, region, failure);
            }
            throw failure;
        }
    }

    /**
     * The SetSubnets action, for the Query handler. A request with neither {@code Subnets} nor
     * {@code SubnetMappings} is refused and the balancer stays on its subnets, with the error
     * CreateLoadBalancer gives a balancer of its type with neither; AWS gives a Network Load Balancer
     * that error for SetSubnets too. The balancer is looked up first, as the message depends on its
     * type. Only an empty list is refused here; a request that names subnets is checked by
     * {@link #setSubnets}.
     */
    void setSubnetsFromRequest(String region, String arn, List<String> subnets) {
        setSubnetsFromRequest(region, arn, subnets, Map.of(), IpSettings.UNCHANGED);
    }

    /**
     * With the addresses its {@code SubnetMappings} give the subnets and the IP settings the request can carry, which
     * change together with the subnets or not at all. Returns the load balancer it changed, which another request may
     * have deleted by then.
     */
    LoadBalancer setSubnetsFromRequest(String region, String arn, List<String> subnets,
                                       Map<String, SubnetAddresses> addresses, IpSettings settings) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        if (subnets.isEmpty()) {
            requireSubnets(region, lb.getType(), subnets);
        }
        return setSubnets(region, arn, subnets, addresses, settings, false);
    }

    /** What a request says of a load balancer's IP addresses, null for each setting it leaves as it is. */
    record IpSettings(String ipAddressType, String enablePrefixForIpv6SourceNat) {

        static final IpSettings UNCHANGED = new IpSettings(null, null);

        private static IpSettings of(LoadBalancer lb) {
            return new IpSettings(lb.getIpAddressType(), lb.getEnablePrefixForIpv6SourceNat());
        }

        /** The type the load balancer has with these settings. */
        private String ipAddressTypeOf(LoadBalancer lb) {
            return ipAddressType != null ? ipAddressType : lb.getIpAddressType();
        }

        /** Refuses what the load balancer cannot have, before any of it changes. */
        private void requireSupported(LoadBalancer lb) {
            requireIpAddressType(lb, ipAddressType);
            requirePrefixForIpv6SourceNat(enablePrefixForIpv6SourceNat, ipAddressTypeOf(lb));
            if (WITHOUT_PUBLIC_IPV4.equals(ipAddressType) && lb.getIpv4IpamPoolId() != null) {
                throw new AwsException("InvalidConfigurationRequest", "A load balancer with an IPAM pool needs public"
                        + " IPv4 addresses. Remove the pool first.", 400);
            }
        }

        private void applyTo(LoadBalancer lb) {
            if (ipAddressType != null) {
                lb.setIpAddressType(ipAddressType);
            }
            if (enablePrefixForIpv6SourceNat != null) {
                lb.setEnablePrefixForIpv6SourceNat(enablePrefixForIpv6SourceNat);
            }
        }

        private void restoreTo(LoadBalancer lb) {
            lb.setIpAddressType(ipAddressType);
            lb.setEnablePrefixForIpv6SourceNat(enablePrefixForIpv6SourceNat);
        }
    }

    /**
     * Under EC2's subnet lock for the same reason as {@link #createLoadBalancer}. Unlike the SetSubnets
     * action, this takes an empty list: CloudFormation moves balancers through it, and its rollback
     * moves a balancer an earlier Floci version saved without subnets back onto none.
     */
    public void setSubnets(String region, String arn, List<String> subnets) {
        setSubnets(region, arn, subnets, Map.of(), IpSettings.UNCHANGED, false);
    }

    /**
     * With the {@code addresses} that {@code SubnetMappings} give the subnets, by subnet, and the IP address type that
     * changes with them, null to leave it.
     */
    public void setSubnets(String region, String arn, List<String> subnets, Map<String, SubnetAddresses> addresses,
                           String ipAddressType) {
        setSubnets(region, arn, subnets, addresses, new IpSettings(ipAddressType, null), false);
    }

    /**
     * Restores CloudFormation's saved subnet snapshot, including legacy duplicate-zone assignments, with just the
     * {@code addresses} the subnets had.
     */
    public void restoreSubnetSnapshot(String region, String arn, List<String> subnets,
                                      Map<String, SubnetAddresses> addresses) {
        setSubnets(region, arn, subnets, addresses, IpSettings.UNCHANGED, true);
    }

    /** The addresses that {@code SubnetMappings} gave the load balancer, by subnet. */
    public static Map<String, SubnetAddresses> subnetAddresses(LoadBalancer balancer) {
        return ElbV2MappedAddresses.of(balancer.getAvailabilityZones());
    }

    /**
     * A subnet that the load balancer keeps and that is named without addresses keeps those it has. AWS documents no
     * way to take them, and a static address is not given up unasked. A snapshot is restored as it is.
     */
    private LoadBalancer setSubnets(String region, String arn, List<String> subnets,
                                    Map<String, SubnetAddresses> addresses, IpSettings settings,
                                    boolean restoreSnapshot) {
        LoadBalancer balancer = requireLoadBalancer(region, arn);
        Set<String> subnetsLeft;
        synchronized (balancer) {
            List<AvailabilityZone> previous = List.copyOf(balancer.getAvailabilityZones());
            String previousVpc = balancer.getVpcId();
            IpSettings previousSettings = IpSettings.of(balancer);
            settings.requireSupported(balancer);
            subnetsLeft = setSubnetsWithBalancerHeld(region, arn, subnets, addresses, settings,
                    restoreSnapshot);
            try {
                if (vpcNetworks != null) {
                    vpcNetworks.reconcile(balancer, () -> persistRegion(loadBalancers, region));
                }
            } catch (RuntimeException failure) {
                balancer.setVpcId(previousVpc);
                previousSettings.restoreTo(balancer);
                try {
                    putZonesBack(region, balancer, previous);
                    persistRegion(loadBalancers, region);
                    vpcNetworks.reconcile(balancer, () -> persistRegion(loadBalancers, region));
                } catch (RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    retainFailedBackend(balancer, region, failure);
                }
                throw failure;
            }
        }
        serveNodes(region, arn, subnetsLeft);
        return balancer;
    }

    /** Another resource may have been given an address that the load balancer left: it does not lose it again. */
    private void putZonesBack(String region, LoadBalancer balancer, List<AvailabilityZone> previous) {
        Set<String> served = vpcNetworks.subnetsServed(balancer, previous);
        ec2Service.runWithAddressesHeld(() -> {
            ElbV2MappedAddresses.dropTaken(ec2Service, balancer, previous, served,
                    loadBalancers.getOrDefault(region, Map.of()).values());
            balancer.setAvailabilityZones(new ArrayList<>(previous));
        });
    }

    private void retainFailedBackend(LoadBalancer balancer, String region, RuntimeException failure) {
        balancer.setState("failed");
        try {
            persistRegion(loadBalancers, region);
        } catch (RuntimeException persistenceFailure) {
            failure.addSuppressed(persistenceFailure);
        }
    }

    private Set<String> setSubnetsWithBalancerHeld(String region, String arn, List<String> subnets,
                                                  Map<String, SubnetAddresses> addresses, IpSettings settings,
                                                  boolean restoreSnapshot) {
        Set<String> subnetsLeft = new HashSet<>();
        ec2Service.runWithSubnetReferencesHeld(region, () -> {
            LoadBalancer lb = requireLoadBalancer(region, arn);
            // Counted as on create, before any subnet is looked up; an empty list is taken, as above.
            if (subnets != null && !subnets.isEmpty()) {
                requireSubnets(region, lb.getType(), subnets);
            }
            String vpcId = resolveSubnetVpcId(region, lb.getType(), subnets, restoreSnapshot);
            if (vpcId != null && lb.getVpcId() != null && !lb.getVpcId().equals(vpcId)) {
                throw new AwsException("InvalidConfigurationRequest",
                        "All subnets must belong to the load balancer VPC.", 400);
            }
            List<AvailabilityZone> before = lb.getAvailabilityZones();
            List<AvailabilityZone> after = resolveAvailabilityZones(region, subnets);
            // A node in a subnet the load balancer keeps stays at its address.
            for (AvailabilityZone zone : after) {
                before.stream().filter(kept -> Objects.equals(kept.getSubnetId(), zone.getSubnetId())).findFirst()
                        .ifPresent(kept -> zone.setNodeAddress(kept.getNodeAddress()));
            }
            Map<String, SubnetAddresses> wanted = new HashMap<>(addresses);
            if (!restoreSnapshot) {
                requireIpv6Blocks(region, lb, settings.ipAddressTypeOf(lb), after);
                ElbV2MappedAddresses.requireSupported(lb, settings.ipAddressTypeOf(lb), addresses.values());
                requireNoPrivateAddressInSharedSubnet(region, addresses);
                ElbV2MappedAddresses.of(before).forEach(wanted::putIfAbsent);
                wanted.keySet().retainAll(after.stream().map(AvailabilityZone::getSubnetId).toList());
            }
            giveAddresses(region, lb, after, wanted, () -> {
                if (vpcId != null) {
                    lb.setVpcId(vpcId);
                }
                settings.applyTo(lb);
                persistRegion(loadBalancers, region);
            });
            subnetsLeft.addAll(ElbV2LoadBalancerAddresses.subnetsLeft(before, after));
            emulatorOriginsChanged(lb);
        });
        return subnetsLeft;
    }

    public void setIpAddressType(String region, String arn, String ipAddressType) {
        setIpAddressType(region, arn, ipAddressType, null);
    }

    /**
     * SetIpAddressType with the {@code EnablePrefixForIpv6SourceNat} setting it can carry; null leaves
     * the setting as it is. Both are checked together before either changes, so a request that names
     * on for a type other than dualstack changes nothing.
     */
    public void setIpAddressType(String region, String arn, String ipAddressType,
                                 String enablePrefixForIpv6SourceNat) {
        setIpSettings(region, arn, new IpSettings(ipAddressType, enablePrefixForIpv6SourceNat), false);
    }

    /** Puts back the type from before a failed CloudFormation update, also on subnets that could not be given it now. */
    public void restoreIpAddressType(String region, String arn, String previous) {
        setIpSettings(region, arn, new IpSettings(previous, null), true);
    }

    private void setIpSettings(String region, String arn, IpSettings settings, boolean restoreSnapshot) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            settings.requireSupported(lb);
            if (!restoreSnapshot) {
                requireIpv6Blocks(region, lb, settings.ipAddressTypeOf(lb), lb.getAvailabilityZones());
            }
            IpSettings previous = IpSettings.of(lb);
            updateBackendNetwork(region, lb, () -> settings.applyTo(lb), () -> previous.restoreTo(lb));
        }
    }

    /** The setting a request stored, or null while none did. */
    public String enablePrefixForIpv6SourceNat(String region, String arn) {
        return requireLoadBalancer(region, arn).getEnablePrefixForIpv6SourceNat();
    }

    /**
     * Sets whether an IPv6 prefix from each subnet is used for source NAT. On is refused unless the load
     * balancer's IP address type is dualstack, and a value other than on or off is refused as a
     * validation error; the setting stays as it was in both cases.
     */
    public void setEnablePrefixForIpv6SourceNat(String region, String arn, String value) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            requirePrefixForIpv6SourceNat(value, lb.getIpAddressType());
            lb.setEnablePrefixForIpv6SourceNat(value);
            persistRegion(loadBalancers, region);
        }
    }

    /** Restores the setting a failed CloudFormation update changed; null means no request had set it. */
    public void restoreEnablePrefixForIpv6SourceNat(String region, String arn, String previous) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        synchronized (lb) {
            lb.setEnablePrefixForIpv6SourceNat(previous);
            persistRegion(loadBalancers, region);
        }
    }

    private static String prefixForIpv6SourceNat(LoadBalancer lb) {
        return lb.getEnablePrefixForIpv6SourceNat() == null ? "off" : lb.getEnablePrefixForIpv6SourceNat();
    }

    /**
     * AWS's answer for a type that only an Application Load Balancer can have is
     * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_set_ip_address_type_unsupported_for_load_balancer_type_rejected.py">
     * recorded</a>.
     */
    private static void requireIpAddressType(LoadBalancer lb, String value) {
        if (value != null && !IP_ADDRESS_TYPES.contains(value)) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(
                    value, "ipAddressType", IP_ADDRESS_TYPES));
        }
        if (WITHOUT_PUBLIC_IPV4.equals(value) && !"application".equals(lb.getType())) {
            throw new AwsException("InvalidConfigurationRequest", "The specified IP address type is not supported on"
                    + " load balancers with type '" + lb.getType() + "'.", 400);
        }
    }

    /**
     * Refuses a type with IPv6 for a load balancer in {@code zones} whose subnets have no IPv6 block. AWS's answer to
     * SetIpAddressType is
     * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_set_ip_address_type_dualstack_without_ipv6_rejected.py">
     * recorded</a>; CreateLoadBalancer and SetSubnets give the same one here, as the
     * <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-ip-address-type.html">
     * guide</a> asks for the blocks whenever the type is set. A load balancer that has such a type keeps it on the
     * subnets it is in: an earlier version may have given it to them unasked.
     */
    private void requireIpv6Blocks(String region, LoadBalancer lb, String ipAddressType, List<AvailabilityZone> zones) {
        if (!hasIpv6(ipAddressType)) {
            return;
        }
        Set<String> kept = !hasIpv6(lb.getIpAddressType()) ? Set.of() : lb.getAvailabilityZones().stream()
                .map(AvailabilityZone::getSubnetId).collect(Collectors.toSet());
        List<String> asked = zones.stream().map(AvailabilityZone::getSubnetId).filter(id -> !kept.contains(id)).toList();
        if (!asked.isEmpty() && resolveSubnetsById(region, asked).values().stream().anyMatch(subnet ->
                subnet.getIpv6CidrBlockAssociationSet().stream()
                        .noneMatch(block -> "associated".equalsIgnoreCase(block.getIpv6CidrBlockState())))) {
            throw new AwsException("ValidationError",
                    "You must specify subnets with an associated IPv6 CIDR block.", 400);
        }
        Set<String> shared = sharedSubnetIds(region, asked);
        if (!shared.isEmpty()) {
            throw new AwsException("InvalidConfigurationRequest", "The subnet '" + shared.iterator().next()
                    + "' is shared by another account and gives a load balancer no IPv6 address.", 400);
        }
    }

    /** The ids among {@code subnetIds} of the subnets that another account shares with the caller. */
    private Set<String> sharedSubnetIds(String region, Collection<String> subnetIds) {
        if (subnetIds.isEmpty()) {
            return Set.of();
        }
        String caller = regionResolver.getAccountId();
        return resolveSubnetsById(region, List.copyOf(subnetIds)).values().stream()
                .filter(subnet -> subnet.getOwnerId() != null && !caller.equals(subnet.getOwnerId()))
                .map(Subnet::getSubnetId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Refuses a private address that a request names for a node in a subnet another account shares with the caller. Its
     * owner holds the subnet's addresses, and EC2 gives one to a load balancer of another account only as the address
     * of a network interface it makes, which a request cannot ask for by address.
     */
    private void requireNoPrivateAddressInSharedSubnet(String region, Map<String, SubnetAddresses> requested) {
        List<String> named = requested.entrySet().stream()
                .filter(entry -> entry.getValue().privateIpv4Address() != null
                        || entry.getValue().ipv6Address() != null)
                .map(Map.Entry::getKey).toList();
        Set<String> shared = sharedSubnetIds(region, named);
        if (!shared.isEmpty()) {
            throw new AwsException("InvalidConfigurationRequest", "The subnet '" + shared.iterator().next()
                    + "' is shared by another account and takes no private address for a load balancer.", 400);
        }
    }

    private static boolean hasIpv6(String ipAddressType) {
        return ipAddressType != null && !"ipv4".equals(ipAddressType);
    }

    private static void requirePrefixForIpv6SourceNat(String value, String ipAddressType) {
        if (value == null) {
            return;
        }
        if (!PREFIX_FOR_IPV6_SOURCE_NAT_VALUES.contains(value)) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(
                    value, "enablePrefixForIpv6SourceNat", PREFIX_FOR_IPV6_SOURCE_NAT_VALUES));
        }
        if ("on".equals(value) && !"dualstack".equals(ipAddressType)) {
            throw new AwsException("InvalidConfigurationRequest",
                    "The IP address type must be dualstack to use an IPv6 prefix for source NAT.", 400);
        }
    }

    // ── Target Groups ─────────────────────────────────────────────────────────

    public TargetGroup createTargetGroup(String region, String name, String protocol, String protocolVersion,
                                          Integer port, String vpcId, String targetType,
                                          String healthCheckProtocol, String healthCheckPort,
                                          Boolean healthCheckEnabled, String healthCheckPath,
                                          Integer healthCheckInterval, Integer healthCheckTimeout,
                                          Integer healthyThreshold, Integer unhealthyThreshold,
                                          String matcher, String ipAddressType,
                                          Map<String, String> initialTags) {
        return createTargetGroup(region, name, protocol, protocolVersion, port, vpcId, targetType,
                healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath, healthCheckInterval,
                healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, null, ipAddressType, initialTags);
    }

    public TargetGroup createTargetGroup(String region, String name, String protocol, String protocolVersion,
                                          Integer port, String vpcId, String targetType,
                                          String healthCheckProtocol, String healthCheckPort,
                                          Boolean healthCheckEnabled, String healthCheckPath,
                                          Integer healthCheckInterval, Integer healthCheckTimeout,
                                          Integer healthyThreshold, Integer unhealthyThreshold,
                                          String matcher, String grpcMatcher, String ipAddressType,
                                          Map<String, String> initialTags) {
        return createTargetGroup(region, name, protocol, protocolVersion, port, vpcId, targetType,
                healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath, healthCheckInterval,
                healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, grpcMatcher, ipAddressType,
                initialTags, null);
    }

    /** CreateTargetGroup with the {@code TargetControlPort} it can carry; null stores none. */
    public TargetGroup createTargetGroup(String region, String name, String protocol, String protocolVersion,
                                          Integer port, String vpcId, String targetType,
                                          String healthCheckProtocol, String healthCheckPort,
                                          Boolean healthCheckEnabled, String healthCheckPath,
                                          Integer healthCheckInterval, Integer healthCheckTimeout,
                                          Integer healthyThreshold, Integer unhealthyThreshold,
                                          String matcher, String grpcMatcher, String ipAddressType,
                                          Map<String, String> initialTags, Integer targetControlPort) {
        return createTargetGroup(false, region, name, protocol, protocolVersion, port, vpcId, targetType,
                healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath, healthCheckInterval,
                healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, grpcMatcher, ipAddressType,
                initialTags, targetControlPort);
    }

    /**
     * CreateTargetGroup as a client sends it. The call is idempotent: "If you attempt to create multiple target groups
     * with the same settings, each call succeeds" (CreateTargetGroup), and each gets the first one's target group. A
     * group whose settings differ is refused with DuplicateTargetGroupName. The tags are no such setting: a repeated
     * request without them succeeds too, and leaves the group's own.
     */
    public TargetGroup createTargetGroupRequest(String region, String name, String protocol, String protocolVersion,
                                          Integer port, String vpcId, String targetType,
                                          String healthCheckProtocol, String healthCheckPort,
                                          Boolean healthCheckEnabled, String healthCheckPath,
                                          Integer healthCheckInterval, Integer healthCheckTimeout,
                                          Integer healthyThreshold, Integer unhealthyThreshold,
                                          String matcher, String grpcMatcher, String ipAddressType,
                                          Map<String, String> initialTags, Integer targetControlPort) {
        return createTargetGroup(true, region, name, protocol, protocolVersion, port, vpcId, targetType,
                healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath, healthCheckInterval,
                healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, grpcMatcher, ipAddressType,
                initialTags, targetControlPort);
    }

    private TargetGroup createTargetGroup(boolean returnMatching, String region, String name, String protocol,
                                          String protocolVersion, Integer port, String vpcId, String targetType,
                                          String healthCheckProtocol, String healthCheckPort,
                                          Boolean healthCheckEnabled, String healthCheckPath,
                                          Integer healthCheckInterval, Integer healthCheckTimeout,
                                          Integer healthyThreshold, Integer unhealthyThreshold,
                                          String matcher, String grpcMatcher, String ipAddressType,
                                          Map<String, String> initialTags, Integer targetControlPort) {
        validateHealthCheckTimeout(healthCheckTimeout);
        validateHealthCheckInterval(healthCheckInterval);
        validatePort(port, "port");
        validatePort(targetControlPort, "targetControlPort");
        validateName(name, "target group");
        validateHealthCheckPort(healthCheckPort);
        ElbV2TargetGroupRules.requireHealthCheckPath(healthCheckPath);
        String groupProtocol = protocol != null ? protocol : "HTTP";
        String groupTargetType = targetType != null ? targetType : "instance";
        if (!TARGET_TYPES.contains(groupTargetType)) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(groupTargetType, "targetType",
                    TARGET_TYPES));
        }
        ElbV2TargetGroupRules.requireNetwork(groupTargetType, protocol, port, vpcId);
        String version = protocolVersion == null || protocolVersion.isEmpty() ? null : protocolVersion;
        ElbV2TargetGroupRules.requireProtocol(groupProtocol, version, groupTargetType);
        validateHealthCheckProtocol(healthCheckProtocol, groupProtocol, groupTargetType);
        String checkProtocol = healthCheckProtocol != null ? healthCheckProtocol
                : defaultHealthCheckProtocol(groupProtocol, groupTargetType);
        validateLayer7Members(checkProtocol, healthCheckPath, matcher != null ? matcher : grpcMatcher);
        validateHealthCheckEnabled(groupTargetType, healthCheckEnabled);

        String id = randomHex16();
        String arn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(),
                ElbResourceType.TARGET_GROUP.resource(name + "/" + id)).toString();

        TargetGroup tg = new TargetGroup();
        tg.setTargetGroupArn(arn);
        tg.setTargetGroupName(name);
        tg.setProtocol(groupProtocol);
        tg.setProtocolVersion(version != null ? version : "HTTP1");
        tg.setPort(port);
        tg.setVpcId(vpcId);
        tg.setTargetType(groupTargetType);
        tg.setIpAddressType(ipAddressType != null ? ipAddressType : "ipv4");
        tg.setTargetControlPort(targetControlPort);
        tg.setRegion(region);

        TargetGroup defaults = defaultHealthCheck(groupProtocol, version, groupTargetType, checkProtocol);
        tg.setHealthCheckEnabled(healthCheckEnabled != null ? healthCheckEnabled : defaults.getHealthCheckEnabled());
        tg.setHealthCheckProtocol(checkProtocol);
        tg.setHealthCheckPort(healthCheckPort != null ? healthCheckPort : defaults.getHealthCheckPort());
        tg.setHealthCheckPath(healthCheckPath != null ? healthCheckPath : defaults.getHealthCheckPath());
        tg.setHealthCheckIntervalSeconds(
                healthCheckInterval != null ? healthCheckInterval : defaults.getHealthCheckIntervalSeconds());
        tg.setHealthCheckTimeoutSeconds(
                healthCheckTimeout != null ? healthCheckTimeout : defaults.getHealthCheckTimeoutSeconds());
        tg.setHealthyThresholdCount(healthyThreshold != null ? healthyThreshold : defaults.getHealthyThresholdCount());
        tg.setUnhealthyThresholdCount(
                unhealthyThreshold != null ? unhealthyThreshold : defaults.getUnhealthyThresholdCount());
        tg.setMatcher(matcher != null ? matcher : defaults.getMatcher());
        if (ElbV2ProtocolVersions.servesGrpc(tg)) {
            tg.setGrpcMatcher(grpcMatcher);
        }

        synchronized (targetGroupNames) {
            Map<String, TargetGroup> regionTgs = targetGroups.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
            TargetGroup existing = regionTgs.values().stream()
                    .filter(group -> group.getTargetGroupName().equals(name)).findFirst().orElse(null);
            if (existing != null) {
                // An earlier version gave an HTTPS group an HTTP check by default. The same request still finds it.
                boolean sameCheck = checkProtocol.equals(existing.getHealthCheckProtocol())
                        || healthCheckProtocol == null && "HTTPS".equals(groupProtocol)
                                && "HTTP".equals(existing.getHealthCheckProtocol());
                // It gave a gRPC group the path of an HTTP check, too.
                if (healthCheckPath == null && ElbV2ProtocolVersions.servesGrpc(tg)
                        && "/".equals(existing.getHealthCheckPath())) {
                    tg.setHealthCheckPath("/");
                }
                if (returnMatching && sameCheck && createSettings(existing).equals(createSettings(tg))) {
                    return existing;
                }
                throw new AwsException("DuplicateTargetGroupName",
                        "A target group with the same name '" + name + "' exists, but with different settings", 400);
            }
            regionTgs.put(arn, tg);
            targetGroups.put(region, regionTgs);
            tgToLbs.put(arn, ConcurrentHashMap.newKeySet());
            if (!initialTags.isEmpty()) {
                tags.put(arn, new LinkedHashMap<>(initialTags));
            }
        }
        healthChecker.startMonitoring(tg);
        return tg;
    }

    /** The settings a repeated CreateTargetGroup has to name again, but for the health check's protocol. */
    private static List<Object> createSettings(TargetGroup tg) {
        return Arrays.asList(tg.getProtocol(), tg.getProtocolVersion(), tg.getPort(), tg.getVpcId(), tg.getTargetType(),
                tg.getIpAddressType(), tg.getTargetControlPort(), tg.getHealthCheckEnabled(),
                tg.getHealthCheckPort(), tg.getHealthCheckPath(), tg.getHealthCheckIntervalSeconds(),
                tg.getHealthCheckTimeoutSeconds(), tg.getHealthyThresholdCount(), tg.getUnhealthyThresholdCount(),
                tg.getMatcher(), tg.getGrpcMatcher());
    }

    public List<TargetGroup> describeTargetGroups(String region, String lbArn, List<String> tgArns,
                                                    List<String> names) {
        Map<String, TargetGroup> regionTgs = targetGroups.getOrDefault(region, Map.of());
        List<TargetGroup> result = new ArrayList<>(regionTgs.values());

        if (lbArn != null && !lbArn.isEmpty()) {
            requireLoadBalancer(region, lbArn);
            result = result.stream()
                    .filter(tg -> tgToLbs.getOrDefault(tg.getTargetGroupArn(), Set.of()).contains(lbArn))
                    .collect(Collectors.toList());
        }
        if (tgArns != null && !tgArns.isEmpty()) {
            Set<String> arnSet = new HashSet<>(tgArns);
            result = result.stream().filter(tg -> arnSet.contains(tg.getTargetGroupArn())).collect(Collectors.toList());
            if (result.size() != arnSet.size()) {
                throw ElbV2NotFound.targetGroups();
            }
        }
        if (names != null && !names.isEmpty()) {
            Set<String> nameSet = new HashSet<>(names);
            result = result.stream().filter(tg -> nameSet.contains(tg.getTargetGroupName())).collect(Collectors.toList());
            if (result.size() != nameSet.size()) {
                throw ElbV2NotFound.targetGroups();
            }
        }
        return result;
    }

    public void deleteTargetGroup(String region, String arn) {
        TargetGroup tg;
        synchronized (tgToLbs) {
            tg = targetGroups.getOrDefault(region, Map.of()).get(arn);
            if (tg == null) {
                return;
            }
            Set<String> lbRefs = tgToLbs.getOrDefault(arn, Set.of());
            if (!lbRefs.isEmpty()) {
                throw new AwsException("ResourceInUse", "Target group '" + arn
                        + "' is currently in use by a listener or a rule", 400);
            }
            targetGroups.getOrDefault(region, Map.of()).remove(arn);
            persistRegion(targetGroups, region);
            tgToLbs.remove(arn);
        }
        healthChecker.stopMonitoring(arn);
        tags.remove(arn);
        // Deleting the group ends the drains of its targets and refuses new requests; connections close only when the
        // group terminates them.
        List<ElbV2TargetDrains.Connection> cut = new ArrayList<>();
        synchronized (tg) {
            List<TargetDescription> registered = new ArrayList<>(tg.getTargets());
            List<DrainingTarget> drainingTargets = new ArrayList<>(tg.getDrainingTargets());
            tg.setTargets(new ArrayList<>());
            tg.setDrainingTargets(new ArrayList<>());
            for (TargetDescription target : registered) {
                cut.addAll(connectionsToClose(arn, target, tg));
            }
            drainingTargets.forEach(target -> cut.addAll(connectionsToClose(arn, target.getTarget(), tg)));
        }
        cut.forEach(ElbV2TargetDrains.Connection::close);
    }

    public void modifyTargetGroup(String region, String arn, String healthCheckProtocol,
                                   String healthCheckPort, Boolean healthCheckEnabled,
                                   String healthCheckPath, Integer healthCheckInterval,
                                   Integer healthCheckTimeout, Integer healthyThreshold,
                                   Integer unhealthyThreshold, String matcher) {
        modifyTargetGroup(region, arn, healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath,
                healthCheckInterval, healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, null);
    }

    public void modifyTargetGroup(String region, String arn, String healthCheckProtocol,
                                   String healthCheckPort, Boolean healthCheckEnabled,
                                   String healthCheckPath, Integer healthCheckInterval,
                                   Integer healthCheckTimeout, Integer healthyThreshold,
                                   Integer unhealthyThreshold, String matcher, String grpcMatcher) {
        modifyTargetGroup(region, arn, healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath,
                healthCheckInterval, healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, grpcMatcher, true);
    }

    private void modifyTargetGroup(String region, String arn, String healthCheckProtocol,
                                   String healthCheckPort, Boolean healthCheckEnabled,
                                   String healthCheckPath, Integer healthCheckInterval,
                                   Integer healthCheckTimeout, Integer healthyThreshold,
                                   Integer unhealthyThreshold, String matcher, String grpcMatcher,
                                   boolean requested) {
        validateHealthCheckTimeout(healthCheckTimeout);
        if (requested) {
            validateHealthCheckInterval(healthCheckInterval);
        }
        TargetGroup tg = requireTargetGroup(region, arn);
        if (requested) {
            requireHealthCheckChange(tg, healthCheckPath, healthCheckInterval, healthCheckTimeout);
        }
        validateHealthCheckPort(healthCheckPort);
        validateHealthCheckEnabled(tg.getTargetType(), healthCheckEnabled);
        validateHealthCheckProtocol(healthCheckProtocol, tg.getProtocol(), tg.getTargetType());
        String checkProtocol = healthCheckProtocol != null ? healthCheckProtocol : tg.getHealthCheckProtocol();
        validateLayer7Members(checkProtocol, healthCheckPath, matcher != null ? matcher : grpcMatcher);
        if (isHttpProtocol(healthCheckProtocol) && !isHttpProtocol(tg.getHealthCheckProtocol())
                && (healthCheckPath == null || matcher == null)) {
            throw new AwsException("ValidationError", "Path and return code are required for layer 7 health checks.",
                    400);
        }
        if (healthCheckProtocol != null) tg.setHealthCheckProtocol(healthCheckProtocol);
        if (!isHttpProtocol(checkProtocol)) {
            tg.setHealthCheckPath(null);
            tg.setMatcher(null);
        }
        if (healthCheckPort != null)     tg.setHealthCheckPort(healthCheckPort);
        if (healthCheckEnabled != null)  tg.setHealthCheckEnabled(healthCheckEnabled);
        if (healthCheckPath != null)     tg.setHealthCheckPath(healthCheckPath);
        if (healthCheckInterval != null) tg.setHealthCheckIntervalSeconds(healthCheckInterval);
        if (healthCheckTimeout != null)  tg.setHealthCheckTimeoutSeconds(healthCheckTimeout);
        if (healthyThreshold != null)    tg.setHealthyThresholdCount(healthyThreshold);
        if (unhealthyThreshold != null)  tg.setUnhealthyThresholdCount(unhealthyThreshold);
        if (matcher != null)             tg.setMatcher(matcher);
        if (grpcMatcher != null && ElbV2ProtocolVersions.servesGrpc(tg)) {
            tg.setGrpcMatcher(grpcMatcher);
        }
        persistRegion(targetGroups, region);
        healthChecker.startMonitoring(tg);
    }

    /** Checks the path and the times a request leaves the group with, as {@link KeptMembers} holds it to them. */
    private static void requireHealthCheckChange(TargetGroup tg, String path, Integer interval, Integer timeout) {
        String pathBefore = tg.getHealthCheckPath();
        KeptMembers.check(Objects.equals(path, pathBefore), () -> ElbV2TargetGroupRules.requireHealthCheckPath(path),
                () -> ElbV2TargetGroupRules.requireHealthCheckPath(pathBefore));
        Integer intervalBefore = tg.getHealthCheckIntervalSeconds();
        Integer timeoutBefore = tg.getHealthCheckTimeoutSeconds();
        Integer nextInterval = interval != null ? interval : intervalBefore;
        Integer nextTimeout = timeout != null ? timeout : timeoutBefore;
        KeptMembers.check(Objects.equals(nextInterval, intervalBefore) && Objects.equals(nextTimeout, timeoutBefore),
                () -> ElbV2TargetGroupRules.requireTimeoutWithinInterval(nextInterval, nextTimeout),
                () -> ElbV2TargetGroupRules.requireTimeoutWithinInterval(intervalBefore, timeoutBefore));
    }

    /**
     * Puts back the health check {@code prior} holds, as a CloudFormation rollback does. A TCP check has no path or
     * matcher, so the ones a target group saved before TCP checks dropped them still holds are not put back. The path,
     * the interval's range and the timeout within it are not checked here: what a group had from before they were must
     * still roll back.
     */
    public void restoreHealthCheck(String region, String arn, TargetGroup prior) {
        boolean layer7Check = isHttpProtocol(prior.getHealthCheckProtocol());
        String grpcMatcher = layer7Check && ElbV2ProtocolVersions.servesGrpc(requireTargetGroup(region, arn))
                ? effectiveGrpcMatcher(prior) : null;
        modifyTargetGroup(region, arn, prior.getHealthCheckProtocol(), prior.getHealthCheckPort(),
                prior.getHealthCheckEnabled(), layer7Check ? prior.getHealthCheckPath() : null,
                prior.getHealthCheckIntervalSeconds(), prior.getHealthCheckTimeoutSeconds(),
                prior.getHealthyThresholdCount(), prior.getUnhealthyThresholdCount(),
                layer7Check ? prior.getMatcher() : null, grpcMatcher, false);
    }

    static String effectiveGrpcMatcher(TargetGroup group) {
        if (group.getGrpcMatcher() != null) {
            return group.getGrpcMatcher();
        }
        // Older CloudFormation groups stored GrpcCode in the HTTP matcher slot.
        String legacy = group.getMatcher();
        return legacy != null && GRPC_MATCHER.matcher(legacy).matches() ? legacy : DEFAULT_GRPC_MATCHER;
    }

    /**
     * The health check protocol a target group gets when the request names none: its own for HTTP and HTTPS, HTTP
     * where the target is an Application Load Balancer, which has no TCP checks, and TCP for the others.
     * API_CreateTargetGroup gives HTTP as the default for Application Load Balancers, but AWS answers HTTPS for an
     * HTTPS group: its targets speak TLS, and a check in cleartext would never pass.
     */
    static String defaultHealthCheckProtocol(String protocol, String targetType) {
        if (isHttpProtocol(protocol)) {
            return protocol;
        }
        return "alb".equals(targetType) ? "HTTP" : "TCP";
    }

    /**
     * The health check a target group gets where CreateTargetGroup names no setting but {@code checkProtocol}, which is
     * the default one when null. A TCP check has no path and no matcher.
     */
    public static TargetGroup defaultHealthCheck(String protocol, String protocolVersion, String targetType,
                                                 String checkProtocol) {
        TargetGroup defaults = new TargetGroup();
        defaults.setHealthCheckEnabled(!"lambda".equals(targetType));
        defaults.setHealthCheckProtocol(checkProtocol != null ? checkProtocol
                : defaultHealthCheckProtocol(protocol, targetType));
        defaults.setHealthCheckPort("traffic-port");
        defaults.setHealthCheckIntervalSeconds(30);
        defaults.setHealthCheckTimeoutSeconds(5);
        defaults.setHealthyThresholdCount(5);
        defaults.setUnhealthyThresholdCount(2);
        if (isHttpProtocol(defaults.getHealthCheckProtocol())) {
            defaults.setMatcher("200");
            defaults.setProtocol(protocol);
            defaults.setProtocolVersion(protocolVersion);
            boolean grpc = ElbV2ProtocolVersions.servesGrpc(defaults);
            defaults.setHealthCheckPath(grpc ? DEFAULT_GRPC_HEALTH_CHECK_PATH : "/");
            defaults.setGrpcMatcher(grpc ? DEFAULT_GRPC_MATCHER : null);
        }
        return defaults;
    }

    /**
     * A health check uses HTTP, HTTPS or TCP: "The GENEVE, TLS, UDP, TCP_UDP, QUIC, and TCP_QUIC protocols are not
     * supported for health checks", "the TCP protocol is not supported for health checks if the protocol of the
     * target group is HTTP or HTTPS", and for a target type of {@code alb} "the supported health check protocols are
     * HTTP and HTTPS". A protocol outside them is refused naming the ones the target group takes, as AWS refuses a
     * TCP check of an HTTP target group: "Health check protocol 'TCP' must be one of 'HTTP, HTTPS'".
     */
    private static void validateHealthCheckProtocol(String healthCheckProtocol, String protocol, String targetType) {
        if (healthCheckProtocol == null) {
            return;
        }
        List<String> supported = isHttpProtocol(protocol) || "alb".equals(targetType)
                ? List.of("HTTP", "HTTPS") : List.of("HTTP", "HTTPS", "TCP");
        if (!supported.contains(healthCheckProtocol)) {
            throw new AwsException("ValidationError", "Health check protocol '" + healthCheckProtocol
                    + "' must be one of '" + String.join(", ", supported) + "'", 400);
        }
    }

    /**
     * {@code HealthCheckPath} and {@code Matcher} are "[HTTP/HTTPS health checks]" members, so a TCP check, which
     * only opens a connection, carries neither. {@code protocol} is the protocol of the check the request leaves.
     */
    private static void validateLayer7Members(String protocol, String healthCheckPath, String matcher) {
        if (isHttpProtocol(protocol)) {
            return;
        }
        if (healthCheckPath != null) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Health check paths are not supported for " + protocol + " health checks", 400);
        }
        if (matcher != null) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Health check matchers are not supported for " + protocol + " health checks", 400);
        }
    }

    /** Whether {@code protocol} is HTTP or HTTPS, the protocols whose health checks have a path and a matcher. */
    static boolean isHttpProtocol(String protocol) {
        return "HTTP".equals(protocol) || "HTTPS".equals(protocol);
    }

    private static void validateHealthCheckEnabled(String targetType, Boolean enabled) {
        if (Boolean.FALSE.equals(enabled) && !"lambda".equals(targetType)) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Health check enabled must be true for target groups with target type '" + targetType + "'", 400);
        }
    }

    private static void validateHealthCheckTimeout(Integer timeout) {
        validateMemberRange(timeout, "healthCheckTimeoutSeconds", 2, 120);
    }

    private static void validateHealthCheckInterval(Integer interval) {
        validateMemberRange(interval, "healthCheckIntervalSeconds", 5, 300);
    }

    static void validateMemberRange(Integer value, String member, int min, int max) {
        if (value != null && (value < min || value > max)) {
            String constraint = value < min ? "greater than or equal to " + min : "less than or equal to " + max;
            throw new AwsException("ValidationError", "1 validation error detected: Value '" + value
                    + "' at '" + member + "' failed to satisfy constraint: Member must have value " + constraint, 400);
        }
    }

    public Map<String, String> describeTargetGroupAttributes(String region, String arn) {
        return effectiveAttributes(requireTargetGroup(region, arn));
    }

    public void modifyTargetGroupAttributes(String region, String arn, Map<String, String> newAttrs) {
        TargetGroup tg = requireTargetGroup(region, arn);
        synchronized (tg) {
            ElbV2AttributeRules.requireForTargetGroup(tg, newAttrs);
            if ("false".equalsIgnoreCase(newAttrs.get(ElbV2DefaultAttributes.PRESERVE_CLIENT_IP))
                    && Set.of("UDP", "TCP_UDP").contains(String.valueOf(tg.getProtocol()).toUpperCase(Locale.ROOT))) {
                // AWS documents that it can't, but not its words.
                throw new AwsException("InvalidConfigurationRequest", "Client IP preservation can't be disabled for a "
                        + tg.getProtocol() + " target group", 400);
            }
            // Published as a new map: a request on a listener reads the attributes without this lock.
            Map<String, String> updated = new LinkedHashMap<>(tg.getAttributes());
            updated.putAll(newAttrs);
            tg.setAttributes(updated);
            persistRegion(targetGroups, region);
        }
    }

    /** The port a request stored for the target optimizer's control agent, or null while none did. */
    public Integer targetControlPort(String region, String arn) {
        return requireTargetGroup(region, arn).getTargetControlPort();
    }

    /**
     * Stores the port on which the target control agent and the load balancer would exchange management
     * traffic. ModifyTargetGroup has no such member, so only a stack update reaches this for a group that
     * exists. Floci keeps the number and runs no agent exchange. A value outside 1 to 65535 is a
     * validation error and leaves the stored port as it was.
     */
    public void setTargetControlPort(String region, String arn, Integer port) {
        validatePort(port, "targetControlPort");
        TargetGroup tg = requireTargetGroup(region, arn);
        tg.setTargetControlPort(port);
        persistRegion(targetGroups, region);
    }

    /** Puts back the port a failed CloudFormation update replaced; null means no request had set one. */
    public void restoreTargetControlPort(String region, String arn, Integer previous) {
        TargetGroup tg = requireTargetGroup(region, arn);
        tg.setTargetControlPort(previous);
        persistRegion(targetGroups, region);
    }

    /** Puts back the values a rolled-back update replaced; a key that had no stored value is removed again. */
    public void restoreTargetGroupAttributes(String region, String arn, Map<String, String> previous) {
        TargetGroup tg = requireTargetGroup(region, arn);
        synchronized (tg) {
            Map<String, String> updated = new LinkedHashMap<>(tg.getAttributes());
            previous.forEach((key, value) -> {
                if (value == null) {
                    updated.remove(key);
                } else {
                    updated.put(key, value);
                }
            });
            tg.setAttributes(updated);
            persistRegion(targetGroups, region);
        }
    }

    // ── Listeners ─────────────────────────────────────────────────────────────

    public Listener createListener(String region, String lbArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy,
                                    Map<String, String> initialTags) {
        return createListener(region, lbArn, protocol, port, sslPolicy, certificates, defaultActions, alpnPolicy,
                null, initialTags);
    }

    public Listener createListener(String region, String lbArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy,
                                    MutualAuthentication mutualAuthentication, Map<String, String> initialTags) {
        return createListener(region, lbArn, protocol, port, sslPolicy, certificates, defaultActions, alpnPolicy,
                mutualAuthentication, initialTags, false);
    }

    /** {@link #createListener}, or with {@code former} for a stack that goes back to a template it had. */
    public Listener createListener(String region, String lbArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy,
                                    MutualAuthentication mutualAuthentication, Map<String, String> initialTags,
                                    boolean former) {
        return createListener(false, region, lbArn, protocol, port, sslPolicy, certificates, defaultActions,
                alpnPolicy, mutualAuthentication, initialTags, former);
    }

    /** {@link #createListener} for the API: with the settings of the listener that has the port, it gives that one. */
    Listener createListenerRequest(String region, String lbArn, String protocol, Integer port, String sslPolicy,
                                   List<String> certificates, List<Action> defaultActions, List<String> alpnPolicy,
                                   MutualAuthentication mutualAuthentication, Map<String, String> initialTags) {
        return createListener(true, region, lbArn, protocol, port, sslPolicy, certificates, defaultActions,
                alpnPolicy, mutualAuthentication, initialTags, false);
    }

    private Listener createListener(boolean returnMatching, String region, String lbArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates, List<Action> defaultActions,
                                    List<String> alpnPolicy, MutualAuthentication mutualAuthentication,
                                    Map<String, String> initialTags, boolean former) {
        validatePort(port, "port");
        ElbV2ActionRules.requireModel(defaultActions, "defaultActions");
        requireOneDefaultCertificate(certificates);
        requireGatewayListenerSettings(requireLoadBalancer(region, lbArn), protocol, port);
        requireSecureForAlpn(protocol, alpnPolicy);
        requireSslPolicy(protocol, sslPolicy);
        ElbV2ActionRules.require(defaultActions, protocol);
        requireForwardTargetGroups(region, defaultActions);
        requireCompatibleTargetGroups(region, defaultActions, protocol);
        MutualAuthentication clients = mutualAuthenticationOf(region, protocol, mutualAuthentication);
        if (!former) {
            requireListenerProtocolVersion(region, protocol, defaultActions);
        }

        Map<String, Listener> regionListeners = listeners.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
        LoadBalancer lb = requireLoadBalancer(region, lbArn);
        String lbType = lb.getType() != null ? lb.getType() : "application";
        String typePrefix = lbTypePrefix(lbType);
        String lbId = arnId(lbArn);
        String listenerId = randomHex16();
        String listenerArn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), ElbResourceType.LISTENER.prefix() + typePrefix + "/" + lb.getLoadBalancerName() + "/" + lbId + "/" + listenerId).toString();

        Listener listener = new Listener();
        listener.setListenerArn(listenerArn);
        listener.setLoadBalancerArn(lbArn);
        listener.setPort(port);
        listener.setProtocol(protocol != null ? protocol
                : ("gateway".equals(lbType) ? "GENEVE" : DEFAULT_PROTOCOL));
        listener.setSslPolicy(sslPolicy == null && servesCertificates(listener.getProtocol())
                ? DEFAULT_SSL_POLICY : sslPolicy);
        listener.setDefaultCertificate(defaultCertificateOf(certificates));
        listener.setDefaultActions(defaultActions != null ? new ArrayList<>(defaultActions) : new ArrayList<>());
        listener.setAlpnPolicy(alpnPolicy != null ? new ArrayList<>(alpnPolicy) : new ArrayList<>());
        listener.setMutualAuthentication(clients);

        List<Listener> present = regionListeners.values().stream()
                .filter(l -> l.getLoadBalancerArn().equals(lbArn)).toList();
        Listener onPort = present.stream().filter(l -> Objects.equals(l.getPort(), port)).findFirst().orElse(null);
        if (onPort != null) {
            if (returnMatching && createSettings(onPort).equals(createSettings(listener))
                    && tags.getOrDefault(onPort.getListenerArn(), Map.of()).equals(initialTags)) {
                return onPort;
            }
            throw duplicateListener(lbArn);
        }
        requireRoomForListener(lbArn, present.size());

        // Fail fast, then again under the guard the listener is published inside: this one keeps
        // the error precedence, and only the one holding the lock is atomic with the write.
        requireListenerCertificates(region, protocol, certificates);

        Rule defaultRule = buildDefaultRule(region, listenerArn, lb, lbId, listenerId, defaultActions);
        while (true) {
            requireListenerCertificates(region, protocol, certificates);
            requireCompatibleListenerProtocol(listenerArn, port, listener.getProtocol());
            boolean applied = publishListener(listener, region, port, () -> {
                synchronized (lb) {
                    requireCanonicalLoadBalancer(region, lb);
                    requireAvailableListenerPort(regionListeners, lbArn, listenerArn, port);
                    requireRoomForListener(lbArn, lbToListeners.getOrDefault(lbArn, List.of()).size());
                    linkForwardTargetGroups(region, defaultActions, lbArn);
                    regionListeners.put(listenerArn, listener);
                    listeners.put(region, regionListeners);
                    lbToListeners.computeIfAbsent(lbArn, ignored -> new CopyOnWriteArrayList<>()).add(listenerArn);
                    Map<String, Rule> regionRules = rules.computeIfAbsent(region, ignored -> new ConcurrentHashMap<>());
                    regionRules.put(defaultRule.getRuleArn(), defaultRule);
                    rules.put(region, regionRules);
                    listenerToRules.computeIfAbsent(listenerArn, ignored -> new CopyOnWriteArrayList<>())
                            .add(defaultRule.getRuleArn());
                    if (!initialTags.isEmpty()) {
                        tags.put(listenerArn, new LinkedHashMap<>(initialTags));
                    }
                    return true;
                }
            }, operation -> trustStoreHeld(region, clients, () -> supplyCertificatesHeld(certificates, () -> {
                requireListenerCertificates(region, protocol, certificates);
                return operation.get();
            })));
            if (applied) {
                break;
            }
        }
        serveNodes(region, lbArn, Set.of());
        awaitPort(port);
        return listener;
    }

    public List<Listener> describeListeners(String region, String lbArn, List<String> listenerArns) {
        Map<String, Listener> regionListeners = listeners.getOrDefault(region, Map.of());
        List<Listener> result = new ArrayList<>(regionListeners.values());

        if (lbArn != null && !lbArn.isEmpty()) {
            requireLoadBalancer(region, lbArn);
            result = result.stream()
                    .filter(l -> l.getLoadBalancerArn().equals(lbArn))
                    .collect(Collectors.toList());
        }
        if (listenerArns != null && !listenerArns.isEmpty()) {
            Set<String> arnSet = new HashSet<>(listenerArns);
            if (!regionListeners.keySet().containsAll(arnSet)) {
                throw ElbV2NotFound.listeners();
            }
            result = result.stream().filter(l -> arnSet.contains(l.getListenerArn())).collect(Collectors.toList());
        }
        return result;
    }

    public Map<String, String> describeListenerAttributes(String region, String arn) {
        Listener listener = requireListener(region, arn);
        return new LinkedHashMap<>(listener.getAttributes());
    }

    public void modifyListenerAttributes(String region, String arn, Map<String, String> newAttrs) {
        Listener listener = requireListener(region, arn);
        ElbV2AttributeRules.requireForListenerOf(requireLoadBalancer(region, listener.getLoadBalancerArn()), newAttrs);
        validateListenerAttributes(newAttrs);
        listener.getAttributes().putAll(newAttrs);
        persistRegion(listeners, region);
    }

    /** Puts back the listener attributes an update changed: a null value removes the attribute, as the default applies. */
    public void restoreListenerAttributes(String region, String arn, Map<String, String> previous) {
        Listener listener = requireListener(region, arn);
        previous.forEach((key, value) -> {
            if (value == null) {
                listener.getAttributes().remove(key);
            } else {
                listener.getAttributes().put(key, value);
            }
        });
        persistRegion(listeners, region);
    }

    private void validateListenerAttributes(Map<String, String> newAttrs) {
        if (newAttrs == null) {
            return;
        }
        for (Map.Entry<String, String> entry : newAttrs.entrySet()) {
            if (ElbV2DataPlane.TCP_IDLE_TIMEOUT_ATTRIBUTE.equals(entry.getKey())) {
                String value = entry.getValue();
                long seconds = -1;
                try {
                    seconds = Long.parseLong(value != null ? value.trim() : "");
                } catch (NumberFormatException ignored) {
                    // Handled by range check below
                }
                if (seconds < ElbV2DataPlane.MIN_TCP_IDLE_TIMEOUT_SECONDS
                        || seconds > ElbV2DataPlane.MAX_TCP_IDLE_TIMEOUT_SECONDS) {
                    throw new AwsException("ValidationError", "'" + ElbV2DataPlane.TCP_IDLE_TIMEOUT_ATTRIBUTE
                            + "' value '" + value + "' must be between '60-6000' inclusive", 400);
                }
            }
        }
    }

    /**
     * Deletes the listener with its rules. A repeated deletion gives true as well, and false is for a listener that
     * never was or that was deleted with its load balancer, which AWS refuses.
     */
    public boolean deleteListener(String region, String listenerArn) {
        while (true) {
            Map<String, Listener> regionListeners = listeners.get(region);
            Listener listener = regionListeners == null ? null : regionListeners.get(listenerArn);
            if (listener == null) {
                return deletedListeners.containsKey(listenerArn);
            }
            ListenerState expected = listenerState(listener);
            LoadBalancer lb = loadBalancerOf(region, listener);
            BooleanSupplier removal = () -> {
                if (!isCurrentListener(region, expected)) {
                    return false;
                }
                deletedListeners.put(listenerArn, true);
                regionListeners.remove(listenerArn, listener);
                removeFromIndex(lbToListeners, listener.getLoadBalancerArn(), listenerArn);
                Map<String, Rule> regionRules = rules.computeIfAbsent(region, ignored -> new ConcurrentHashMap<>());
                List<String> ruleArns = listenerToRules.remove(listenerArn);
                if (ruleArns != null) {
                    for (String ruleArn : ruleArns) {
                        regionRules.remove(ruleArn);
                        tags.remove(ruleArn);
                    }
                }
                listeners.put(region, regionListeners);
                rules.put(region, regionRules);
                tags.remove(listenerArn);
                unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
                return true;
            };
            boolean removed = dataPlane.removeListener(listenerArn, expected.port(),
                    () -> underLoadBalancerLock(lb, removal::getAsBoolean));
            if (removed) {
                serveNodes(region, listener.getLoadBalancerArn(), Set.of());
                return true;
            }
        }
    }

    public Listener modifyListener(String region, String listenerArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy) {
        return modifyListener(region, listenerArn, protocol, port, sslPolicy, certificates, defaultActions,
                alpnPolicy, null);
    }

    /** Changes what is not null; {@code mutualAuthentication} replaces all the listener had of it. */
    public Listener modifyListener(String region, String listenerArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy,
                                    MutualAuthentication mutualAuthentication) {
        return modifyListener(region, listenerArn, protocol, port, sslPolicy, certificates, defaultActions,
                alpnPolicy, mutualAuthentication, false);
    }

    /** {@link #modifyListener}, or with {@code former} for a stack that goes back to a template it had. */
    public Listener modifyListener(String region, String listenerArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy,
                                    MutualAuthentication mutualAuthentication, boolean former) {
        return changeListener(region, listenerArn, protocol, port, sslPolicy, certificates, defaultActions,
                alpnPolicy, mutualAuthentication, null, former);
    }

    /**
     * Puts the listener back to the settings of {@code prior}, a copy of it from before {@link #modifyListener}
     * changed it, with the ones that request cannot clear, such as an SSL policy the listener did not have. A
     * certificate list the change cleared with the protocol goes back too; one it left alone stays as it is now. The
     * attributes are put back by {@link #restoreListenerAttributes}.
     */
    public void restoreListenerSettings(String region, String listenerArn, Listener prior) {
        // A Gateway Load Balancer's listener has one port and one protocol, which no request may name.
        boolean gateway = "gateway".equals(requireLoadBalancer(region,
                requireListener(region, listenerArn).getLoadBalancerArn()).getType());
        changeListener(region, listenerArn, gateway ? null : prior.getProtocol(), gateway ? null : prior.getPort(),
                prior.getSslPolicy(), prior.getDefaultCertificate() == null ? List.of()
                        : List.of(prior.getDefaultCertificate()),
                prior.getDefaultActions(), prior.getAlpnPolicy(), prior.getMutualAuthentication(), prior, false);
    }

    /** Checks the settings a request gives a listener, as {@link KeptMembers} holds it to them. */
    private void requireListenerChange(String region, Listener present, String protocol, String sslPolicy,
                                       List<Action> defaultActions, List<String> alpnPolicy) {
        String before = present.getProtocol();
        String next = protocol != null ? protocol : before;
        requireActionModel(defaultActions, present.getDefaultActions(), "defaultActions");
        requireActionChange(region, defaultActions, present.getDefaultActions(), next, before);
        KeptMembers.check(repeats(alpnPolicy, present.getAlpnPolicy()), () -> requireSecureForAlpn(next, alpnPolicy),
                () -> requireSecureForAlpn(before, present.getAlpnPolicy()));
        KeptMembers.check(repeats(sslPolicy, present.getSslPolicy()), () -> requireSslPolicy(next, sslPolicy),
                () -> requireSslPolicy(before, present.getSslPolicy()));
    }

    private static void requireActionModel(List<Action> asked, List<Action> held, String list) {
        KeptMembers.check(repeats(asked, held), () -> ElbV2ActionRules.requireModel(asked, list),
                () -> ElbV2ActionRules.requireModel(held, list));
    }

    /** Checks the actions a request gives a listener or a rule that has the actions {@code held}. */
    private void requireActionChange(String region, List<Action> asked, List<Action> held, String protocol,
                                     String protocolBefore) {
        boolean kept = repeats(asked, held);
        KeptMembers.check(kept, () -> ElbV2ActionRules.require(asked, protocol),
                () -> ElbV2ActionRules.require(held, protocolBefore));
        if (kept && asked != null) {
            // Each alone too: an action that is refused as before must not hide one refused for the new protocol.
            for (Action action : asked) {
                KeptMembers.check(true, () -> ElbV2ActionRules.require(List.of(action), protocol),
                        () -> ElbV2ActionRules.require(List.of(action), protocolBefore));
            }
        }
        requireForwardTargetGroups(region, asked);
        KeptMembers.check(kept, () -> requireCompatibleTargetGroups(region, asked != null ? asked : held, protocol),
                () -> requireCompatibleTargetGroups(region, held, protocolBefore));
    }

    /** Whether a request leaves a setting as it is: with null, which asks for nothing, or with what is held. */
    private static boolean repeats(Object asked, Object held) {
        return asked == null || JsonMapper.shared().valueToTree(asked).equals(JsonMapper.shared().valueToTree(held));
    }

    /** {@link #modifyListener}, or with {@code prior} {@link #restoreListenerSettings}. */
    private Listener changeListener(String region, String listenerArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy,
                                    MutualAuthentication mutualAuthentication, Listener prior, boolean former) {
        validatePort(port, "port");
        requireOneDefaultCertificate(certificates);
        Listener present = requireListener(region, listenerArn);
        requireGatewayListenerSettings(requireLoadBalancer(region, present.getLoadBalancerArn()), protocol, port);
        if (prior == null) {
            requireListenerChange(region, present, protocol, sslPolicy, defaultActions, alpnPolicy);
        } else {
            requireForwardTargetGroups(region, defaultActions);
        }
        while (true) {
            Listener initial = requireListener(region, listenerArn);
            LoadBalancer initialLb = requireLoadBalancer(region, initial.getLoadBalancerArn());
            requireGatewayListenerSettings(initialLb, protocol, port);
            ListenerState initialState = listenerState(initial, initialLb);
            requireAvailableListenerPort(listeners.getOrDefault(region, Map.of()), initial.getLoadBalancerArn(),
                    listenerArn, port != null ? port : initialState.port());
            if (validateExistingListener(region, initialState, initialLb, () -> {
                if (prior == null) {
                    requireListenerProtocolTransition(initialState.protocol(), protocol, sslPolicy, certificates);
                }
                requireListenerCertificates(region, protocol != null ? protocol : initialState.protocol(),
                        certificates != null ? certificates : initialState.certificates());
            })) {
                break;
            }
        }
        while (true) {
            Listener listener = requireListener(region, listenerArn);
            LoadBalancer lb = requireLoadBalancer(region, listener.getLoadBalancerArn());
            ListenerState expected = listenerState(listener, lb);
            Listener prospective = prospectiveListener(expected, protocol, port,
                    defaultCertificateOf(certificates), null);
            if (prior != null) {
                prospective.setDefaultCertificate(prior.getDefaultCertificate());
                if (clearsSecuritySettings(prior.getProtocol(), expected.protocol())) {
                    prospective.setCertificateList(new ArrayList<>(prior.getCertificateList()));
                }
            }
            boolean clearSecuritySettings = clearsSecuritySettings(expected.protocol(), protocol);
            if (mutualAuthentication != null || prior != null) {
                prospective.setMutualAuthentication(
                        mutualAuthenticationOf(region, prospective.getProtocol(), mutualAuthentication));
            }
            requireAvailableListenerPort(listeners.getOrDefault(region, Map.of()), listener.getLoadBalancerArn(),
                    listenerArn, prospective.getPort());
            if (!validateExistingListener(region, expected, lb, () -> {
                if (prior == null) {
                    requireListenerProtocolTransition(expected.protocol(), protocol, sslPolicy, certificates);
                }
                requireListenerCertificates(region, prospective.getProtocol(), prospective.servedCertificates());
                requireCompatibleListenerProtocol(listenerArn, prospective.getPort(), prospective.getProtocol());
            })) {
                continue;
            }
            BooleanSupplier publication = () -> {
                synchronized (lb) {
                    requireCanonicalLoadBalancer(region, lb);
                    if (!isCurrentListener(region, expected)) {
                        return false;
                    }
                    requireAvailableListenerPort(listeners.getOrDefault(region, Map.of()),
                            listener.getLoadBalancerArn(), listenerArn, prospective.getPort());
                    if (certificates != null || clearSecuritySettings) {
                        // A default the certificate list holds as well is not counted while it is
                        // the default, so replacing it starts counting it and the ceiling has to be
                        // asked about, which is why this operation models TooManyCertificates too.
                        requireCertificateQuota(region, expected, prospective.getDefaultCertificate(),
                                prospective.getCertificateList());
                    }
                    if (prior == null && !former) {
                        requireListenerProtocolVersions(region, listener, protocol, defaultActions);
                    }
                    linkForwardTargetGroups(region, defaultActions, listener.getLoadBalancerArn());
                    if (port != null) {
                        listener.setPort(port);
                    }
                    if (protocol != null) {
                        listener.setProtocol(protocol);
                    }
                    if (clearSecuritySettings && prior == null) {
                        listener.setSslPolicy(null);
                    } else if (sslPolicy != null || prior != null) {
                        listener.setSslPolicy(sslPolicy);
                    }
                    if (certificates != null || clearSecuritySettings) {
                        listener.setDefaultCertificate(prospective.getDefaultCertificate());
                        listener.setCertificateList(new ArrayList<>(prospective.getCertificateList()));
                    }
                    listener.setMutualAuthentication(prospective.getMutualAuthentication());
                    if (alpnPolicy != null) {
                        listener.setAlpnPolicy(new ArrayList<>(alpnPolicy));
                    }
                    if (defaultActions != null) {
                        listener.setDefaultActions(new ArrayList<>(defaultActions));
                        listenerToRules.getOrDefault(listenerArn, List.of()).stream()
                                .map(arn -> rules.getOrDefault(region, Map.of()).get(arn))
                                .filter(rule -> rule != null && rule.isDefault())
                                .forEach(rule -> rule.setActions(new ArrayList<>(defaultActions)));
                        unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
                    }
                    persistRegion(listeners, region);
                    persistRegion(rules, region);
                    return true;
                }
            };
            boolean restart = port != null || protocol != null || certificates != null || mutualAuthentication != null;
            boolean applied = restart
                    ? publishExistingListener(prospective, region, expected, lb,
                            () -> requireCertificates(region, prospective.getProtocol(),
                                    certificates != null ? certificates : prospective.servedCertificates()), publication)
                    : supplyCertificatesHeld(prospective.servedCertificates(), () -> {
                        synchronized (lb) {
                            if (!isCurrentListener(region, expected)) {
                                return false;
                            }
                        }
                        requireCertificates(region, prospective.getProtocol(), prospective.servedCertificates());
                        requirePublishedCertificates(region, prospective.getProtocol(), prospective.servedCertificates());
                        return dataPlane.updateListener(expected.port(), publication);
                    });
            if (applied) {
                break;
            }
        }
        if (defaultActions != null) {
            dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
        }
        Listener modified = requireListener(region, listenerArn);
        if (port != null || protocol != null || (certificates != null || mutualAuthentication != null)
                && "TLS".equalsIgnoreCase(modified.getProtocol())) {
            serveNodes(region, modified.getLoadBalancerArn(), Set.of());
        }
        awaitPort(modified.getPort());
        return modified;
    }

    // ── Rules ─────────────────────────────────────────────────────────────────

    public Rule createRule(String region, String listenerArn, List<RuleCondition> conditions,
                            int priority, List<Action> actions, Map<String, String> initialTags) {
        return createRule(region, listenerArn, conditions, priority, actions, List.of(), initialTags);
    }

    public Rule createRule(String region, String listenerArn, List<RuleCondition> conditions, int priority,
                           List<Action> actions, List<RuleTransform> transforms, Map<String, String> initialTags) {
        return createRule(region, listenerArn, conditions, priority, actions, transforms, initialTags, false);
    }

    /** {@link #createRule}, or with {@code former} for a stack that goes back to a template it had. */
    public Rule createRule(String region, String listenerArn, List<RuleCondition> conditions, int priority,
                           List<Action> actions, List<RuleTransform> transforms, Map<String, String> initialTags,
                           boolean former) {
        List<String> violations = ElbV2ActionRules.violations(actions, "actions");
        if (conditions == null || conditions.isEmpty()) {
            // A rule without conditions takes every request that reaches it.
            violations.add(SmithyValidationErrors.notNull("conditions"));
        }
        addPriorityViolation(violations, priority, "priority");
        requireNone(violations);
        Listener listener = requireListener(region, listenerArn);
        String protocol = listener.getProtocol();
        requireConditions(conditions);
        ElbV2RuleTransforms.require(transforms);
        ElbV2ActionRules.require(actions, protocol);
        requireForwardTargetGroups(region, actions);
        requireCompatibleTargetGroups(region, actions, protocol);

        Map<String, Rule> regionRules = rules.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
        List<String> existingRuleArns = listenerToRules.getOrDefault(listenerArn, List.of());
        String priorityStr = String.valueOf(priority);
        boolean priorityTaken = existingRuleArns.stream()
                .map(regionRules::get)
                .filter(Objects::nonNull)
                .anyMatch(r -> priorityStr.equals(r.getPriority()));
        if (priorityTaken) {
            throw priorityInUse(priority);
        }

        LoadBalancer lb = requireLoadBalancer(region, listener.getLoadBalancerArn());
        String lbType = lb.getType() != null ? lb.getType() : "application";
        String typePrefix = lbTypePrefix(lbType);
        String lbId = arnId(listener.getLoadBalancerArn());
        String listenerId = arnId(listenerArn);
        String ruleId = randomHex16();
        String ruleArn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), ElbResourceType.LISTENER_RULE.prefix() + typePrefix + "/" + lb.getLoadBalancerName() + "/" + lbId + "/" + listenerId + "/" + ruleId).toString();

        Rule rule = new Rule();
        rule.setRuleArn(ruleArn);
        rule.setListenerArn(listenerArn);
        rule.setPriority(priorityStr);
        rule.setConditions(conditions != null ? new ArrayList<>(conditions) : new ArrayList<>());
        rule.setActions(actions != null ? new ArrayList<>(actions) : new ArrayList<>());
        rule.setTransforms(new ArrayList<>(transforms));
        rule.setDefault(false);

        synchronized (lb) {
            if (!former) {
                requireListenerProtocolVersion(region, listener.getProtocol(), rule.getActions());
            }
            linkForwardTargetGroups(region, rule.getActions(), listener.getLoadBalancerArn());
            regionRules.put(ruleArn, rule);
            rules.put(region, regionRules);
            listenerToRules.computeIfAbsent(listenerArn, k -> new CopyOnWriteArrayList<>()).add(ruleArn);
        }

        if (!initialTags.isEmpty()) {
            tags.put(ruleArn, new LinkedHashMap<>(initialTags));
        }
        dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
        return rule;
    }

    public List<Rule> describeRules(String region, String listenerArn, List<String> ruleArns) {
        Map<String, Rule> regionRules = rules.getOrDefault(region, Map.of());

        if (ruleArns != null && !ruleArns.isEmpty()) {
            List<Rule> named = ruleArns.stream().map(regionRules::get).toList();
            if (named.contains(null)) {
                throw ElbV2NotFound.rules();
            }
            return new ArrayList<>(named);
        }
        if (listenerArn != null && !listenerArn.isEmpty()) {
            requireListed(region, listenerArn);
            return listenerToRules.getOrDefault(listenerArn, List.of()).stream()
                    .map(regionRules::get)
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(r -> prioritySortKey(r.getPriority())))
                    .collect(Collectors.toList());
        }
        return new ArrayList<>(regionRules.values());
    }

    public void deleteRule(String region, String ruleArn) {
        Map<String, Rule> regionRules = rules.getOrDefault(region, Map.of());
        Rule rule = regionRules.get(ruleArn);
        if (rule == null) {
            return;
        }
        if (rule.isDefault()) {
            throw new AwsException("OperationNotPermitted", "Default rule '" + ruleArn + "' cannot be deleted", 400);
        }
        String listenerArn = rule.getListenerArn();
        Listener listener = listeners.getOrDefault(region, Map.of()).get(listenerArn);
        underLoadBalancerLock(loadBalancerOf(region, listener), () -> {
            regionRules.remove(ruleArn);
            rules.put(region, regionRules);
            removeFromIndex(listenerToRules, listenerArn, ruleArn);
            tags.remove(ruleArn);
            if (listener != null) {
                unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
            }
            return rule;
        });
        dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
    }

    public Rule modifyRule(String region, String ruleArn, List<RuleCondition> conditions, List<Action> actions) {
        return modifyRule(region, ruleArn, conditions, actions, null);
    }

    /** Changes a rule: null leaves its conditions, actions or transforms, and an empty list removes its transforms. */
    public Rule modifyRule(String region, String ruleArn, List<RuleCondition> conditions, List<Action> actions,
                           List<RuleTransform> transforms) {
        return modifyRule(region, ruleArn, conditions, actions, transforms, false);
    }

    /** {@link #modifyRule}, or with {@code former} for a stack that goes back to a template it had. */
    public Rule modifyRule(String region, String ruleArn, List<RuleCondition> conditions, List<Action> actions,
                           List<RuleTransform> transforms, boolean former) {
        Rule rule = requireRule(region, ruleArn);
        requireActionModel(actions, rule.getActions(), "actions");
        if (rule.isDefault()) {
            // Not its actions either, which are the default actions ModifyListener changes.
            throw new AwsException("OperationNotPermitted", "Default rule '" + ruleArn + "' cannot be modified", 400);
        }
        KeptMembers.check(repeats(conditions, rule.getConditions()), () -> requireConditions(conditions),
                () -> requireConditions(rule.getConditions()));
        KeptMembers.check(repeats(transforms, rule.getTransforms()), () -> ElbV2RuleTransforms.require(transforms),
                () -> ElbV2RuleTransforms.require(rule.getTransforms()));
        Listener listener = listeners.getOrDefault(region, Map.of()).get(rule.getListenerArn());
        String protocol = listener == null ? null : listener.getProtocol();
        requireActionChange(region, actions, rule.getActions(), protocol, protocol);
        return changeRule(region, rule, conditions, actions, transforms, !former);
    }

    /**
     * Puts the rule back to the conditions, actions and transforms of {@code prior}, a copy of it from before
     * {@link #modifyRule} changed it. They are what the rule had and are not checked as a request's are.
     */
    public void restoreRuleSettings(String region, String ruleArn, Rule prior) {
        changeRule(region, requireRule(region, ruleArn), prior.getConditions(), prior.getActions(),
                prior.getTransforms(), false);
    }

    private Rule changeRule(String region, Rule rule, List<RuleCondition> conditions, List<Action> actions,
                            List<RuleTransform> transforms, boolean checked) {
        requireForwardTargetGroups(region, actions);
        String listenerArn = rule.getListenerArn();
        Listener listener = listeners.getOrDefault(region, Map.of()).get(listenerArn);
        underLoadBalancerLock(loadBalancerOf(region, listener), () -> {
            if (listener != null) {
                if (checked && !repeats(actions, rule.getActions())) {
                    requireListenerProtocolVersion(region, listener.getProtocol(), actions);
                }
                linkForwardTargetGroups(region, actions, listener.getLoadBalancerArn());
            }
            if (conditions != null) {
                rule.setConditions(new ArrayList<>(conditions));
            }
            if (transforms != null) {
                rule.setTransforms(new ArrayList<>(transforms));
            }
            if (actions != null) {
                rule.setActions(new ArrayList<>(actions));
                if (listener != null) {
                    // As for ModifyListener's default actions, a target group nothing routes to any more can be deleted.
                    unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
                }
            }
            persistRegion(rules, region);
            return rule;
        });
        dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
        return rule;
    }

    /** Refuses a condition on a field or with a value that Elastic Load Balancing does not take, or on no field. */
    public static void requireConditions(List<RuleCondition> conditions) {
        if (conditions == null) {
            return;
        }
        if (conditions.isEmpty()) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("conditions"));
        }
        if (conditions.size() > MOST_CONDITIONS) {
            throw invalidCondition("You can specify up to " + MOST_CONDITIONS + " conditions");
        }
        for (RuleCondition condition : conditions) {
            String field = condition.getField();
            if (field == null || field.isBlank()) {
                throw invalidCondition("A condition field must be specified");
            }
            if (!CONDITION_FIELDS.contains(field)) {
                throw invalidCondition("Condition field '" + field + "' must be one of '"
                        + String.join(",", CONDITION_FIELDS) + "'");
            }
            requireConditionValues(field, condition);
        }
        requireConditionCounts(conditions);
    }

    /**
     * What the conditions of a rule can have together.
     *
     * @see <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-limits.html">
     *     Quotas for your Application Load Balancers</a>
     */
    private static void requireConditionCounts(List<RuleCondition> conditions) {
        for (String field : SINGLE_CONDITION_FIELDS) {
            if (conditions.stream().filter(condition -> field.equals(condition.getField())).count() > 1) {
                throw invalidCondition("A rule can only have one '" + field + "' condition");
            }
        }
        if (conditions.stream().mapToInt(PathPatternRegexValues::matchEvaluations).sum() > MOST_CONDITION_VALUES) {
            throw invalidCondition("A rule can only have '" + MOST_CONDITION_VALUES
                    + "' condition values and regex values");
        }
        if (conditions.stream().flatMap(ElbV2Service::wildcardValues).flatMapToInt(String::chars)
                .filter(character -> character == '*' || character == '?').count() > MOST_CONDITION_WILDCARDS) {
            throw invalidCondition("A rule can only have '" + MOST_CONDITION_WILDCARDS + "' condition wildcards");
        }
    }

    /** The values of {@code condition} in which {@code *} and {@code ?} stand for other characters. */
    private static Stream<String> wildcardValues(RuleCondition condition) {
        return switch (condition.getField()) {
            case "path-pattern" -> (condition.getPathPatternValues().isEmpty() ? condition.getValues()
                    : condition.getPathPatternValues()).stream();
            case "host-header" -> (condition.getHostHeaderValues().isEmpty() ? condition.getValues()
                    : condition.getHostHeaderValues()).stream();
            case "http-header" -> condition.getHttpHeaderValues().stream();
            case "query-string" -> condition.getQueryStringValues().stream()
                    .flatMap(pair -> Stream.of(pair.getKey(), pair.getValue())).filter(Objects::nonNull);
            default -> Stream.of();
        };
    }

    private static void requireConditionValues(String field, RuleCondition condition) {
        List<String> values = new ArrayList<>(condition.getValues());
        if (!values.isEmpty() && !"host-header".equals(field) && !"path-pattern".equals(field)) {
            throw invalidCondition("'Values' is not supported for a condition of type '" + field + "'");
        }
        switch (field) {
            case "host-header" -> {
                values.addAll(condition.getHostHeaderValues());
                requireConditionLength(field, values, 128);
                requireConditionCharacters(values, CONDITION_HOST_NAME);
            }
            case "path-pattern" -> {
                values.addAll(condition.getPathPatternValues());
                requireConditionLength(field, values, 128);
            }
            case "http-header" -> {
                String name = condition.getHttpHeaderName();
                if (name != null) {
                    requireConditionLength(field, List.of(name), 40);
                }
                if ("host".equalsIgnoreCase(name)) {
                    throw invalidCondition("You cannot specify 'host' as an HTTP header name");
                }
                requireConditionLength(field, condition.getHttpHeaderValues(), 128);
            }
            case "http-request-method" -> {
                requireConditionLength(field, condition.getHttpMethodValues(), 40);
                requireConditionCharacters(condition.getHttpMethodValues(), CONDITION_METHOD);
            }
            case "query-string" -> requireConditionLength(field, condition.getQueryStringValues().stream()
                    .flatMap(pair -> Stream.of(pair.getKey(), pair.getValue())).filter(Objects::nonNull).toList(), 128);
            default -> {
                for (String block : condition.getSourceIpValues()) {
                    if (CidrCanonicalizer.canonicalize(block).isEmpty()
                            || CidrCanonicalizer.sameBlock(block, "255.255.255.255/32")) {
                        throw invalidCondition("The specified value '" + block + "' is not a valid CIDR block");
                    }
                }
            }
        }
    }

    private static void requireConditionLength(String field, List<String> values, int longest) {
        if (values.stream().anyMatch(value -> value.length() > longest)) {
            throw invalidCondition("Condition value for '" + field + "' cannot contain more than " + longest
                    + " characters");
        }
    }

    private static void requireConditionCharacters(List<String> values, Pattern allowed) {
        for (String value : values) {
            if (!allowed.matcher(value).matches()) {
                throw invalidCondition("Condition value '" + value + "' contains a character that is not valid");
            }
        }
    }

    private static AwsException invalidCondition(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    /** The load balancer {@code listener} belongs to; null when the listener or its load balancer is gone. */
    private LoadBalancer loadBalancerOf(String region, Listener listener) {
        return listener == null ? null : loadBalancers.getOrDefault(region, Map.of()).get(listener.getLoadBalancerArn());
    }

    /**
     * Runs {@code change} holding {@code lb}'s monitor, as every change to the actions of the load balancer's
     * listeners and rules does, so that unlinking the target groups nothing routes to any more sees each rule as
     * the other changes left it; unlocked when there is no load balancer, as for a listener whose one is gone.
     */
    private <T> T underLoadBalancerLock(LoadBalancer lb, Supplier<T> change) {
        if (lb == null) {
            return change.get();
        }
        synchronized (lb) {
            return change.get();
        }
    }

    private static AwsException priorityInUse(int priority) {
        return new AwsException("PriorityInUse", "Priority '" + priority + "' is currently in use", 400);
    }

    private static void addPriorityViolation(List<String> violations, int priority, String member) {
        String violation = SmithyValidationErrors.outOfRange(member, priority, 1, 50000);
        if (violation != null) {
            violations.add(violation);
        }
    }

    public void setRulePriorities(String region, Map<String, Integer> arnToPriority) {
        List<String> violations = new ArrayList<>();
        int member = 1;
        for (int priority : arnToPriority.values()) {
            addPriorityViolation(violations, priority, "rulePriorities." + member++ + ".member.priority");
        }
        requireNone(violations);
        Map<String, Rule> regionRules = rules.getOrDefault(region, Map.of());

        // validate all rules exist and are not default before touching anything
        for (Map.Entry<String, Integer> e : arnToPriority.entrySet()) {
            Rule rule = regionRules.get(e.getKey());
            if (rule == null) {
                throw ElbV2NotFound.rules();
            }
            if (rule.isDefault()) {
                throw new AwsException("OperationNotPermitted", "The priority of a default rule cannot be changed",
                        400);
            }
        }

        // priorities are unique per listener, so collisions are only checked among rules of the same listener
        Map<String, Set<Integer>> newPrioritiesByListener = new HashMap<>();
        for (Map.Entry<String, Integer> e : arnToPriority.entrySet()) {
            String listenerArn = regionRules.get(e.getKey()).getListenerArn();
            if (!newPrioritiesByListener.computeIfAbsent(listenerArn, k -> new HashSet<>()).add(e.getValue())) {
                throw new AwsException("ValidationError", "Priority '" + e.getValue() + "' was provided multiple times",
                        400);
            }
        }
        // iterate the concurrent region map, not the listener index lists, which CreateRule/DeleteRule mutate
        for (Rule existing : regionRules.values()) {
            if (existing.isDefault() || arnToPriority.containsKey(existing.getRuleArn())) {
                continue;
            }
            Set<Integer> newPriorities = newPrioritiesByListener.get(existing.getListenerArn());
            if (newPriorities == null) {
                continue;
            }
            int existingPriority = Integer.parseInt(existing.getPriority());
            if (newPriorities.contains(existingPriority)) {
                throw new AwsException("PriorityInUse", "One or more priorities not found", 400);
            }
        }

        // commit
        arnToPriority.forEach((arn, priority) -> regionRules.get(arn).setPriority(String.valueOf(priority)));
        rules.put(region, regionRules);

        Set<String> affectedListeners = arnToPriority.keySet().stream()
                .map(arn -> regionRules.get(arn).getListenerArn())
                .collect(Collectors.toSet());
        affectedListeners.forEach(la -> dataPlane.recompileRules(la, () -> getListenerRules(region, la)));
    }

    // ── Targets ───────────────────────────────────────────────────────────────

    /** Gives the group a new list of its registrations and {@code targets}, one target call at a time per group. */
    public void registerTargets(String region, String tgArn, List<TargetDescription> targets) {
        validateTargetPorts(targets);
        TargetGroup tg = requireTargetGroup(region, tgArn);
        validateLambdaTargetPorts(tg, targets);
        for (TargetDescription t : targets) {
            if ("lambda".equals(tg.getTargetType())) {
                dataPlane.requireInvocable(t.getId(), tgArn);
            } else if (!AwsArnUtils.isArn(t.getId())) {
                requireNotMetadataAddress(t.getId());
            }
        }
        synchronized (tg) {
            List<TargetDescription> registered = new ArrayList<>(tg.getTargets());
            List<DrainingTarget> draining = new ArrayList<>(tg.getDrainingTargets());
            for (TargetDescription t : targets) {
                if (!"lambda".equals(tg.getTargetType()) && t.getPort() == null && tg.getPort() != null) {
                    t.setPort(tg.getPort());
                }
                // replace if same id+port already registered; a draining target is registered again
                registered.removeIf(e -> ElbV2HealthChecker.sameTarget(e, t, tg));
                draining.removeIf(d -> ElbV2HealthChecker.sameTarget(d.getTarget(), t, tg));
                registered.add(t);
            }
            tg.setTargets(registered);
            tg.setDrainingTargets(draining);
            persistRegion(targetGroups, region);
            healthChecker.addTargets(tgArn, targets, tg);
        }
    }

    /**
     * Refuses targets that a caller's request or a template may not register. Floci's own services register the
     * addresses their containers have without it, and a rollback the targets there were.
     */
    public void requireAllowedTargets(String region, String tgArn, List<TargetDescription> targets) {
        validateTargetPorts(targets);
        TargetGroup group = requireTargetGroup(region, tgArn);
        if (!"lambda".equals(group.getTargetType())) {
            targets.stream().map(TargetDescription::getId).filter(ElbV2TargetIds::isAddress)
                    .forEach(ElbV2Service::requireNotMetadataAddress);
        }
        String accountId = AwsArnUtils.parse(group.getTargetGroupArn()).accountId();
        ElbV2TargetIds.require(group, targets, () -> targetBlocks(accountId, region, group),
                id -> ec2Service.findInstanceById(accountId, id) != null,
                id -> isApplicationLoadBalancer(region, id));
    }

    private boolean isApplicationLoadBalancer(String region, String arn) {
        LoadBalancer found = arn == null ? null : getLoadBalancer(region, arn);
        return found != null && "application".equals(found.getType());
    }

    /**
     * The blocks an IP target of {@code group} may be in besides the private ones: for IPv4 those of the VPC's subnets,
     * for IPv6 those of the VPC and of the VPCs peered with it.
     * https://docs.aws.amazon.com/elasticloadbalancing/latest/application/target-group-register-targets.html
     */
    private List<String> targetBlocks(String accountId, String region, TargetGroup group) {
        if (group.getVpcId() == null) {
            return List.of();
        }
        return ElbV2TargetIds.isIpv6(group) ? ec2Service.ipv6BlocksWithPeers(accountId, region, group.getVpcId())
                : ec2Service.describeSubnets(region, List.of(), Map.of("vpc-id", List.of(group.getVpcId()))).stream()
                        .map(Subnet::getCidrBlock).toList();
    }

    private static void requireNotMetadataAddress(String targetId) {
        if (!ElbV2TargetResolver.isIpLiteral(targetId)) {
            return;
        }
        try {
            SsrfProtection.rejectMetadataAddresses(InetAddress.getAllByName(targetId), targetId);
        } catch (IOException e) {
            throw new AwsException("InvalidTarget",
                    "The IP address '" + targetId + "' is not a valid target", 400);
        }
    }

    /**
     * Deregisters {@code targets}. Each registered one drains for the group's
     * {@code deregistration_delay.timeout_seconds}: it gets no new requests and reports {@code draining}, and once the
     * delay runs out it leaves the group and what is still open to it is closed (see {@link #endDrains}). With no
     * delay, as for a Lambda target, it leaves at once. A target that is draining already, or not registered, is
     * left as it is.
     */
    public void deregisterTargets(String region, String tgArn, List<TargetDescription> targets) {
        validateTargetPorts(targets);
        TargetGroup tg = requireTargetGroup(region, tgArn);
        validateLambdaTargetPorts(tg, targets);
        Duration delay = drains == null ? Duration.ZERO : deregistrationDelay(tg);
        Instant until = delay.isZero() ? null : drains.now().plus(delay);
        List<ElbV2TargetDrains.Connection> cut = new ArrayList<>();
        boolean draining = false;
        synchronized (tg) {
            List<TargetDescription> registered = new ArrayList<>(tg.getTargets());
            List<DrainingTarget> drainingTargets = new ArrayList<>(tg.getDrainingTargets());
            List<TargetDescription> immediate = new ArrayList<>();
            for (TargetDescription t : targets) {
                List<TargetDescription> deregistered = registered.stream()
                        .filter(e -> ElbV2HealthChecker.sameTarget(e, t, tg))
                        .toList();
                registered.removeAll(deregistered);
                for (TargetDescription target : deregistered) {
                    if (until == null) {
                        immediate.add(target);
                    } else {
                        drainingTargets.add(new DrainingTarget(target, until));
                        draining = true;
                    }
                }
            }
            tg.setTargets(registered);
            tg.setDrainingTargets(drainingTargets);
            for (TargetDescription target : immediate) {
                cut.addAll(connectionsToClose(tgArn, target, tg));
            }
            persistRegion(targetGroups, region);
            healthChecker.removeTargets(tgArn, targets, tg);
        }
        cut.forEach(ElbV2TargetDrains.Connection::close);
        if (draining) {
            scheduleEndDrains(region, tgArn, until);
        }
    }

    /**
     * How long a target deregistered from the target group {@code tgArn} drains, which is how long ECS waits before it
     * stops a task whose target it deregistered.
     */
    public Duration deregistrationDelay(String region, String tgArn) {
        return deregistrationDelay(requireTargetGroup(region, tgArn));
    }

    /**
     * How long a target deregistered from {@code tg} drains: its {@code deregistration_delay.timeout_seconds}, within
     * the 0 to 3600 seconds AWS takes. A Lambda target group has no such attribute and drains nothing, and a value
     * that is not a whole number of seconds drains nothing either.
     */
    private Duration deregistrationDelay(TargetGroup tg) {
        if ("lambda".equals(tg.getTargetType())) {
            return Duration.ZERO;
        }
        String delay = effectiveAttributes(tg).get(ElbV2DefaultAttributes.DEREGISTRATION_DELAY);
        if (delay == null) {
            return Duration.ZERO;
        }
        try {
            return Duration.ofSeconds(Math.clamp(Long.parseLong(delay.trim()), 0, MAX_DEREGISTRATION_DELAY_SECONDS));
        } catch (NumberFormatException e) {
            LOG.warnv("Target group {0} has deregistration delay {1}, not a number of seconds: its targets leave at once",
                    tg.getTargetGroupArn(), delay);
            return Duration.ZERO;
        }
    }

    /**
     * Ends the drains in {@code tgArn} whose delay has run out: those targets leave the group, and what the load
     * balancer still has open to them is closed. Runs when a delay runs out, in the target group's account.
     */
    void endDrains(String region, String tgArn) {
        TargetGroup tg = getTargetGroup(region, tgArn);
        if (tg == null) {
            return;
        }
        Instant now = drains.now();
        List<ElbV2TargetDrains.Connection> cut = new ArrayList<>();
        synchronized (tg) {
            // A drain stored without its end, as by a damaged file, has ended.
            Map<Boolean, List<DrainingTarget>> ended = tg.getDrainingTargets().stream().collect(
                    Collectors.partitioningBy(target -> target.getUntil() == null || !now.isBefore(target.getUntil())));
            if (ended.get(true).isEmpty()) {
                return;
            }
            ended.get(true).forEach(target -> cut.addAll(connectionsToClose(tgArn, target.getTarget(), tg)));
            tg.setDrainingTargets(new ArrayList<>(ended.get(false)));
        }
        persistRegion(targetGroups, region);
        cut.forEach(ElbV2TargetDrains.Connection::close);
    }

    /**
     * Times again the drains a restart found in {@code tg}. Nothing is open to their targets after a restart, so the
     * targets only wait out what is left of their delay, and a delay that ran out while Floci was stopped ends now.
     */
    private void resumeDrains(String region, TargetGroup tg) {
        Instant now = drains.now();
        List<Instant> ends;
        synchronized (tg) {
            ends = tg.getDrainingTargets().stream()
                    .map(target -> target.getUntil() == null ? now : target.getUntil())
                    .distinct()
                    .toList();
        }
        String tgArn = tg.getTargetGroupArn();
        for (Instant until : ends) {
            scheduleEndDrains(region, tgArn, until);
        }
    }

    /** Runs {@link #endDrains} for {@code tgArn} once {@code until} comes, in the target group's account. */
    private void scheduleEndDrains(String region, String tgArn, Instant until) {
        drains.at(until, () -> RequestScopes.runAs(AwsArnUtils.parse(tgArn).accountId(),
                () -> endDrains(region, tgArn)));
    }

    /**
     * What the load balancer closes once the delay of {@code target} has run out: what is open to it now, taken while
     * the target group is locked, so a request sent after a RegisterTargets names the target again is not among it.
     * An Application Load Balancer closes it; a Network Load Balancer only with
     * {@code deregistration_delay.connection_termination.enabled}, and otherwise leaves each connection to end by itself.
     */
    private List<ElbV2TargetDrains.Connection> connectionsToClose(String tgArn, TargetDescription target,
                                                                 TargetGroup tg) {
        boolean terminate = ElbV2DefaultAttributes.application(tg) || Boolean.parseBoolean(
                effectiveAttributes(tg).get(ElbV2DefaultAttributes.CONNECTION_TERMINATION));
        return terminate && drains != null ? drains.openTo(tgArn, target, tg) : List.of();
    }

    /** The group's attributes as DescribeTargetGroupAttributes reports them: those set, over AWS's defaults. */
    private static Map<String, String> effectiveAttributes(TargetGroup tg) {
        return ElbV2DefaultAttributes.merge(ElbV2DefaultAttributes.forTargetGroup(tg), tg.getAttributes());
    }

    public List<TargetHealth> describeTargetHealth(String region, String tgArn,
                                                     List<TargetDescription> filterTargets) {
        validateTargetPorts(filterTargets);
        TargetGroup tg = requireTargetGroup(region, tgArn);
        validateLambdaTargetPorts(tg, filterTargets);
        boolean hasFilterTargets = filterTargets != null && !filterTargets.isEmpty();
        List<TargetDescription> registered;
        List<TargetDescription> draining;
        synchronized (tg) {
            registered = List.copyOf(tg.getTargets());
            draining = tg.getDrainingTargets().stream().map(DrainingTarget::getTarget).toList();
        }
        List<TargetDescription> candidates = hasFilterTargets ? filterTargets
                : Stream.concat(registered.stream(), draining.stream()).toList();

        boolean isLambdaTg = "lambda".equals(tg.getTargetType());
        return candidates.stream().map(t -> {
            TargetHealth th = new TargetHealth();
            th.setTarget(t);
            if (isLambdaTg) {
                th.setHealthCheckPort("N/A");
                if (Boolean.FALSE.equals(tg.getHealthCheckEnabled())) {
                    th.setState("unavailable");
                    th.setReason("Target.HealthCheckDisabled");
                    th.setDescription("Health checks are disabled for the target group");
                } else {
                    th.setState("healthy");
                }
                return th;
            }
            int port = ElbV2HealthChecker.effectivePort(t, tg);
            th.setHealthCheckPort(String.valueOf(ElbV2HealthChecker.healthCheckPort(tg, port)));
            if (containsTarget(draining, t, tg)) {
                th.setState("draining");
                th.setReason("Target.DeregistrationInProgress");
                th.setDescription("Target deregistration is in progress");
                return th;
            }
            if (hasFilterTargets && !containsTarget(registered, t, tg)) {
                th.setState("unused");
                th.setReason("Target.NotRegistered");
                th.setDescription("Target is not registered to the target group");
                return th;
            }
            ElbV2HealthChecker.TargetHealthStatus health = healthChecker.getHealth(tgArn, t.getId(), port);
            th.setState(health.state());
            th.setReason(health.reason());
            th.setDescription(health.description());
            return th;
        }).collect(Collectors.toList());
    }

    /** As {@link ElbV2HealthChecker#failedForGroupInterval}, for a target of the target group {@code tgArn}. */
    public boolean targetFailedForGroupInterval(String region, String tgArn, TargetDescription target) {
        TargetGroup tg = requireTargetGroup(region, tgArn);
        return healthChecker.failedForGroupInterval(tgArn, tg, target.getId(),
                ElbV2HealthChecker.effectivePort(target, tg));
    }

    private static boolean containsTarget(List<TargetDescription> targets, TargetDescription candidate,
                                          TargetGroup targetGroup) {
        return targets.stream().anyMatch(target -> ElbV2HealthChecker.sameTarget(target, candidate, targetGroup));
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    /** Refuses the ARN of a load balancer, target group, listener, rule or trust store that is not there. */
    public void requireTaggable(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parseOrThrow(arn, () -> new AwsException("ValidationError",
                "'" + arn + "' must be in ARN format", 400));
        String region = parsed.region();
        switch (parsed.resource().split("/", 2)[0]) {
            case "targetgroup" -> requireTargetGroup(region, arn);
            case "listener" -> requireListener(region, arn);
            case "listener-rule" -> requireRule(region, arn);
            case "truststore" -> requireTrustStores().require(region, arn);
            default -> {
                if (!loadBalancers.getOrDefault(region, Map.of()).containsKey(arn)) {
                    throw ElbV2NotFound.loadBalancers();
                }
            }
        }
    }

    /**
     * Gives each resource a new map holding its tags and {@code newTags}. Tag calls run one at a time, so two of them
     * never lose one's tags, and a lookup reads one whole set.
     */
    public synchronized void addTags(List<String> resourceArns, Map<String, String> newTags) {
        for (String arn : resourceArns) {
            Map<String, String> merged = new LinkedHashMap<>(tags.getOrDefault(arn, Map.of()));
            merged.putAll(newTags);
            tags.put(arn, merged);
        }
    }

    /** Gives each resource holding tags a new map without {@code tagKeys}, one tag call at a time. */
    public synchronized void removeTags(List<String> resourceArns, List<String> tagKeys) {
        for (String arn : resourceArns) {
            Map<String, String> resourceTags = tags.get(arn);
            if (resourceTags != null) {
                Map<String, String> remaining = new LinkedHashMap<>(resourceTags);
                tagKeys.forEach(remaining::remove);
                tags.put(arn, remaining);
            }
        }
    }

    /**
     * The tags of the load balancer, target group, listener or rule whose ARN is {@code arn}, in {@code account}, read
     * in place under the ARN they are kept under, for IAM's lookup of stored tags. A resource's tags go with it when it
     * is deleted, so a deleted resource's ARN reads none.
     */
    public Map<String, String> tagsInAccount(String account, String arn) {
        if (tagStore == null) {
            return tags.getOrDefault(arn, Map.of());
        }
        return AccountAwareStorageBackend.readInAccount(tagStore, account, arn).orElse(Map.of());
    }

    public Map<String, Map<String, String>> describeTags(List<String> resourceArns) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String arn : resourceArns) {
            result.put(arn, tags.getOrDefault(arn, Map.of()));
        }
        return result;
    }

    // ── Trust stores ──────────────────────────────────────────────────────────

    /** Creates a trust store of the certificates in {@code bundle}, read from S3 for the caller. */
    public TrustStore createTrustStore(String region, String name, String bundle, Map<String, String> initialTags) {
        TrustStore created = trustStores.create(region, name, bundle);
        if (!initialTags.isEmpty()) {
            addTags(List.of(created.trustStoreArn()), initialTags);
        }
        return created;
    }

    public void deleteTrustStore(String region, String arn) {
        trustStores.delete(region, arn, () -> {
            if (!trustStoreListeners(region, arn).isEmpty()) {
                throw new AwsException("TrustStoreInUse", "The specified trust store is currently in use.", 400);
            }
        });
        tags.remove(arn);
    }

    /** The ARNs of the listeners that check client certificates against the trust store. */
    public List<String> trustStoreListeners(String region, String arn) {
        return listeners.getOrDefault(region, Map.of()).values().stream()
                .filter(listener -> listener.getMutualAuthentication() != null
                        && arn.equals(listener.getMutualAuthentication().trustStoreArn()))
                .map(Listener::getListenerArn).sorted().toList();
    }

    private <T> T trustStoreHeld(String region, MutualAuthentication settings, Supplier<T> action) {
        return settings == null || settings.trustStoreArn() == null ? action.get()
                : requireTrustStores().held(region, settings.trustStoreArn(), action);
    }

    private ElbV2TrustStores requireTrustStores() {
        if (trustStores == null) {
            throw new AwsException("TrustStoreNotFound", "The specified trust store does not exist.", 400);
        }
        return trustStores;
    }

    /**
     * What a listener of {@code protocol} keeps of the settings a request gives it, null for one that serves no
     * certificate. Only {@code verify} uses more than the mode, so another mode keeps no more.
     */
    private MutualAuthentication mutualAuthenticationOf(String region, String protocol, MutualAuthentication requested) {
        if (requested == null) {
            return null;
        }
        String mode = requested.mode() == null ? MutualAuthentication.OFF : requested.mode();
        requireOneOf("mode", mode, List.of(MutualAuthentication.OFF, MutualAuthentication.PASSTHROUGH,
                MutualAuthentication.VERIFY));
        List<ClientCertificateIdentityFilter> filters = requested.clientCertificateIdentityFilters() == null
                || requested.clientCertificateIdentityFilters().isEmpty() ? null
                : List.copyOf(requested.clientCertificateIdentityFilters());
        boolean network = "TLS".equalsIgnoreCase(protocol);
        if (!servesCertificates(protocol)) {
            if (!MutualAuthentication.OFF.equals(mode)) {
                throw invalidMutualAuthentication("Mutual authentication requires an HTTPS or a TLS listener.");
            }
            return null;
        }
        if (network && MutualAuthentication.PASSTHROUGH.equals(mode)) {
            throw invalidMutualAuthentication("The mutual authentication mode of a TLS listener must be off or verify.");
        }
        if (filters != null && !(network && MutualAuthentication.VERIFY.equals(mode))) {
            throw invalidMutualAuthentication(
                    "Client certificate identity filters require a TLS listener with the mode verify.");
        }
        if (!MutualAuthentication.VERIFY.equals(mode)) {
            return MutualAuthentication.of(mode);
        }
        if (requested.trustStoreArn() == null || requested.trustStoreArn().isBlank()) {
            throw invalidMutualAuthentication("The mutual authentication mode verify requires a trust store.");
        }
        String advertise = requested.advertiseTrustStoreCaNames() == null ? MutualAuthentication.OFF
                : requested.advertiseTrustStoreCaNames();
        requireOneOf("advertiseTrustStoreCaNames", advertise,
                List.of(MutualAuthentication.ON, MutualAuthentication.OFF));
        requireIdentityFilters(filters);
        requireTrustStores().require(region, requested.trustStoreArn());
        return new MutualAuthentication(mode, requested.trustStoreArn(), requested.ignoresExpiry(), advertise, filters);
    }

    private static void requireIdentityFilters(List<ClientCertificateIdentityFilter> filters) {
        if (filters == null) {
            return;
        }
        if (filters.size() > MAX_IDENTITY_FILTERS) {
            throw new AwsException("ValidationError",
                    "A listener can have up to 100 client certificate identity filters.", 400);
        }
        for (ClientCertificateIdentityFilter filter : filters) {
            requireOneOf("field", filter.field(), List.of("subject-cn", "subject-ou", "san-dns", "san-uri"));
            requireOneOf("action", filter.action(), List.of("accept"));
            requireOneOf("matchType", filter.matchType(), List.of("exact", "prefix"));
            if (filter.value() == null || filter.value().isEmpty()
                    || filter.value().length() > MAX_IDENTITY_FILTER_VALUE_LENGTH) {
                throw new AwsException("ValidationError",
                        "The value of a client certificate identity filter must have 1 to 256 characters.", 400);
            }
        }
    }

    private static void requireOneOf(String member, String value, List<String> allowed) {
        if (value == null || !allowed.contains(value)) {
            throw new AwsException("ValidationError", "The value of " + member + " must be one of "
                    + String.join(", ", allowed) + ".", 400);
        }
    }

    private static AwsException invalidMutualAuthentication(String message) {
        return new AwsException("InvalidConfigurationRequest", message, 400);
    }

    // ── Listener Certificates ─────────────────────────────────────────────────

    @Override
    public List<Reference> serverCertificateReferences() {
        List<Reference> references = new ArrayList<>();
        for (Map<String, Listener> regionListeners : listeners.values()) {
            for (Listener listener : regionListeners.values()) {
                for (String certificate : listener.servedCertificates()) {
                    references.add(new Reference(certificate, "listener " + listener.getListenerArn()));
                }
            }
        }
        return references;
    }

    /**
     * The certificate list as the add leaves it, which is what the operation answers with: "the
     * certificates in the certificate list", rather than the certificates the call named.
     *
     * <p>The reference's member says one certificate per call, and the Application Load Balancers
     * guide adds three in one call of its own, so a list is taken.
     */
    public List<String> addListenerCertificates(String region, String listenerArn, List<String> certArns) {
        Listener initial = requireListener(region, listenerArn);
        requireCertificates(region, initial.getProtocol(), certArns);
        return changeListenerCertificates(region, listenerArn, certArns, false);
    }

    public void removeListenerCertificates(String region, String listenerArn, List<String> certArns) {
        changeListenerCertificates(region, listenerArn, certArns, true);
    }

    private List<String> changeListenerCertificates(String region, String listenerArn,
                                                    List<String> requested, boolean remove) {
        while (true) {
            Listener listener = requireListener(region, listenerArn);
            LoadBalancer lb = requireLoadBalancer(region, listener.getLoadBalancerArn());
            ListenerState expected = listenerState(listener, lb);
            List<String> certificates = new ArrayList<>(expected.certificateList());
            boolean namesTheDefault = remove && expected.defaultCertificate() != null
                    && requested.contains(expected.defaultCertificate());
            if (remove) {
                if (servesCertificates(expected.protocol()) && namesTheDefault) {
                    throw new AwsException("OperationNotPermitted",
                            "Default certificate cannot be removed", 400);
                }
                certificates.removeAll(requested);
            } else {
                if (!validateExistingListener(region, expected, lb,
                        () -> requireCertificates(region, expected.protocol(), requested))) {
                    continue;
                }
                for (String arn : requested) {
                    if (!certificates.contains(arn)) {
                        certificates.add(arn);
                    }
                }
                requireCertificateQuota(region, expected, certificates);
            }
            Listener prospective = prospectiveListener(expected, null, null, null, certificates);
            if (namesTheDefault) {
                prospective.setDefaultCertificate(null);
            }
            if (publishExistingListener(prospective, region, expected, lb, () -> {
                if (!remove) {
                    requireCertificates(region, expected.protocol(), requested);
                    requireCertificateQuota(region, expected, certificates);
                }
            }, () -> {
                synchronized (lb) {
                    requireCanonicalLoadBalancer(region, lb);
                    if (!isCurrentListener(region, expected)) {
                        return false;
                    }
                    if (!remove) {
                        // The ceiling belongs to the load balancer rather than to the listener, so
                        // it is counted here as well, under the lock every certificate write takes:
                        // two adds on sibling listeners would otherwise each count the other's list
                        // as it was before the other wrote and pass the ceiling together.
                        requireCertificateQuota(region, expected, certificates);
                    }
                    listener.setCertificateList(certificates);
                    if (namesTheDefault) {
                        // Only a listener of a protocol the member does not describe reaches here,
                        // the throw above refusing the removal otherwise, and it keeps the
                        // behaviour this service had before the default was held apart.
                        listener.setDefaultCertificate(null);
                    }
                    persistRegion(listeners, region);
                    return true;
                }
            })) {
                return certificates;
            }
        }
    }

    /**
     * The quota the reference publishes is per load balancer and excludes the default certificates,
     * so a listener's own default is not counted where its certificate list holds it as well, and
     * the listeners of one load balancer share the ceiling. The default the count is taken against
     * is the one the write leaves behind rather than the one the listener holds now, since
     * replacing a default the certificate list also holds starts counting it. The number in hand is
     * the Application Load Balancer one; a TLS listener on a Network Load Balancer is held to the
     * same ceiling, which is Floci's reading rather than a sentence of its own.
     */
    private void requireCertificateQuota(String region, ListenerState expected, List<String> certificateList) {
        requireCertificateQuota(region, expected, expected.defaultCertificate(), certificateList);
    }

    private void requireCertificateQuota(String region, ListenerState expected, String defaultCertificate,
                                         List<String> certificateList) {
        String loadBalancerArn = expected.listener().getLoadBalancerArn();
        String listenerArn = expected.listener().getListenerArn();
        int held = countedCertificates(defaultCertificate, certificateList);
        for (Listener other : listeners.getOrDefault(region, Map.of()).values()) {
            if (loadBalancerArn.equals(other.getLoadBalancerArn())
                    && !listenerArn.equals(other.getListenerArn())) {
                held += countedCertificates(other.getDefaultCertificate(), other.getCertificateList());
            }
        }
        if (held > CERTIFICATES_PER_LOAD_BALANCER) {
            throw new AwsException("TooManyCertificates",
                    "The maximum number of certificates has been reached", 400);
        }
    }

    private static int countedCertificates(String defaultCertificate, List<String> certificateList) {
        return (int) certificateList.stream().filter(arn -> !arn.equals(defaultCertificate)).count();
    }

    /**
     * The default certificate and then the certificate list, a default the list holds as well
     * named twice, "once with IsDefault set to true and once with IsDefault set to false".
     */
    public List<ListenerCertificate> describeListenerCertificates(String region, String listenerArn) {
        Listener listener = requireListed(region, listenerArn);
        List<ListenerCertificate> certificates = new ArrayList<>();
        if (listener.getDefaultCertificate() != null) {
            certificates.add(new ListenerCertificate(listener.getDefaultCertificate(), true));
        }
        for (String certificate : listener.getCertificateList()) {
            certificates.add(new ListenerCertificate(certificate, false));
        }
        return certificates;
    }

    /** A certificate {@code DescribeListenerCertificates} names, and the part it plays. */
    public record ListenerCertificate(String certificateArn, boolean isDefault) {}

    /** For a list that takes one certificate, whose operations answer it with codes of their own. */
    static String tooManyCertificates(List<String> certificates) {
        return "Up to '1' certificate ARNs can be specified, but '" + certificates.size() + "' were specified";
    }

    private static void requireOneDefaultCertificate(List<String> certificates) {
        if (certificates != null && certificates.size() > 1) {
            throw new AwsException("TooManyCertificates", tooManyCertificates(certificates), 400);
        }
    }

    private static String defaultCertificateOf(List<String> certificates) {
        return certificates == null || certificates.isEmpty() ? null : certificates.getFirst();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private record ListenerState(Listener listener, Integer port, String protocol,
                                 String defaultCertificate, List<String> certificateList,
                                 List<String> certificates, MutualAuthentication mutualAuthentication) {}

    private static ListenerState listenerState(Listener listener) {
        return new ListenerState(listener, listener.getPort(), listener.getProtocol(),
                listener.getDefaultCertificate(), new ArrayList<>(listener.getCertificateList()),
                listener.servedCertificates(), listener.getMutualAuthentication());
    }

    private static ListenerState listenerState(Listener listener, LoadBalancer lb) {
        synchronized (lb) {
            return listenerState(listener);
        }
    }

    private boolean isCurrentListener(String region, ListenerState expected) {
        Listener current = listeners.getOrDefault(region, Map.of()).get(expected.listener().getListenerArn());
        return current == expected.listener() && Objects.equals(current.getPort(), expected.port())
                && Objects.equals(current.getProtocol(), expected.protocol())
                && Objects.equals(current.getDefaultCertificate(), expected.defaultCertificate())
                && Objects.equals(current.getMutualAuthentication(), expected.mutualAuthentication())
                && current.getCertificateList().equals(expected.certificateList());
    }

    private static Listener prospectiveListener(ListenerState expected, String protocol, Integer port,
                                                String defaultCertificate, List<String> certificateList) {
        Listener prospective = new Listener();
        prospective.setListenerArn(expected.listener().getListenerArn());
        prospective.setLoadBalancerArn(expected.listener().getLoadBalancerArn());
        prospective.setPort(port != null ? port : expected.port());
        prospective.setProtocol(protocol != null ? protocol : expected.protocol());
        if (!clearsSecuritySettings(expected.protocol(), protocol)) {
            prospective.setDefaultCertificate(defaultCertificate != null ? defaultCertificate
                    : expected.defaultCertificate());
            prospective.setCertificateList(new ArrayList<>(certificateList != null ? certificateList
                    : expected.certificateList()));
            prospective.setMutualAuthentication(expected.mutualAuthentication());
        }
        return prospective;
    }

    private static boolean clearsSecuritySettings(String currentProtocol, String newProtocol) {
        return ("HTTPS".equalsIgnoreCase(currentProtocol) && "HTTP".equalsIgnoreCase(newProtocol))
                || ("TLS".equalsIgnoreCase(currentProtocol) && "TCP".equalsIgnoreCase(newProtocol));
    }

    private static void requireListenerProtocolTransition(String currentProtocol, String newProtocol,
                                                          String sslPolicy, List<String> certificates) {
        boolean requiresSecuritySettings =
                ("HTTP".equalsIgnoreCase(currentProtocol) && "HTTPS".equalsIgnoreCase(newProtocol))
                || ("TCP".equalsIgnoreCase(currentProtocol) && "TLS".equalsIgnoreCase(newProtocol));
        if (!requiresSecuritySettings) {
            return;
        }
        if (certificates == null || certificates.isEmpty()) {
            throw new AwsException("InvalidConfigurationRequest",
                    "A default certificate is required when changing the listener protocol to " + newProtocol + ".", 400);
        }
        if (sslPolicy == null) {
            throw new AwsException("InvalidConfigurationRequest",
                    "An SSL policy is required when changing the listener protocol to " + newProtocol + ".", 400);
        }
    }

    private void requireCanonicalLoadBalancer(String region, LoadBalancer lb) {
        if (loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) != lb) {
            throw ElbV2NotFound.loadBalancer(lb.getLoadBalancerArn());
        }
    }

    private static void requireAvailableListenerPort(Map<String, Listener> regionListeners, String lbArn,
                                                     String listenerArn, Integer port) {
        if (regionListeners.values().stream().anyMatch(listener -> lbArn.equals(listener.getLoadBalancerArn())
                && !listenerArn.equals(listener.getListenerArn()) && Objects.equals(listener.getPort(), port))) {
            throw duplicateListener(lbArn);
        }
    }

    private static AwsException duplicateListener(String lbArn) {
        return new AwsException("DuplicateListener",
                "A listener already exists on this port for this load balancer '" + lbArn + "'", 400);
    }

    /** @param present how many listeners the load balancer has */
    private static void requireRoomForListener(String lbArn, int present) {
        if (present >= LISTENERS_PER_LOAD_BALANCER) {
            throw new AwsException("TooManyListeners",
                    "The maximum number of listeners on load balancer '" + lbArn + "' has been reached", 400);
        }
    }

    /** What a repeated CreateListener must ask for again to be answered with the listener there is. */
    private static List<Object> createSettings(Listener listener) {
        return Arrays.asList(listener.getProtocol(), listener.getPort(), listener.getSslPolicy(),
                listener.getDefaultCertificate(), JsonMapper.shared().valueToTree(listener.getDefaultActions()),
                listener.getAlpnPolicy(), listener.getMutualAuthentication());
    }

    private static void requireGatewayListenerSettings(LoadBalancer loadBalancer, String protocol, Integer port) {
        if (port != null && "gateway".equals(loadBalancer.getType())) {
            throw new AwsException("ValidationError", "A port cannot be specified for gateway listeners", 400);
        }
        if (protocol != null && "gateway".equals(loadBalancer.getType())) {
            throw new AwsException("ValidationError", "A protocol cannot be specified for gateway listeners", 400);
        }
    }

    /** The member is for HTTPS and TLS listeners: what AWS says of one for another listener isn't known. */
    private static void requireSslPolicy(String protocol, String sslPolicy) {
        if (sslPolicy != null && servesCertificates(protocol)) {
            ElbV2SslPolicies.requirePresent(sslPolicy);
        }
    }

    private static void requireSecureForAlpn(String protocol, List<String> alpnPolicy) {
        if (alpnPolicy != null && !alpnPolicy.isEmpty() && !servesCertificates(protocol)) {
            throw new AwsException("ValidationError", "ALPN policy cannot be set for non secure listeners", 400);
        }
    }

    private void requireCompatibleListenerProtocol(String listenerArn, Integer port, String protocol) {
        if (port == null) {
            return;
        }
        try {
            dataPlane.requireCompatibleListenerProtocol(listenerArn, port, protocol);
        } catch (ElbV2DataPlane.IncompatibleListenerProtocolException conflict) {
            throw new ListenerProtocolConflict(conflict);
        }
    }

    private boolean publishListener(Listener prospective, String region, Integer previousPort,
                                    BooleanSupplier publication, Function<Supplier<Boolean>, Boolean> admission) {
        try {
            return dataPlane.publishListener(prospective, region, previousPort, publication,
                    () -> getListenerRules(region, prospective.getListenerArn()), admission);
        } catch (ElbV2DataPlane.IncompatibleListenerProtocolException conflict) {
            throw new ListenerProtocolConflict(conflict);
        }
    }

    private void awaitPort(Integer port) {
        if (port != null) {
            dataPlane.awaitPort(port);
        }
    }

    private static final class ListenerProtocolConflict extends AwsException {
        private ListenerProtocolConflict(ElbV2DataPlane.IncompatibleListenerProtocolException conflict) {
            super("InvalidConfigurationRequest", conflict.getMessage(), 400);
        }
    }

    private boolean staleListenerPreparation(String region, ListenerState expected, LoadBalancer lb,
                                             AwsException failure) {
        if (!(failure instanceof ListenerProtocolConflict) && !"CertificateNotFound".equals(failure.getErrorCode())) {
            return false;
        }
        synchronized (lb) {
            return !isCurrentListener(region, expected)
                    || loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) != lb;
        }
    }

    private boolean validateExistingListener(String region, ListenerState expected, LoadBalancer lb,
                                             Runnable validation) {
        try {
            validation.run();
            return true;
        } catch (AwsException failure) {
            if (staleListenerPreparation(region, expected, lb, failure)) {
                return false;
            }
            throw failure;
        }
    }

    private boolean publishExistingListener(Listener prospective, String region, ListenerState expected,
                                            LoadBalancer lb, Runnable referenceValidation, BooleanSupplier publication) {
        // A trust store it has already cannot be deleted; only a new one must still be there.
        MutualAuthentication changed = Objects.equals(prospective.getMutualAuthentication(),
                expected.mutualAuthentication()) ? null : prospective.getMutualAuthentication();
        try {
            return publishListener(prospective, region, expected.port(), publication,
                    operation -> trustStoreHeld(region, changed, () -> supplyCertificatesHeld(
                            prospective.servedCertificates(), () -> {
                        synchronized (lb) {
                            if (!isCurrentListener(region, expected)
                                    || loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) != lb) {
                                return false;
                            }
                        }
                        referenceValidation.run();
                        requirePublishedCertificates(region, prospective.getProtocol(), prospective.servedCertificates());
                        return operation.get();
                    })));
        } catch (AwsException failure) {
            if (staleListenerPreparation(region, expected, lb, failure)) {
                return false;
            }
            throw failure;
        }
    }

    private void restoreListener(String region, String listenerArn) {
        while (true) {
            Listener listener = listeners.getOrDefault(region, Map.of()).get(listenerArn);
            if (listener == null) {
                return;
            }
            LoadBalancer lb = loadBalancerOf(region, listener);
            if (lb == null) {
                return;
            }
            ListenerState expected = listenerState(listener, lb);
            if (publishExistingListener(prospectiveListener(expected, null, null, null, null), region, expected, lb,
                    () -> { }, () -> {
                synchronized (lb) {
                    return loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) == lb
                            && isCurrentListener(region, expected);
                }
            })) {
                return;
            }
        }
    }

    private void requirePublishedCertificates(String region, String protocol, List<String> certificateArns) {
        if (servesCertificates(protocol) && (certificateArns == null || certificateArns.isEmpty())) {
            throw new AwsException("InvalidConfigurationRequest", "HTTPS".equalsIgnoreCase(protocol)
                    ? "An HTTPS listener requires a default certificate." : ONE_CERTIFICATE_REQUIRED, 400);
        }
        if (certificateResolver != null && certificateArns != null && servesCertificates(protocol)) {
            for (String arn : certificateArns) {
                if (arn != null && AwsArnUtils.isArn(arn) && "acm".equals(AwsArnUtils.parse(arn).service())
                        && !certificateResolver.isUsableAcmCertificate(region, arn)) {
                    throw new AwsException("CertificateNotFound", "The specified certificate is not available for use.", 400);
                }
            }
        }
    }

    /**
     * Refuses a certificate the account does not have. {@code CertificateNotFound} is modeled on
     * {@code CreateListener}, {@code ModifyListener} and {@code AddListenerCertificates} alone,
     * and the reference gives it one sentence, so that sentence is the message rather than one
     * naming the ARN.
     *
     * <p>Only for the listener types the member belongs to. The reference marks {@code
     * Certificates} "[HTTPS and TLS listeners]" and the user guide scopes the certificate list to
     * an HTTPS listener, so a certificate on a listener of any other protocol is a configuration
     * AWS does not describe, and what it answers there is not {@code CertificateNotFound} on any
     * evidence here. Such a request keeps the behaviour it had rather than being refused with a
     * code read off the wrong case.
     *
     * <p>A blank entry is refused like any other. {@code Certificates} is a list of the
     * certificates the listener serves, and an empty value in it names one no better than a value
     * that is no ARN at all, so letting it through would store a certificate the listener cannot
     * serve.
     */
    private void requireCertificates(String region, String protocol,
                                     List<String> certificateArns) {
        if (certificateResolver == null || certificateArns == null || !servesCertificates(protocol)) {
            return;
        }
        for (String certificateArn : certificateArns) {
            if (certificateArn == null || certificateArn.isBlank()
                    || !certificateResolver.exists(region, certificateArn)) {
                throw new AwsException("CertificateNotFound",
                        "The specified certificate does not exist.", 400);
            }
        }
    }

    private void requireListenerCertificates(String region, String protocol, List<String> certificateArns) {
        requireCertificates(region, protocol, certificateArns);
        requirePublishedCertificates(region, protocol, certificateArns);
    }

    /** The listener protocols a certificate belongs to, per the reference's own bracket. */
    static boolean servesCertificates(String protocol) {
        return "HTTPS".equalsIgnoreCase(protocol) || "TLS".equalsIgnoreCase(protocol);
    }

    private <T> T supplyCertificatesHeld(List<String> certificateArns, Supplier<T> action) {
        return certificateResolver == null ? action.get() : certificateResolver.supplyWhileHeld(certificateArns, action);
    }

    public List<CertificateReference> acmCertificateReferences() {
        List<CertificateReference> references = new ArrayList<>();
        for (Map<String, Listener> regionListeners : listeners.values()) {
            for (Listener listener : regionListeners.values()) {
                for (String certificateArn : listener.servedCertificates()) {
                    references.add(new CertificateReference(certificateArn, listener.getLoadBalancerArn()));
                }
            }
        }
        return references;
    }

    public void certificateReimported(String certificateArn, String region) {
        for (Listener listener : listeners.getOrDefault(region, Map.of()).values()) {
            if (listener.servedCertificates().contains(certificateArn)) {
                try {
                    restoreListener(region, listener.getListenerArn());
                } catch (RuntimeException failure) {
                    LOG.warnv("ELBv2 certificate refresh for listener {0} failed ({1}: {2}); its configuration is retained",
                            listener.getListenerArn(), failure.getClass().getSimpleName(), failure.getMessage());
                }
            }
        }
    }

    private LoadBalancer requireLoadBalancer(String region, String arn) {
        LoadBalancer lb = loadBalancers.getOrDefault(region, Map.of()).get(arn);
        if (lb == null) {
            throw ElbV2NotFound.loadBalancer(arn);
        }
        return lb;
    }

    private List<AvailabilityZone> resolveAvailabilityZones(String region, List<String> subnetIds) {
        if (subnetIds == null || subnetIds.isEmpty()) {
            return new ArrayList<>();
        }

        Map<String, Subnet> subnetsById = resolveSubnetsById(region, subnetIds);
        List<AvailabilityZone> availabilityZones = new ArrayList<>();
        for (String subnetId : subnetIds) {
            Subnet subnet = subnetsById.get(subnetId);
            AvailabilityZone availabilityZone = new AvailabilityZone();
            availabilityZone.setSubnetId(subnet.getSubnetId());
            availabilityZone.setZoneName(subnet.getAvailabilityZone());
            availabilityZones.add(availabilityZone);
        }
        return availabilityZones;
    }

    private String resolveSubnetVpcId(String region, String lbType, List<String> subnetIds) {
        return resolveSubnetVpcId(region, lbType, subnetIds, false);
    }

    private String resolveSubnetVpcId(String region, String lbType, List<String> subnetIds,
                                      boolean restoreSnapshot) {
        if (subnetIds == null || subnetIds.isEmpty()) {
            return null;
        }

        Map<String, Subnet> subnetsById = resolveSubnetsById(region, subnetIds);

        if ("application".equals(lbType)) {
            long distinctAvailabilityZones = subnetIds.stream()
                    .map(subnetsById::get)
                    .map(Subnet::getAvailabilityZone)
                    .distinct()
                    .count();
            if (distinctAvailabilityZones < minimumAlbZones(region)) {
                throw new AwsException("InvalidConfigurationRequest",
                        "Application Load Balancers must be attached to subnets in at least two Availability Zones.", 400);
            }
            if (!restoreSnapshot && distinctAvailabilityZones < subnetIds.size()) {
                throw new AwsException("InvalidConfigurationRequest",
                        "A load balancer cannot be attached to multiple subnets in the same Availability Zone", 400);
            }
        }

        Set<String> vpcIds = subnetIds.stream()
                .map(subnetsById::get)
                .map(Subnet::getVpcId)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        if (vpcIds.size() > 1) {
            throw new AwsException("InvalidConfigurationRequest",
                    "All subnets must belong to the same VPC.", 400);
        }

        return vpcIds.iterator().next();
    }

    /**
     * Refuses a group that does not exist, or that the load balancer's VPC cannot use, as AWS does with the same error.
     * An id of another form than EC2's gets the code AWS gives for it, with the text of EC2. A load balancer an
     * earlier Floci version saved without a VPC takes any group that exists.
     */
    private void requireSecurityGroups(String region, String vpcId, List<String> groupIds) {
        if (groupIds == null || groupIds.isEmpty()) {
            return;
        }
        Map<String, SecurityGroup> found = ec2Service.describeSecurityGroups(region, groupIds, List.of(), Map.of())
                .stream().collect(Collectors.toMap(SecurityGroup::getGroupId, group -> group, (left, right) -> left));
        for (String groupId : groupIds) {
            if (!found.containsKey(groupId) && !SECURITY_GROUP_ID.matcher(groupId).matches()) {
                throw new AwsException("InvalidSecurityGroup",
                        "The security-group ID '" + groupId + "' is malformed", 400);
            }
        }
        if (!groupIds.stream().map(found::get)
                .allMatch(group -> group != null && (vpcId == null || group.usableIn(vpcId)))) {
            throw new AwsException("InvalidConfigurationRequest", "One or more security groups are invalid", 400);
        }
    }

    /**
     * The subnets a load balancer may be put in: the caller's own, and those another account shares with it. What a
     * load balancer has in a subnet whose share has ended keeps working, and a change that names the subnet again is
     * refused as one that does not exist.
     */
    private Map<String, Subnet> resolveSubnetsById(String region, List<String> subnetIds) {
        List<Subnet> subnets = ec2Service.describeSubnetsForNewResources(region, subnetIds);
        Map<String, Subnet> subnetsById = subnets.stream()
                .collect(Collectors.toMap(Subnet::getSubnetId, subnet -> subnet, (left, right) -> left));

        for (String subnetId : subnetIds) {
            if (!subnetsById.containsKey(subnetId)) {
                throw new AwsException("SubnetNotFound",
                        "The subnet ID '" + subnetId + "' does not exist", 400);
            }
        }
        return subnetsById;
    }

    /** Every forward action names a target group, in {@code TargetGroupArn} or {@code ForwardConfig}, that exists. */
    private void requireForwardTargetGroups(String region, List<Action> actions) {
        for (Action action : actions == null ? List.<Action>of() : actions) {
            if (!"forward".equals(action.getType())) {
                continue;
            }
            List<String> arns = targetGroupArnsOf(action).toList();
            if (arns.isEmpty()) {
                throw new AwsException("ValidationError", "A target group ARN must be specified", 400);
            }
            for (String arn : arns) {
                if (!AwsArnUtils.isArnFor(arn, "elasticloadbalancing", "targetgroup")
                        || !TARGET_GROUP_RESOURCE.matcher(AwsArnUtils.parse(arn).resource()).matches()) {
                    throw new AwsException("ValidationError", "'" + arn + "' is not a valid target group ARN", 400);
                }
                requireTargetGroup(region, arn);
            }
        }
    }

    private static Stream<String> targetGroupArnsOf(Action action) {
        return Stream.concat(Stream.ofNullable(action.getTargetGroupArn()),
                action.getTargetGroups().stream().map(Action.TargetGroupTuple::getTargetGroupArn));
    }

    /** @param actions checked by {@link #requireForwardTargetGroups} */
    private void requireCompatibleTargetGroups(String region, List<Action> actions, String listenerProtocol) {
        String incompatible = (actions == null ? List.<Action>of() : actions).stream()
                .filter(action -> "forward".equals(action.getType()))
                .flatMap(ElbV2Service::targetGroupArnsOf).distinct()
                .filter(arn -> !ElbV2ActionRules.forwards(listenerProtocol,
                        requireTargetGroup(region, arn).getProtocol()))
                .collect(Collectors.joining(", "));
        if (!incompatible.isEmpty()) {
            throw new AwsException("IncompatibleProtocols", "The listener and the following target groups have "
                    + "incompatible protocols: " + incompatible, 400);
        }
    }

    /**
     * An HTTP listener cannot forward to a target group whose protocol version is HTTP2 or GRPC: "The only supported
     * listener protocol is HTTPS".
     */
    private void requireListenerProtocolVersion(String region, String protocol, List<Action> actions) {
        if (actions == null || (protocol != null && !"HTTP".equalsIgnoreCase(protocol))) {
            return;
        }
        for (Action action : actions) {
            Stream.concat(Stream.ofNullable(action.getTargetGroupArn()),
                            action.getTargetGroups().stream().map(Action.TargetGroupTuple::getTargetGroupArn))
                    .map(arn -> getTargetGroup(region, arn))
                    .filter(group -> group != null && ElbV2ProtocolVersions.sendsHttp2(group))
                    .findFirst()
                    .ifPresent(group -> {
                        throw new AwsException("InvalidLoadBalancerAction", "Listener protocol 'HTTP' is not supported "
                                + "with a target group with the protocol-version '" + group.getProtocolVersion() + "'",
                                400);
                    });
        }
    }

    /**
     * What a change to {@code listener} would leave it forwarding to must suit its protocol after the change: its
     * default actions and, when the protocol changes, each of its rules. Actions the change repeats, as a stack's
     * update does, are not checked again while the protocol stays. Runs under the load balancer's monitor, as
     * the same check of CreateRule and ModifyRule does, so neither misses what the other is changing. AWS documents
     * the refusal for the actions a call gives; that it holds for the rules a listener already has is Floci's reading.
     */
    private void requireListenerProtocolVersions(String region, Listener listener, String protocol,
                                                 List<Action> defaultActions) {
        boolean changesProtocol = protocol != null && !protocol.equals(listener.getProtocol());
        String effective = protocol != null ? protocol : listener.getProtocol();
        if (changesProtocol || !repeats(defaultActions, listener.getDefaultActions())) {
            requireListenerProtocolVersion(region, effective,
                    defaultActions != null ? defaultActions : listener.getDefaultActions());
        }
        if (changesProtocol) {
            listenerToRules.getOrDefault(listener.getListenerArn(), List.of()).stream()
                    .map(arn -> rules.getOrDefault(region, Map.of()).get(arn))
                    .filter(rule -> rule != null && !rule.isDefault())
                    .forEach(rule -> requireListenerProtocolVersion(region, effective, rule.getActions()));
        }
    }

    /**
     * Records that the load balancer uses the target groups {@code actions} forward to, checked again with the record:
     * {@link #deleteTargetGroup} looks for a use and deletes under the same lock, so no action is left naming a group
     * deleted meanwhile. Runs under the load balancer's monitor before the change it is for, which a refusal prevents.
     */
    private void linkForwardTargetGroups(String region, List<Action> actions, String lbArn) {
        if (actions == null) {
            return;
        }
        synchronized (tgToLbs) {
            requireForwardTargetGroups(region, actions);
            actions.forEach(action -> linkTgToLb(action, lbArn));
        }
    }

    private TargetGroup requireTargetGroup(String region, String arn) {
        TargetGroup tg = targetGroups.getOrDefault(region, Map.of()).get(arn);
        if (tg == null) {
            throw ElbV2NotFound.targetGroup(arn);
        }
        return tg;
    }

    Listener requireListener(String region, String arn) {
        Listener l = listeners.getOrDefault(region, Map.of()).get(arn);
        if (l == null) {
            throw ElbV2NotFound.listener(arn);
        }
        return l;
    }

    /** As {@link #requireListener}, for a describe of what the listener has, whose refusal does not name the ARN. */
    private Listener requireListed(String region, String arn) {
        Listener listener = listeners.getOrDefault(region, Map.of()).get(arn);
        if (listener == null) {
            throw ElbV2NotFound.listeners();
        }
        return listener;
    }

    Rule requireRule(String region, String arn) {
        Rule r = rules.getOrDefault(region, Map.of()).get(arn);
        if (r == null) {
            throw ElbV2NotFound.rule(arn);
        }
        return r;
    }

    public TargetGroup getTargetGroup(String region, String arn) {
        return targetGroups.getOrDefault(region, Map.of()).get(arn);
    }

    public TargetGroup getTargetGroupByName(String region, String name) {
        return targetGroups.getOrDefault(region, Map.of()).values().stream()
                .filter(tg -> tg.getTargetGroupName().equals(name))
                .findFirst()
                .orElse(null);
    }

    public void shiftListenerForward(String region, String listenerArn,
                                     String blueTgArn, String greenTgArn, int greenWeightPct) {
        Rule defaultRule = listenerToRules.getOrDefault(listenerArn, List.of()).stream()
                .map(arn -> rules.getOrDefault(region, Map.of()).get(arn))
                .filter(r -> r != null && r.isDefault())
                .findFirst()
                .orElse(null);
        if (defaultRule == null) {
            return;
        }
        Action action = new Action();
        action.setType("forward");
        if (greenWeightPct >= 100) {
            action.setTargetGroupArn(greenTgArn);
        } else {
            Action.TargetGroupTuple blueTuple = new Action.TargetGroupTuple();
            blueTuple.setTargetGroupArn(blueTgArn);
            blueTuple.setWeight(100 - greenWeightPct);
            Action.TargetGroupTuple greenTuple = new Action.TargetGroupTuple();
            greenTuple.setTargetGroupArn(greenTgArn);
            greenTuple.setWeight(greenWeightPct);
            action.setTargetGroups(List.of(blueTuple, greenTuple));
        }
        defaultRule.setActions(new ArrayList<>(List.of(action)));
        Listener listener = listeners.getOrDefault(region, Map.of()).get(listenerArn);
        if (listener != null) {
            // The listener answers with the same default action as its default rule, and the
            // target groups it now forwards to are in use; the ones it left are not.
            listener.setDefaultActions(new ArrayList<>(List.of(action)));
            linkTgToLb(action, listener.getLoadBalancerArn());
            unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
            persistRegion(listeners, region);
        }
        persistRegion(rules, region);
        dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
    }

    private List<Rule> getListenerRules(String region, String listenerArn) {
        Map<String, Rule> regionRules = rules.getOrDefault(region, Map.of());
        return listenerToRules.getOrDefault(listenerArn, List.of()).stream()
                .map(regionRules::get)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingInt(r -> {
                    if ("default".equals(r.getPriority())) return Integer.MAX_VALUE;
                    try { return Integer.parseInt(r.getPriority()); } catch (NumberFormatException e) { return Integer.MAX_VALUE; }
                }))
                .collect(Collectors.toList());
    }

    private static void validateLambdaTargetPorts(TargetGroup group, List<TargetDescription> targets) {
        if (!"lambda".equals(group.getTargetType()) || targets == null) {
            return;
        }
        for (TargetDescription target : targets) {
            if (target.getPort() != null) {
                throw new AwsException("ValidationError", "Port cannot be specified for Lambda function targets", 400);
            }
        }
    }

    private static void validateTargetPorts(List<TargetDescription> targets) {
        if (targets == null) {
            return;
        }
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            addPortViolation(violations, targets.get(i).getPort(), "targets." + (i + 1) + ".member.port");
        }
        requireNone(violations);
    }

    private static void requireNone(List<String> violations) {
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    static void validatePort(Integer port, String member) {
        List<String> violations = new ArrayList<>();
        addPortViolation(violations, port, member);
        requireNone(violations);
    }

    private static void addPortViolation(List<String> violations, Integer port, String member) {
        if (port == null) {
            return;
        }
        String violation = SmithyValidationErrors.outOfRange(member, port, 1, 65535);
        if (violation != null) {
            violations.add(violation);
        }
    }

    /** {@code HealthCheckPort} is either {@code traffic-port} or a port number from 1 to 65535. */
    private static void validateHealthCheckPort(String healthCheckPort) {
        if (healthCheckPort == null || "traffic-port".equals(healthCheckPort)) {
            return;
        }
        if (ElbV2HealthChecker.parsePort(healthCheckPort) == null) {
            throw new AwsException("ValidationError",
                    "Health check port '" + healthCheckPort + "' must be within '1-65535' or 'traffic-port'", 400);
        }
    }

    private static void validateName(String name, String resource) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("ValidationError", "Name is required for " + resource + ".", 400);
        }
        if (name.length() > 32) {
            throw new AwsException("ValidationError", ("target group".equals(resource) ? "Target group"
                    : "The " + resource) + " name '" + name + "' cannot be longer than '32' characters", 400);
        }
        if (!name.matches("[a-zA-Z0-9-]+")) {
            throw new AwsException("ValidationError",
                    "Name '" + name + "' contains invalid characters. Use alphanumeric characters and hyphens.", 400);
        }
        if (name.startsWith("-") || name.endsWith("-")) {
            throw new AwsException("ValidationError",
                    "Name '" + name + "' cannot start or end with a hyphen.", 400);
        }
    }

    private static String randomHex16() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /**
     * A load balancer stored before the hosted zones were looked up per region and type still
     * carries the one fixed zone every balancer used to report, so restored balancers take the
     * zone of their region and type again, written back so the stored copy agrees.
     */
    private void refreshCanonicalHostedZones() {
        for (StoredRegion<LoadBalancer> stored : storedRegions(loadBalancers, loadBalancerStore)) {
            String region = stored.region();
            for (LoadBalancer lb : stored.resources().values()) {
                String lbType = lb.getType() != null ? lb.getType() : "application";
                lb.setCanonicalHostedZoneId(canonicalHostedZoneId(lbType, region));
            }
            persistStoredLoadBalancers(stored);
        }
    }

    private void persistStoredLoadBalancers(StoredRegion<LoadBalancer> stored) {
        if (loadBalancerStore == null) {
            loadBalancers.put(stored.region(), stored.resources());
        } else {
            loadBalancerStore.putForAccount(stored.accountId(), stored.region(), stored.resources());
        }
    }

    /** A list saved with a missing entry is restored without it and written back, not left a hole (#12642). */
    private void dropMissingTargets() {
        for (StoredRegion<TargetGroup> stored : storedRegions(targetGroups, targetGroupStore)) {
            boolean repaired = false;
            for (TargetGroup targetGroup : stored.resources().values()) {
                List<TargetDescription> registered = targetGroup.getTargets();
                if (registered != null && registered.contains(null)) {
                    targetGroup.setTargets(registered.stream().filter(Objects::nonNull)
                            .collect(Collectors.toCollection(ArrayList::new)));
                    repaired = true;
                }
            }
            if (repaired && targetGroupStore != null) {
                targetGroupStore.putForAccount(stored.accountId(), stored.region(), stored.resources());
            } else if (repaired) {
                targetGroups.put(stored.region(), stored.resources());
            }
        }
    }

    /**
     * Network load balancers have their own hosted zone per region, distinct from the one
     * Application (and Classic) load balancers share; a gateway load balancer has none.
     */
    private static String canonicalHostedZoneId(String type, String region) {
        return switch (type) {
            case "network" -> AwsRegionFacts.nlbHostedZoneId(region).orElse(null);
            case "gateway" -> null;
            default -> AwsRegionFacts.albHostedZoneId(region).orElse(null);
        };
    }

    private static String lbTypePrefix(String type) {
        int rootLength = ElbResourceType.LOAD_BALANCER.prefix().length();
        return switch (type) {
            case "network" -> ElbResourceType.NETWORK_LOAD_BALANCER.stem().substring(rootLength);
            case "gateway" -> ElbResourceType.GATEWAY_LOAD_BALANCER.stem().substring(rootLength);
            default -> ElbResourceType.APPLICATION_LOAD_BALANCER.stem().substring(rootLength);
        };
    }

    // extracts the last path segment of an ARN (the random hex ID)
    private static String arnId(String arn) {
        return AwsArnUtils.afterLastSlash(arn);
    }

    static String ruleOrderKey(Rule rule) {
        return String.format("%010d/%s", prioritySortKey(rule.getPriority()), rule.getRuleArn());
    }

    private static int prioritySortKey(String priority) {
        if ("default".equals(priority)) return Integer.MAX_VALUE;
        try { return Integer.parseInt(priority); } catch (NumberFormatException e) { return Integer.MAX_VALUE; }
    }

    private Rule buildDefaultRule(String region, String listenerArn, LoadBalancer lb, String lbId,
                                   String listenerId, List<Action> defaultActions) {
        String lbType = lb.getType() != null ? lb.getType() : "application";
        String typePrefix = lbTypePrefix(lbType);
        String ruleId = randomHex16();
        String ruleArn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), ElbResourceType.LISTENER_RULE.prefix() + typePrefix + "/" + lb.getLoadBalancerName() + "/" + lbId + "/" + listenerId + "/" + ruleId).toString();

        Rule rule = new Rule();
        rule.setRuleArn(ruleArn);
        rule.setListenerArn(listenerArn);
        rule.setPriority("default");
        rule.setConditions(new ArrayList<>());
        rule.setActions(defaultActions != null ? new ArrayList<>(defaultActions) : new ArrayList<>());
        rule.setDefault(true);
        return rule;
    }

    private void linkTgToLb(Action action, String lbArn) {
        if ("forward".equals(action.getType())) {
            if (action.getTargetGroupArn() != null) {
                tgToLbs.computeIfAbsent(action.getTargetGroupArn(), k -> ConcurrentHashMap.newKeySet()).add(lbArn);
                addLoadBalancerReference(action.getTargetGroupArn(), lbArn);
            }
            for (Action.TargetGroupTuple t : action.getTargetGroups()) {
                if (t.getTargetGroupArn() != null) {
                    tgToLbs.computeIfAbsent(t.getTargetGroupArn(), k -> ConcurrentHashMap.newKeySet()).add(lbArn);
                    addLoadBalancerReference(t.getTargetGroupArn(), lbArn);
                }
            }
        }
    }

    private void addLoadBalancerReference(String targetGroupArn, String loadBalancerArn) {
        for (Map.Entry<String, Map<String, TargetGroup>> entry : targetGroups.entrySet()) {
            TargetGroup targetGroup = entry.getValue().get(targetGroupArn);
            if (targetGroup != null) {
                if (!targetGroup.getLoadBalancerArns().contains(loadBalancerArn)) {
                    targetGroup.getLoadBalancerArns().add(loadBalancerArn);
                    targetGroups.put(entry.getKey(), entry.getValue());
                }
                return;
            }
        }
    }

    /**
     * Drops {@code lbArn} from every target group that is no longer referenced by any of the
     * load balancer's remaining listeners or rules. Called after a listener or rule is removed
     * so a target group can be deleted once nothing routes to it (avoids a stale "in use" guard
     * during teardown).
     */
    private void unlinkUnreferencedTargetGroups(String region, String lbArn) {
        Set<String> referenced = new HashSet<>();
        Map<String, Listener> regionListeners = listeners.getOrDefault(region, Map.of());
        for (Listener listener : regionListeners.values()) {
            if (lbArn.equals(listener.getLoadBalancerArn())) {
                listener.getDefaultActions().forEach(a -> collectActionTargetGroups(a, referenced));
            }
        }
        for (Rule rule : rules.getOrDefault(region, Map.of()).values()) {
            Listener listener = regionListeners.get(rule.getListenerArn());
            if (listener != null && lbArn.equals(listener.getLoadBalancerArn())) {
                rule.getActions().forEach(a -> collectActionTargetGroups(a, referenced));
            }
        }
        tgToLbs.forEach((tgArn, lbSet) -> {
            if (!referenced.contains(tgArn)) {
                lbSet.remove(lbArn);
                removeLoadBalancerReference(tgArn, lbArn);
            }
        });
    }

    private void removeLoadBalancerReference(String targetGroupArn, String loadBalancerArn) {
        for (Map.Entry<String, Map<String, TargetGroup>> entry : targetGroups.entrySet()) {
            TargetGroup targetGroup = entry.getValue().get(targetGroupArn);
            if (targetGroup != null && targetGroup.getLoadBalancerArns().remove(loadBalancerArn)) {
                targetGroups.put(entry.getKey(), entry.getValue());
                return;
            }
        }
    }

    private static void collectActionTargetGroups(Action action, Set<String> out) {
        if (action.getTargetGroupArn() != null) {
            out.add(action.getTargetGroupArn());
        }
        for (Action.TargetGroupTuple t : action.getTargetGroups()) {
            if (t.getTargetGroupArn() != null) {
                out.add(t.getTargetGroupArn());
            }
        }
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Map<String, LoadBalancer> regionLoadBalancers : loadBalancers.values()) {
            for (LoadBalancer loadBalancer : regionLoadBalancers.values()) {
                addExplorerResource(resources, loadBalancer.getLoadBalancerArn(),
                        "elasticloadbalancing:loadbalancer", loadBalancer.getCreatedTime());
            }
        }
        for (Map<String, TargetGroup> regionTargetGroups : targetGroups.values()) {
            for (TargetGroup targetGroup : regionTargetGroups.values()) {
                addExplorerResource(resources, targetGroup.getTargetGroupArn(),
                        "elasticloadbalancing:targetgroup", null);
            }
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(
                new SupportedResourceType("elasticloadbalancing:loadbalancer", "elasticloadbalancing", true),
                new SupportedResourceType("elasticloadbalancing:targetgroup", "elasticloadbalancing", true));
    }

    private void addExplorerResource(List<ExplorerResource> out, String arn, String resourceType,
                                     Instant createdAt) {
        if (arn == null) {
            return;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        out.add(new ExplorerResource(arn, resourceType, "elasticloadbalancing",
                parsed.region(), parsed.accountId(),
                createdAt != null ? createdAt : Instant.now(),
                tags.getOrDefault(arn, Map.of())));
    }
}
