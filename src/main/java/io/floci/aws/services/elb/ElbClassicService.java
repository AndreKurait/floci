package io.floci.aws.services.elb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmCertificateReferenceProvider.CertificateReference;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.EmulatorOriginSource;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elb.model.ClassicHealthCheck;
import io.floci.aws.services.elb.model.ClassicListener;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import io.floci.aws.services.elb.model.ClassicLoadBalancerAttributes;
import io.floci.aws.services.elb.model.ClassicLoadBalancerPolicy;
import io.floci.aws.services.elbv2.ElbResourceType;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServerCertificateReferenceProvider;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * State and behaviour for Classic (2012-06-01) Elastic Load Balancing.
 *
 * <p>Kept apart from {@code ElbV2Service} on purpose. The two APIs share an endpoint host and a
 * credential scope but not a data model: a Classic load balancer is keyed by name and has no ARN,
 * carries its listeners inline rather than through listener and target-group resources, and holds
 * one structured attribute record instead of a key/value list. Answering a Classic request from
 * the v2 store is exactly the defect this class exists to remove.
 *
 * <p>Scope is deliberately the operations the AWS provider drives for {@code aws_elb} and for an
 * Auto Scaling group attached to one. Stickiness and backend-server policies are not implemented;
 * {@code ElbClassicQueryHandler} answers those with {@code UnsupportedOperation} rather than
 * inventing a result.
 */
@ApplicationScoped
public class ElbClassicService implements ServerCertificateReferenceProvider, EmulatorOriginSource {

    private static final Logger LOG = Logger.getLogger(ElbClassicService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper SNAPSHOT_MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2Service;
    private final ElbClassicHealthChecker healthChecker;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final IamService iamService;
    private final CertificateReferenceResolver certificates;
    private final ElbClassicFrontendManager frontends;
    private final KeyedWriteLocks<String> runtimeWrites = new KeyedWriteLocks<>();

    /** Left null by the unit tests, which wire this service without EC2 security-group enforcement. */
    @Inject
    Instance<SecurityGroupFirewallManager> securityGroupFirewall;

    // region → load balancer name → record, in the calling account
    private final Map<String, Map<String, ClassicLoadBalancer>> loadBalancers;
    // The store behind loadBalancers, for the startup passes that must reach every account; null
    // without a StorageFactory, when loadBalancers is a plain in-memory map
    private final AccountAwareStorageBackend<Map<String, ClassicLoadBalancer>> loadBalancerStore;
    private final Map<String, Integer> dnsNameCounts = new ConcurrentHashMap<>();
    private final Object dnsIndexLock = new Object();

    /** Serializes listener writes against each other; see {@link #createLoadBalancerListeners}. */
    private final Object listenerLock = new Object();

    public ElbClassicService(Ec2Service ec2Service,
                             ElbClassicHealthChecker healthChecker,
                             StorageFactory storageFactory,
                             EmulatorConfig config) {
        this(ec2Service, healthChecker, storageFactory, config, null, null, null);
    }

    public ElbClassicService(Ec2Service ec2Service,
                             ElbClassicHealthChecker healthChecker,
                             StorageFactory storageFactory,
                             EmulatorConfig config,
                             RegionResolver regionResolver) {
        this(ec2Service, healthChecker, storageFactory, config, regionResolver, null, null);
    }

    public ElbClassicService(Ec2Service ec2Service,
                             ElbClassicHealthChecker healthChecker,
                             StorageFactory storageFactory,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             IamService iamService,
                             AcmService acmService) {
        this(ec2Service, healthChecker, storageFactory, config, regionResolver, iamService, acmService, null);
    }

    @Inject
    public ElbClassicService(Ec2Service ec2Service,
                             ElbClassicHealthChecker healthChecker,
                             StorageFactory storageFactory,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             IamService iamService,
                             AcmService acmService,
                             ElbClassicFrontendManager frontends) {
        this.ec2Service = ec2Service;
        this.healthChecker = healthChecker;
        this.config = config;
        this.regionResolver = regionResolver;
        this.iamService = iamService;
        this.certificates = new CertificateReferenceResolver(iamService, acmService);
        this.frontends = frontends;
        this.loadBalancerStore = storageFactory != null
                ? storageFactory.create("elb", "elb-load-balancers.json",
                        new TypeReference<Map<String, Map<String, ClassicLoadBalancer>>>() {})
                : null;
        this.loadBalancers = loadBalancerStore != null
                ? new StorageBackedMap<>(loadBalancerStore)
                : new ConcurrentHashMap<>();
    }

    @PostConstruct
    void initializeStorage() {
        if (loadBalancerStore == null) {
            return;
        }
        // Region maps read back from disk are plain maps; the name check in createLoadBalancer and
        // the certificate scan rely on concurrent ones, in every account.
        for (StoredRegion stored : storedRegions()) {
            if (!(stored.regionLbs() instanceof ConcurrentHashMap)) {
                storeRegion(stored.accountId(), stored.region(), new ConcurrentHashMap<>(stored.regionLbs()));
            }
        }
    }

    /**
     * Restarts health checking for the load balancers of every account restored from disk.
     * Called from {@link ElbClassicStartupHook} once the bean is constructed, because nothing
     * reachable from {@link #initializeStorage()} may touch an injected collaborator.
     */
    public void restorePersistedRuntime() {
        dnsNameCounts.clear();
        for (StoredRegion stored : storedRegions()) {
            for (ClassicLoadBalancer lb : stored.regionLbs().values()) {
                // A balancer stored before balancers recorded their account belongs to the account
                // it is stored under, which its health state and instance lookups go by.
                if (lb.getAccountId() == null) {
                    lb.setAccountId(stored.accountId());
                }
                // A balancer stored before the zone was looked up per region still carries the one
                // fixed zone every balancer used to report; take the region's zone again.
                lb.setCanonicalHostedZoneNameId(
                        AwsRegionFacts.classicElbHostedZoneId(stored.region()).orElse(null));
                if (frontends != null) {
                    frontends.reconcile(lb);
                }
                indexDnsName(lb);
                healthChecker.startMonitoring(lb);
                healthChecker.registerInstances(lb, lb.getInstanceIds());
            }
            // Stores back the account and zone set above.
            storeRegion(stored.accountId(), stored.region(), stored.regionLbs());
        }
    }

    /** One account's load balancers in one region, as stored. */
    private record StoredRegion(String accountId, String region, Map<String, ClassicLoadBalancer> regionLbs) {}

    /**
     * Every stored region map with the account that owns it, taken from its raw key,
     * {@code <account>/<region>}. {@code loadBalancers} shows only the account of the current
     * request, or the default one outside a request, and the service can first be created inside
     * any account's request. The account-aware scans recognize only 12-digit account prefixes, but
     * the default account id is configurable and AssumeRole takes the account from the role ARN.
     * A region never contains a slash, so the account is everything before the last one; every
     * key here has an account, since this store is younger than account-aware storage.
     */
    private List<StoredRegion> storedRegions() {
        List<StoredRegion> regions = new ArrayList<>();
        if (loadBalancerStore == null) {
            loadBalancers.forEach((region, regionLbs) -> regions.add(new StoredRegion(null, region, regionLbs)));
            return regions;
        }
        loadBalancerStore.scanAllAccountsWithRawKeys().forEach((rawKey, regionLbs) -> {
            int slash = rawKey.lastIndexOf('/');
            if (slash > 0) {
                regions.add(new StoredRegion(rawKey.substring(0, slash), rawKey.substring(slash + 1), regionLbs));
            }
        });
        return regions;
    }

    private void storeRegion(String accountId, String region, Map<String, ClassicLoadBalancer> regionLbs) {
        if (loadBalancerStore != null) {
            loadBalancerStore.putAllAtomicallyForAccount(accountId, Map.of(region, regionLbs));
        } else {
            loadBalancers.put(region, regionLbs);
        }
    }

    private void persistRegion(String region, Map<String, ClassicLoadBalancer> regionLbs) {
        if (loadBalancerStore != null) {
            loadBalancerStore.putAllAtomically(Map.of(region, regionLbs));
        } else {
            loadBalancers.put(region, regionLbs);
        }
    }

    // ── Load balancers ────────────────────────────────────────────────────────

    public ClassicLoadBalancer createLoadBalancer(String region, String name,
                                                  List<ClassicListener> listeners,
                                                  List<String> availabilityZones,
                                                  List<String> subnets,
                                                  List<String> securityGroups,
                                                  String scheme,
                                                  Map<String, String> tags) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            return createLoadBalancerLocked(region, name, listeners, availabilityZones, subnets, securityGroups, scheme,
                    tags);
        }
    }

    private ClassicLoadBalancer createLoadBalancerLocked(String region, String name,
                                                         List<ClassicListener> listeners,
                                                         List<String> availabilityZones,
                                                         List<String> subnets,
                                                         List<String> securityGroups,
                                                         String scheme,
                                                         Map<String, String> tags) {
        validateName(name);
        if (listeners == null || listeners.isEmpty()) {
            // Listeners is a required member of CreateAccessPointInput, and unlike LoadBalancerName
            // the model gives its member shape required fields, so an empty list cannot be honoured.
            throw new AwsException("ValidationError",
                    "At least one listener must be specified.", 400);
        }
        for (ClassicListener listener : listeners) {
            validateListener(listener);
        }
        requireCertificates(region, listeners);

        Map<String, ClassicLoadBalancer> regionLbs =
                loadBalancers.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
        if (regionLbs.containsKey(name)) {
            throw duplicateLoadBalancerName(name);
        }

        String id = randomHex();
        String dnsName = name + "-" + id + ".elb." + dnsSuffix();

        ClassicLoadBalancer lb = new ClassicLoadBalancer();
        lb.setLoadBalancerName(name);
        lb.setRegion(region);
        if (regionResolver != null && regionResolver.getAccountId() != null) {
            lb.setAccountId(regionResolver.getAccountId());
        }
        lb.setDnsName(dnsName);
        lb.setCanonicalHostedZoneName(dnsName);
        lb.setCanonicalHostedZoneNameId(AwsRegionFacts.classicElbHostedZoneId(region).orElse(null));
        lb.setScheme(scheme != null && !scheme.isBlank() ? scheme : "internet-facing");
        lb.setCreatedTime(Instant.now());
        lb.setListeners(new ArrayList<>(listeners));
        attachDefaultPolicies(lb, listeners);
        lb.setSecurityGroups(securityGroups != null ? new ArrayList<>(securityGroups) : new ArrayList<>());
        lb.setHealthCheck(ClassicHealthCheck.defaults());
        if (tags != null && !tags.isEmpty()) {
            lb.setTags(new LinkedHashMap<>(tags));
        }

        if (subnets != null && !subnets.isEmpty()) {
            lb.setSubnets(new ArrayList<>(subnets));
            Map<String, Subnet> byId = resolveSubnets(region, subnets);
            lb.setVpcId(singleVpcId(byId.values()));
            lb.setAvailabilityZones(byId.values().stream()
                    .map(Subnet::getAvailabilityZone)
                    .distinct()
                    .collect(Collectors.toCollection(ArrayList::new)));
        } else if (availabilityZones != null) {
            lb.setAvailabilityZones(new ArrayList<>(availabilityZones));
        }
        if (lb.getVpcId() != null && lb.getSecurityGroups().isEmpty()) {
            // AWS associates a security group with a VPC load balancer created without one; for a
            // non-default VPC that is the VPC's default group. (In a default VPC AWS creates a
            // default_elb_<id> group instead; not modelled, see docs/services/elb-classic.md.)
            ec2Service.defaultSecurityGroupOf(region, lb.getVpcId())
                    .ifPresent(sg -> lb.getSecurityGroups().add(sg.getGroupId()));
        }
        populateSourceSecurityGroup(region, lb);

        if (frontends != null) {
            frontends.reconcile(lb);
        }
        try {
            whileCertificatesHeld(listeners, () -> {
                // Recheck publication after startup without holding certificate or DNS locks during I/O.
                requireCertificates(region, listeners);
                synchronized (dnsIndexLock) {
                    if (regionLbs.putIfAbsent(name, lb) != null) {
                        throw duplicateLoadBalancerName(name);
                    }
                    try {
                        persistRegion(region, regionLbs);
                    } catch (RuntimeException failure) {
                        regionLbs.remove(name, lb);
                        try {
                            persistRegion(region, regionLbs);
                        } catch (RuntimeException compensation) {
                            if (compensation != failure) {
                                failure.addSuppressed(compensation);
                            }
                        }
                        throw failure;
                    }
                    indexDnsName(lb);
                }
            });
        } catch (RuntimeException failure) {
            if (frontends != null) {
                try {
                    frontends.remove(lb);
                } catch (RuntimeException cleanupFailure) {
                    if (cleanupFailure != failure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
            }
            throw failure;
        }
        healthChecker.startMonitoring(lb);
        emulatorOriginsChanged(lb);
        return lb;
    }

    public List<ClassicLoadBalancer> describeLoadBalancers(String region, List<String> names) {
        Map<String, ClassicLoadBalancer> regionLbs = loadBalancers.getOrDefault(region, Map.of());
        if (names == null || names.isEmpty()) {
            return new ArrayList<>(regionLbs.values());
        }
        List<ClassicLoadBalancer> result = new ArrayList<>();
        for (String name : names) {
            ClassicLoadBalancer lb = regionLbs.get(name);
            if (lb == null) {
                throw new AwsException("LoadBalancerNotFound",
                        "There is no ACTIVE Load Balancer named '" + name + "'", 400);
            }
            result.add(lb);
        }
        return result;
    }

    /** Public load-balancer names select the owner independently of an API caller's credentials. */
    List<ClassicLoadBalancer> findByDnsName(String dnsName) {
        String normalized = normalizedDnsName(dnsName);
        if (normalized == null || !dnsNameCounts.containsKey(normalized)) {
            return List.of();
        }
        Collection<Map<String, ClassicLoadBalancer>> regions =
                loadBalancerStore != null
                        ? loadBalancerStore.scanAllAccounts() : loadBalancers.values();
        return regions.stream().flatMap(region -> region.values().stream())
                .filter(lb -> normalized.equals(normalizedDnsName(lb.getDnsName())))
                .toList();
    }

    private void indexDnsName(ClassicLoadBalancer lb) {
        String name = normalizedDnsName(lb.getDnsName());
        if (name != null) {
            dnsNameCounts.merge(name, 1, Integer::sum);
        }
    }

    private static String normalizedDnsName(String name) {
        if (name == null) {
            return null;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower : lower + ".";
    }

    private void populateSourceSecurityGroup(String region, ClassicLoadBalancer lb) {
        if (lb.getSecurityGroups() == null || lb.getSecurityGroups().isEmpty()) {
            lb.setSourceSecurityGroupOwnerAlias(null);
            lb.setSourceSecurityGroupName(null);
            return;
        }

        String sourceGroupId = lb.getSecurityGroups().getFirst();
        List<SecurityGroup> matches = ec2Service.describeSecurityGroups(
                region, List.of(sourceGroupId), List.of(), Map.of());
        if (matches.isEmpty()) {
            lb.setSourceSecurityGroupOwnerAlias(null);
            lb.setSourceSecurityGroupName(null);
            return;
        }

        SecurityGroup sourceGroup = matches.getFirst();
        lb.setSourceSecurityGroupOwnerAlias(
                regionResolver != null ? regionResolver.getAccountId() : sourceGroup.getOwnerId());
        lb.setSourceSecurityGroupName(sourceGroup.getGroupName());
    }

    /** Deletes a load balancer. Deleting one that does not exist succeeds, as it does on AWS. */
    public void deleteLoadBalancer(String region, String name) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer removed;
            ClassicLoadBalancer existing = loadBalancers.getOrDefault(region, Map.of()).get(name);
            if (existing != null && frontends != null) {
                try {
                    frontends.remove(existing);
                } catch (RuntimeException failure) {
                    try {
                        frontends.reconcile(existing);
                    } catch (RuntimeException frontendFailure) {
                        if (frontendFailure != failure) {
                            failure.addSuppressed(frontendFailure);
                        }
                    }
                    throw failure;
                }
            }
            try {
                synchronized (dnsIndexLock) {
                    Map<String, ClassicLoadBalancer> regionLbs = loadBalancers.get(region);
                    if (regionLbs == null) {
                        return;
                    }
                    removed = regionLbs.remove(name);
                    if (removed != null) {
                        persistRegion(region, regionLbs);
                        String dnsName = normalizedDnsName(removed.getDnsName());
                        if (dnsName != null) {
                            dnsNameCounts.computeIfPresent(dnsName, (key, count) -> count == 1 ? null : count - 1);
                        }
                    }
                }
            } catch (RuntimeException failure) {
                if (existing != null) {
                    try {
                        synchronized (dnsIndexLock) {
                            Map<String, ClassicLoadBalancer> regionLbs = loadBalancers.get(region);
                            regionLbs.put(name, existing);
                            persistRegion(region, regionLbs);
                        }
                    } catch (RuntimeException storageFailure) {
                        if (storageFailure != failure) {
                            failure.addSuppressed(storageFailure);
                        }
                    }
                    if (frontends != null) {
                        try {
                            frontends.reconcile(existing);
                        } catch (RuntimeException frontendFailure) {
                            if (frontendFailure != failure) {
                                failure.addSuppressed(frontendFailure);
                            }
                        }
                    }
                }
                throw failure;
            }
            if (removed != null) {
                healthChecker.stopMonitoring(removed);
                emulatorOriginsChanged(removed);
            }
        }
    }

    public boolean hasLoadBalancer(String region, String name) {
        return loadBalancers.getOrDefault(region, Map.of()).containsKey(name);
    }

    public ClassicLoadBalancer requireLoadBalancer(String region, String name) {
        ClassicLoadBalancer lb = loadBalancers.getOrDefault(region, Map.of()).get(name);
        if (lb == null) {
            throw new AwsException("LoadBalancerNotFound",
                    "There is no ACTIVE Load Balancer named '" + name + "'", 400);
        }
        return lb;
    }

    // ── Listeners ─────────────────────────────────────────────────────────────

    public void createLoadBalancerListeners(String region, String name, List<ClassicListener> listeners) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            createLoadBalancerListenersLocked(region, name, listeners);
        }
    }

    private void createLoadBalancerListenersLocked(String region, String name, List<ClassicListener> listeners) {
        ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
        for (ClassicListener listener : listeners) {
            validateListener(listener);
        }
        requireCertificates(region, listeners);
        whileCertificatesHeld(listeners, () -> {
            requireCertificates(region, listeners);
            // The port of an existing listener decides whether this one is added, so the walk and
            // the add are one step. Two threads adding the same port would otherwise both find it
            // absent and both add it, and a removal landing in between would drop a listener this
            // call has already decided to keep.
            synchronized (listenerLock) {
                for (ClassicListener listener : listeners) {
                    ClassicListener existing = lb.getListeners().stream()
                            .filter(l -> l.getLoadBalancerPort().equals(listener.getLoadBalancerPort()))
                            .findFirst()
                            .orElse(null);
                    if (existing != null) {
                        // AWS accepts a repeat of an identical listener and rejects a conflicting one.
                        if (!sameListener(existing, listener)) {
                            throw new AwsException("DuplicateListener",
                                    "A listener already exists for " + name + " with LoadBalancerPort "
                                            + listener.getLoadBalancerPort()
                                            + ", but with a different InstancePort, Protocol, or "
                                            + "SSLCertificateId", 400);
                        }
                        continue;
                    }
                    lb.getListeners().add(listener);
                    attachDefaultPolicies(lb, List.of(listener));
                }
                persist(region, lb);
            }
        });
    }

    public void deleteLoadBalancerListeners(String region, String name, List<Integer> loadBalancerPorts) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            // Under the same monitor as the add, so a removal cannot land between that method's look
            // at the port and its decision. No certificate lock: removing a listener can only drop a
            // reference to a certificate, never record one, and a delete that reads the list while
            // this runs reads a snapshot of it.
            synchronized (listenerLock) {
                lb.getListeners().removeIf(l -> loadBalancerPorts.contains(l.getLoadBalancerPort()));
                Map<Integer, List<String>> bindings = new LinkedHashMap<>(lb.getListenerPolicies());
                loadBalancerPorts.forEach(bindings::remove);
                lb.setListenerPolicies(bindings);
                persist(region, lb);
            }
        }
    }

    public void createLoadBalancerPolicy(String region, String name, String policyName,
                                         String policyType, Map<String, String> attributes) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            synchronized (listenerLock) {
                ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
                ClassicLoadBalancerPolicy policy = ClassicSslPolicies.create(policyName, policyType, attributes);
                Map<String, ClassicLoadBalancerPolicy> policies = new LinkedHashMap<>(lb.getPolicies());
                if (policies.putIfAbsent(policyName, policy) != null) {
                    throw new AwsException("DuplicatePolicyName", "Policy " + policyName + " already exists.", 400);
                }
                lb.setPolicies(policies);
                persist(region, lb);
            }
        }
    }

    public List<ClassicLoadBalancerPolicy> describeLoadBalancerPolicies(String region, String name,
                                                                       List<String> policyNames) {
        Map<String, ClassicLoadBalancerPolicy> policies = name == null
                ? ClassicSslPolicies.predefined() : requireLoadBalancer(region, name).getPolicies();
        if (policyNames.isEmpty()) {
            return List.copyOf(policies.values());
        }
        List<ClassicLoadBalancerPolicy> result = new ArrayList<>();
        for (String policyName : policyNames) {
            ClassicLoadBalancerPolicy policy = policies.get(policyName);
            if (policy == null) {
                throw new AwsException("PolicyNotFound", "Policy " + policyName + " does not exist.", 400);
            }
            result.add(policy);
        }
        return List.copyOf(result);
    }

    public void deleteLoadBalancerPolicy(String region, String name, String policyName) {
        ClassicSslPolicies.requireValue(policyName, "PolicyName");
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            synchronized (listenerLock) {
                ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
                if (lb.getListenerPolicies().values().stream().anyMatch(names -> names.contains(policyName))) {
                    throw new AwsException("InvalidConfigurationRequest",
                            "Policy " + policyName + " is enabled on a listener.", 409);
                }
                Map<String, ClassicLoadBalancerPolicy> policies = new LinkedHashMap<>(lb.getPolicies());
                policies.remove(policyName);
                lb.setPolicies(policies);
                persist(region, lb);
            }
        }
    }

    public void setLoadBalancerPoliciesOfListener(String region, String name, Integer port, List<String> names) {
        if (port == null || port < 1 || port > 65535) {
            throw new AwsException("ValidationError", "LoadBalancerPort must be between 1 and 65535.", 400);
        }
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            synchronized (listenerLock) {
                ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
                ClassicListener listener = lb.getListeners().stream()
                        .filter(value -> port.equals(value.getLoadBalancerPort())).findFirst()
                        .orElseThrow(() -> new AwsException("ListenerNotFound",
                                "There is no listener on port " + port + ".", 400));
                for (String policyName : names) {
                    if (!lb.getPolicies().containsKey(policyName)) {
                        throw new AwsException("PolicyNotFound", "Policy " + policyName + " does not exist.", 400);
                    }
                }
                boolean tls = ClassicSslPolicies.tls(listener);
                if (!names.isEmpty() && (!tls || names.size() != 1)) {
                    throw new AwsException("InvalidConfigurationRequest",
                            "An SSL negotiation policy requires one HTTPS or SSL listener policy.", 409);
                }
                boolean protectedFrontend = frontends != null && frontends.enabled();
                if (tls && protectedFrontend && names.isEmpty()) {
                    throw new AwsException("UnsupportedOperation",
                            "Clearing all protected Classic TLS policies is not supported by Floci.", 400);
                }
                if (tls && !names.isEmpty() && !protectedFrontend && !config.services().elb().mock()) {
                    throw new AwsException("UnsupportedOperation",
                            "Per-listener TLS policy enforcement requires protected Classic VPC frontends.", 400);
                }
                Map<Integer, List<String>> bindings = new LinkedHashMap<>(lb.getListenerPolicies());
                bindings.put(port, List.copyOf(names));
                lb.setListenerPolicies(bindings);
                persist(region, lb);
            }
        }
    }

    private static void attachDefaultPolicies(ClassicLoadBalancer lb, List<ClassicListener> listeners) {
        Map<Integer, List<String>> bindings = new LinkedHashMap<>(lb.getListenerPolicies());
        Map<String, ClassicLoadBalancerPolicy> policies = new LinkedHashMap<>(lb.getPolicies());
        for (ClassicListener listener : listeners) {
            if (ClassicSslPolicies.tls(listener) && !bindings.containsKey(listener.getLoadBalancerPort())) {
                policies.putIfAbsent(ClassicSslPolicies.DEFAULT, ClassicSslPolicies.predefined().get(ClassicSslPolicies.DEFAULT));
                bindings.put(listener.getLoadBalancerPort(), List.of(ClassicSslPolicies.DEFAULT));
            }
        }
        lb.setPolicies(policies);
        lb.setListenerPolicies(bindings);
    }

    // ── Nodes ─────────────────────────────────────────────────────────────────

    /**
     * Keeps the nodes of a protected load balancer as they are while a stack makes it or changes several of its
     * settings, as each change of a listener, of the health check or of an attribute starts them anew.
     * {@link #startNodes} then starts them once, with all of them, and {@link #releaseNodes} ends it after a failure.
     */
    public void holdNodes(String region, String name) {
        if (frontends != null) {
            frontends.hold(identity(region, name));
        }
    }

    /**
     * Ends a hold whose change failed. The nodes then follow what the load balancer has by now: what the stack put back,
     * and what another caller, such as an Auto Scaling group with a new instance, changed meanwhile.
     */
    public void releaseNodes(String region, String name) {
        if (frontends == null || !frontends.release(identity(region, name)) || !hasLoadBalancer(region, name)) {
            return;
        }
        try {
            updateNodes(region, name);
        } catch (RuntimeException failure) {
            // The caller reports the failure of its change, which came first.
            LOG.warnv("The nodes of Classic load balancer {0} could not follow its settings: {1}", name,
                    failure.getMessage());
        }
    }

    public void startNodes(String region, String name) {
        if (frontends != null) {
            frontends.release(identity(region, name));
            updateNodes(region, name);
        }
    }

    private void updateNodes(String region, String name) {
        if (frontends.enabled()) {
            try (RuntimeWrite ignored = runtimeWrite(region, name)) {
                persist(region, mutableLoadBalancer(region, name));
            }
        }
    }

    private ClassicLoadBalancer identity(String region, String name) {
        ClassicLoadBalancer identity = new ClassicLoadBalancer();
        identity.setLoadBalancerName(name);
        identity.setRegion(region);
        if (regionResolver != null) {
            identity.setAccountId(regionResolver.getAccountId());
        }
        return identity;
    }

    // ── Health ────────────────────────────────────────────────────────────────

    public ClassicHealthCheck configureHealthCheck(String region, String name, ClassicHealthCheck healthCheck) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            validateHealthCheck(healthCheck);
            lb.setHealthCheck(healthCheck);
            persist(region, lb);
            return healthCheck;
        }
    }

    public List<String> registerInstances(String region, String name, List<String> instanceIds) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            lb.registerInstanceIds(instanceIds);
            persist(region, lb);
            if (frontends == null || !frontends.enabled()) {
                healthChecker.registerInstances(lb, instanceIds);
            }
            return List.copyOf(lb.getInstanceIds());
        }
    }

    public List<String> deregisterInstances(String region, String name, List<String> instanceIds) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            lb.getInstanceIds().removeAll(instanceIds);
            persist(region, lb);
            if (frontends == null || !frontends.enabled()) {
                healthChecker.deregisterInstances(lb, instanceIds);
            }
            return List.copyOf(lb.getInstanceIds());
        }
    }

    /** Instances still serving requests after deregistration, across every frontend node. */
    public Set<String> deregisteringInstances(String region, String name) {
        ClassicLoadBalancer loadBalancer = requireLoadBalancer(region, name);
        return frontends == null ? Set.of() : frontends.drainingInstances(loadBalancer);
    }

    /**
     * Returns health for the named instances, or for current registrations when no IDs are supplied.
     * Both forms omit terminated instances.
     */
    public Map<String, ElbClassicHealthChecker.InstanceHealth> describeInstanceHealth(
            String region, String name, List<String> instanceIds) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        Set<String> draining = frontends == null ? Set.of() : frontends.drainingInstances(lb);
        // Read once: an instance that leaves meanwhile keeps its line in the answer.
        Set<String> registered = new LinkedHashSet<>(lb.getInstanceIds());
        Set<String> registeredOrDraining = new LinkedHashSet<>(registered);
        registeredOrDraining.addAll(draining);
        List<String> wanted = instanceIds == null || instanceIds.isEmpty()
                ? List.copyOf(registeredOrDraining)
                : instanceIds;
        Map<String, ElbClassicHealthChecker.InstanceHealth> result = new LinkedHashMap<>();
        for (String id : wanted) {
            // CDI's Instance has the simple name here.
            Optional<io.floci.aws.services.ec2.model.Instance> instance =
                    ec2Service.findInstanceForAccount(lb.getAccountId(), region, id);
            // "The state of terminated instances is not returned" (API Reference).
            if (instance.map(io.floci.aws.services.ec2.model.Instance::getState)
                    .filter(state -> "terminated".equals(state.getName())).isPresent()) {
                continue;
            }
            if (draining.contains(id)) {
                result.put(id, new ElbClassicHealthChecker.InstanceHealth("InService", "N/A",
                        "Instance deregistration currently in progress"));
                continue;
            }
            if (registered.contains(id)) {
                result.put(id, healthChecker.getHealth(lb, id));
            } else if (instance.isPresent()) {
                result.put(id, ElbClassicHealthChecker.InstanceHealth.notRegistered());
            } else {
                throw new AwsException("InvalidInstance", "Could not find EC2 instance " + id + ".", 400);
            }
        }
        return result;
    }

    // ── Attributes, zones, subnets, security groups ───────────────────────────

    public ClassicLoadBalancer modifyLoadBalancerAttributes(String region, String name,
                                                            AttributeUpdate update) {
        if (update.connectionDrainingTimeout() != null
                && (update.connectionDrainingTimeout() < 1 || update.connectionDrainingTimeout() > 3600)) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Connection draining timeout must be between 1 and 3600 seconds.", 400);
        }
        if (update.idleTimeout() != null && (update.idleTimeout() < 1 || update.idleTimeout() > 4000)) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Idle timeout must be between 1 and 4000 seconds.", 400);
        }
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            update.applyTo(lb.getAttributes());
            persist(region, lb);
            return lb;
        }
    }

    /** Restore the mutable configuration captured before a failed CloudFormation update. */
    public void restoreLoadBalancerConfiguration(String region, String name, ClassicLoadBalancer previous) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer current = mutableLoadBalancer(region, name);
            for (ClassicListener listener : previous.getListeners()) {
                validateListener(listener);
                if (ClassicSslPolicies.tls(listener)) {
                    ClassicSslPolicies.options(ClassicSslPolicies.effective(previous, listener));
                }
            }
            requireCertificates(region, previous.getListeners());
            validateHealthCheck(previous.getHealthCheck());
            if (!previous.getSubnets().isEmpty()) {
                singleVpcId(resolveSubnets(region, previous.getSubnets()).values());
            }
            whileCertificatesHeld(previous.getListeners(), () -> {
                requireCertificates(region, previous.getListeners());
                current.setListeners(new ArrayList<>(previous.getListeners()));
                current.setSubnets(new ArrayList<>(previous.getSubnets()));
                current.setAvailabilityZones(new ArrayList<>(previous.getAvailabilityZones()));
                current.setSecurityGroups(new ArrayList<>(previous.getSecurityGroups()));
                current.setInstanceIds(new ArrayList<>(previous.getInstanceIds()));
                current.setHealthCheck(previous.getHealthCheck());
                current.setAttributes(previous.getAttributes());
                current.setTags(new LinkedHashMap<>(previous.getTags()));
                current.setPolicies(previous.getPolicies());
                current.setListenerPolicies(previous.getListenerPolicies());
                populateSourceSecurityGroup(region, current);
                persist(region, current);
            });
            emulatorOriginsChanged(current);
            if (frontends == null || !frontends.enabled()) {
                healthChecker.healthCheckChanged(current);
                healthChecker.reconcileInstances(current);
            }
        }
    }

    /** The subset of {@code LoadBalancerAttributes} a request actually carried; unset stays unset. */
    public record AttributeUpdate(Boolean crossZoneEnabled,
                                  Boolean accessLogEnabled,
                                  String accessLogS3BucketName,
                                  String accessLogS3BucketPrefix,
                                  Integer accessLogEmitInterval,
                                  Boolean connectionDrainingEnabled,
                                  Integer connectionDrainingTimeout,
                                  Integer idleTimeout,
                                  Map<String, String> additionalAttributes) {

        void applyTo(ClassicLoadBalancerAttributes attrs) {
            if (crossZoneEnabled != null) attrs.setCrossZoneLoadBalancingEnabled(crossZoneEnabled);
            if (accessLogEnabled != null) attrs.setAccessLogEnabled(accessLogEnabled);
            if (accessLogS3BucketName != null) attrs.setAccessLogS3BucketName(accessLogS3BucketName);
            if (accessLogS3BucketPrefix != null) attrs.setAccessLogS3BucketPrefix(accessLogS3BucketPrefix);
            if (accessLogEmitInterval != null) attrs.setAccessLogEmitInterval(accessLogEmitInterval);
            if (connectionDrainingEnabled != null) attrs.setConnectionDrainingEnabled(connectionDrainingEnabled);
            if (connectionDrainingTimeout != null) attrs.setConnectionDrainingTimeout(connectionDrainingTimeout);
            if (idleTimeout != null) attrs.setIdleTimeout(idleTimeout);
            if (additionalAttributes != null && !additionalAttributes.isEmpty()) {
                attrs.getAdditionalAttributes().putAll(additionalAttributes);
            }
        }
    }

    public List<String> applySecurityGroups(String region, String name, List<String> securityGroups) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            lb.setSecurityGroups(new ArrayList<>(securityGroups));
            populateSourceSecurityGroup(region, lb);
            persist(region, lb);
            emulatorOriginsChanged(lb);
            return List.copyOf(lb.getSecurityGroups());
        }
    }

    public List<String> attachToSubnets(String region, String name, List<String> subnets) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            List<String> proposed = new ArrayList<>(lb.getSubnets());
            for (String subnet : subnets) {
                if (!proposed.contains(subnet)) {
                    proposed.add(subnet);
                }
            }
            singleVpcId(resolveSubnets(region, proposed).values());
            lb.setSubnets(proposed);
            refreshZonesFromSubnets(region, lb);
            persist(region, lb);
            emulatorOriginsChanged(lb);
            return List.copyOf(lb.getSubnets());
        }
    }

    public List<String> detachFromSubnets(String region, String name, List<String> subnets) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            List<String> proposed = new ArrayList<>(lb.getSubnets());
            proposed.removeAll(subnets);
            if (proposed.isEmpty()) {
                throw new AwsException("InvalidConfigurationRequest",
                        "A VPC load balancer must retain at least one subnet.", 409);
            }
            lb.setSubnets(proposed);
            refreshZonesFromSubnets(region, lb);
            persist(region, lb);
            emulatorOriginsChanged(lb);
            return List.copyOf(lb.getSubnets());
        }
    }

    public List<String> enableAvailabilityZones(String region, String name, List<String> zones) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            for (String zone : zones) {
                if (!lb.getAvailabilityZones().contains(zone)) {
                    lb.getAvailabilityZones().add(zone);
                }
            }
            persist(region, lb);
            return List.copyOf(lb.getAvailabilityZones());
        }
    }

    public List<String> disableAvailabilityZones(String region, String name, List<String> zones) {
        try (RuntimeWrite ignored = runtimeWrite(region, name)) {
            ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
            lb.getAvailabilityZones().removeAll(zones);
            persist(region, lb);
            return List.copyOf(lb.getAvailabilityZones());
        }
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    /**
     * Gives each load balancer a new map holding its tags and {@code tags}. Tag calls run one at a time, so two of them
     * never lose one's tags, and a lookup reads one whole set.
     */
    public synchronized void addTags(String region, List<String> names, Map<String, String> tags) {
        for (String name : names) {
            try (RuntimeWrite ignored = runtimeWrite(region, name)) {
                ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
                Map<String, String> merged = new LinkedHashMap<>(lb.getTags());
                merged.putAll(tags);
                lb.setTags(merged);
                persist(region, lb);
            }
        }
    }

    /** Gives each load balancer a new map without {@code tagKeys}, one tag call at a time. */
    public synchronized void removeTags(String region, List<String> names, Collection<String> tagKeys) {
        for (String name : names) {
            try (RuntimeWrite ignored = runtimeWrite(region, name)) {
                ClassicLoadBalancer lb = mutableLoadBalancer(region, name);
                Map<String, String> remaining = new LinkedHashMap<>(lb.getTags());
                remaining.keySet().removeAll(tagKeys);
                lb.setTags(remaining);
                persist(region, lb);
            }
        }
    }

    /**
     * The tags of the load balancer {@code name} in {@code account} and {@code region}, read in place, for IAM's
     * lookup of stored tags; none when there is no such load balancer, or the one of that name records another
     * account, which a service without storage keeps beside every account's in one map.
     */
    public Map<String, String> tagsInAccount(String account, String region, String name) {
        Map<String, ClassicLoadBalancer> regionLbs = loadBalancerStore != null
                ? AccountAwareStorageBackend.readInAccount(loadBalancerStore, account, region).orElse(Map.of())
                : loadBalancers.getOrDefault(region, Map.of());
        ClassicLoadBalancer lb = regionLbs.get(name);
        return lb == null || lb.getAccountId() != null && !lb.getAccountId().equals(account) ? Map.of() : lb.getTags();
    }

    public Map<String, Map<String, String>> describeTags(String region, List<String> names) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String name : names) {
            result.put(name, Map.copyOf(requireLoadBalancer(region, name).getTags()));
        }
        return result;
    }

    /**
     * Every VPC load balancer with security groups at the shared edge, in every account. That edge
     * sends health checks and backend requests from Floci's own address; a protected frontend sends
     * them from its own namespace, which already carries the load balancer's groups.
     */
    @Override
    public List<SecurityGroupNftCompiler.EmulatorOrigin> emulatorOrigins() {
        if (frontends != null && frontends.enabled()) {
            return List.of();
        }
        List<SecurityGroupNftCompiler.EmulatorOrigin> origins = new ArrayList<>();
        for (StoredRegion stored : storedRegions()) {
            for (ClassicLoadBalancer lb : stored.regionLbs().values()) {
                String accountId = lb.getAccountId() != null ? lb.getAccountId() : stored.accountId();
                List<String> groups = lb.getSecurityGroups();
                if (accountId != null && lb.getVpcId() != null && groups != null && !groups.isEmpty()) {
                    origins.add(new SecurityGroupNftCompiler.EmulatorOrigin(accountId, stored.region(),
                            lb.getVpcId(), groups.stream().filter(Objects::nonNull).collect(Collectors.toSet())));
                }
            }
        }
        return origins;
    }

    private void emulatorOriginsChanged(ClassicLoadBalancer lb) {
        if (lb.getVpcId() != null && (frontends == null || !frontends.enabled())
                && securityGroupFirewall != null && securityGroupFirewall.isResolvable()) {
            securityGroupFirewall.get().emulatorOriginsChanged();
        }
    }

    // ── Internals ─────────────────────────────────────────────────────────────

    private void persist(String region, ClassicLoadBalancer loadBalancer) {
        Map<String, ClassicLoadBalancer> regionLbs = loadBalancers.get(region);
        ClassicLoadBalancer previous = regionLbs != null
                ? regionLbs.get(loadBalancer.getLoadBalancerName()) : null;
        boolean changed = frontends != null && frontends.reconcile(loadBalancer);
        if (regionLbs != null) {
            regionLbs.put(loadBalancer.getLoadBalancerName(), loadBalancer);
            try {
                persistRegion(region, regionLbs);
            } catch (RuntimeException failure) {
                if (previous != null) {
                    regionLbs.put(previous.getLoadBalancerName(), previous);
                    try {
                        persistRegion(region, regionLbs);
                    } catch (RuntimeException storageFailure) {
                        if (storageFailure != failure) {
                            failure.addSuppressed(storageFailure);
                        }
                    }
                    if (changed) {
                        try {
                            frontends.reconcile(previous);
                        } catch (RuntimeException frontendFailure) {
                            if (frontendFailure != failure) {
                                failure.addSuppressed(frontendFailure);
                            }
                        }
                    }
                }
                throw failure;
            }
        }
        if (changed) {
            healthChecker.startMonitoring(loadBalancer);
            healthChecker.reconcileInstances(loadBalancer);
        } else if (previous != loadBalancer && (frontends == null || !frontends.enabled())) {
            healthChecker.healthCheckChanged(loadBalancer);
        }
    }

    private ClassicLoadBalancer mutableLoadBalancer(String region, String name) {
        ClassicLoadBalancer loadBalancer = requireLoadBalancer(region, name);
        return frontends != null ? frontends.copy(loadBalancer)
                : SNAPSHOT_MAPPER.convertValue(loadBalancer, ClassicLoadBalancer.class);
    }

    private RuntimeWrite runtimeWrite(String region, String name) {
        String account = regionResolver != null ? regionResolver.getAccountId()
                : config != null ? config.defaultAccountId() : "";
        String key = account + "/" + region + "/" + name;
        try {
            runtimeWrites.acquire(key);
            return new RuntimeWrite(key);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for a Classic load-balancer update", failure);
        }
    }

    private final class RuntimeWrite implements AutoCloseable {
        private final String key;

        private RuntimeWrite(String key) {
            this.key = key;
        }

        @Override
        public void close() {
            if (key != null) {
                runtimeWrites.release(key);
            }
        }
    }

    private void refreshZonesFromSubnets(String region, ClassicLoadBalancer lb) {
        if (lb.getSubnets().isEmpty()) {
            lb.setAvailabilityZones(new ArrayList<>());
            return;
        }
        Map<String, Subnet> byId = resolveSubnets(region, lb.getSubnets());
        lb.setVpcId(singleVpcId(byId.values()));
        lb.setAvailabilityZones(byId.values().stream()
                .map(Subnet::getAvailabilityZone)
                .distinct()
                .collect(Collectors.toCollection(ArrayList::new)));
    }

    private Map<String, Subnet> resolveSubnets(String region, List<String> subnetIds) {
        Map<String, Subnet> byId = ec2Service.describeSubnets(region, subnetIds, Map.of()).stream()
                .collect(Collectors.toMap(Subnet::getSubnetId, s -> s, (l, r) -> l,
                        LinkedHashMap::new));
        for (String subnetId : subnetIds) {
            if (!byId.containsKey(subnetId)) {
                throw new AwsException("SubnetNotFound",
                        "The subnet ID '" + subnetId + "' does not exist", 400);
            }
        }
        Set<String> zones = new LinkedHashSet<>();
        for (Subnet subnet : byId.values()) {
            if (!zones.add(subnet.getAvailabilityZone())) {
                throw new AwsException("InvalidConfigurationRequest",
                        "A load balancer can attach at most one subnet per Availability Zone.", 409);
            }
        }
        return byId;
    }

    private static String singleVpcId(Collection<Subnet> subnets) {
        Set<String> vpcIds = subnets.stream()
                .map(Subnet::getVpcId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (vpcIds.size() > 1) {
            // CreateLoadBalancer's own Errors table documents InvalidConfigurationRequest at 409,
            // not 400: a client that retries on 409 but fails hard on 400 needs the real status.
            throw new AwsException("InvalidConfigurationRequest",
                    "All subnets must belong to the same VPC.", 409);
        }
        return vpcIds.isEmpty() ? null : vpcIds.iterator().next();
    }

    private String dnsSuffix() {
        if (config == null) {
            return EmbeddedDnsServer.DEFAULT_SUFFIX;
        }
        return config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX);
    }

    private static String randomHex() {
        byte[] bytes = new byte[5];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * Rejects a load balancer name AWS would reject.
     *
     * <p>{@code LoadBalancerName} is a required member, and required means present — the model
     * declares no {@code min} on {@code AccessPointName}, so an empty string is a missing name
     * only in the sense that the member was not supplied. The 32-character ceiling and the
     * alphanumeric-and-hyphen rule are AWS's documented constraints for Classic names.
     */
    private static void validateName(String name) {
        if (name == null) {
            throw new AwsException("ValidationError",
                    "LoadBalancerName is required for load balancer.", 400);
        }
        if (name.isEmpty() || name.length() > 32) {
            throw new AwsException("ValidationError",
                    "LoadBalancerName must be between 1 and 32 characters long.", 400);
        }
        if (!name.matches("[a-zA-Z0-9-]+")) {
            throw new AwsException("ValidationError",
                    "LoadBalancerName '" + name + "' contains invalid characters. Use alphanumeric "
                            + "characters and hyphens.", 400);
        }
        if (name.startsWith("-") || name.endsWith("-")) {
            throw new AwsException("ValidationError",
                    "LoadBalancerName '" + name + "' cannot start or end with a hyphen.", 400);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Takes no monitor of this service, which is what keeps the ordering with IAM one way: the
     * delete calls this while holding its certificate lock. Safe without one because both maps
     * walked here are concurrent and the listener list iterates a snapshot.
     */
    @Override
    public List<Reference> serverCertificateReferences() {
        List<Reference> references = new ArrayList<>();
        for (ListenerCertificate served : listenerCertificates()) {
            references.add(new Reference(served.certificateId(),
                    "load balancer " + served.loadBalancer().getLoadBalancerName()));
        }
        return references;
    }

    /**
     * The ACM certificates the listeners serve, each held by its load balancer, so ACM lists the load
     * balancer in {@code InUseBy} and refuses to delete the certificate. Like
     * {@link #serverCertificateReferences} it takes no monitor of this service.
     */
    public List<CertificateReference> acmCertificateReferences() {
        List<CertificateReference> references = new ArrayList<>();
        for (ListenerCertificate served : listenerCertificates()) {
            ClassicLoadBalancer lb = served.loadBalancer();
            String loadBalancerArn = AwsArnUtils.Arn.of("elasticloadbalancing", lb.getRegion(),
                    lb.getAccountId(), ElbResourceType.LOAD_BALANCER.prefix() + lb.getLoadBalancerName()).toString();
            references.add(new CertificateReference(served.certificateId(), loadBalancerArn));
        }
        return references;
    }

    private record ListenerCertificate(ClassicLoadBalancer loadBalancer, String certificateId) {
    }

    /** Every certificate a listener names, skipping the empty id Terraform sends for a plain listener. */
    private List<ListenerCertificate> listenerCertificates() {
        List<ListenerCertificate> served = new ArrayList<>();
        for (Map<String, ClassicLoadBalancer> regionLbs : loadBalancers.values()) {
            for (ClassicLoadBalancer lb : regionLbs.values()) {
                for (ClassicListener listener : lb.getListeners()) {
                    String certificateId = listener.getSslCertificateId();
                    if (certificateId != null && !certificateId.isBlank()) {
                        served.add(new ListenerCertificate(lb, certificateId));
                    }
                }
            }
        }
        return served;
    }

    private static AwsException duplicateLoadBalancerName(String name) {
        return new AwsException("DuplicateLoadBalancerName",
                "Load balancer named " + name + " already exists and is not compatible with the "
                        + "requested configuration.", 400);
    }

    /**
     * Runs a listener write under {@link CertificateReferenceResolver#runWhileHeld}, so an IAM
     * server certificate it records cannot be deleted between the check and the write. The
     * callers re-check inside the guard: the fail-fast check above it keeps the error precedence
     * AWS has, and only the one under the guard is atomic with the commit.
     *
     * <p>This class's own invariants do not ride on that lock. The unique load balancer name is
     * carried by {@code putIfAbsent} and the listener list by {@link #listenerLock}, both of
     * which hold whether or not IAM is present, which is what the unit tests build.
     */
    private void whileCertificatesHeld(List<ClassicListener> listeners, Runnable action) {
        certificates.runWhileHeld(certificateIdsOf(listeners), action);
    }

    private void requireCertificates(String region, List<ClassicListener> listeners) {
        for (ClassicListener listener : listeners) {
            String certificateId = listener.getSslCertificateId();
            if (certificateId == null || (certificateId.isBlank() && !terminatesTls(listener))) {
                continue;
            }
            if (!certificates.exists(region, certificateId)) {
                throw new AwsException("CertificateNotFound",
                        "Server Certificate not found for the key: " + certificateId, 400);
            }
        }
    }

    private static boolean terminatesTls(ClassicListener listener) {
        return "HTTPS".equalsIgnoreCase(listener.getProtocol()) || "SSL".equalsIgnoreCase(listener.getProtocol());
    }

    private static List<String> certificateIdsOf(List<ClassicListener> listeners) {
        List<String> certificateIds = new ArrayList<>();
        for (ClassicListener listener : listeners) {
            if (listener.getSslCertificateId() != null) {
                certificateIds.add(listener.getSslCertificateId());
            }
        }
        return certificateIds;
    }

    private static void validateListener(ClassicListener listener) {
        if (listener.getProtocol() == null || listener.getLoadBalancerPort() == null
                || listener.getInstancePort() == null) {
            throw new AwsException("ValidationError",
                    "Protocol, LoadBalancerPort and InstancePort are required for each listener.", 400);
        }
        if (listener.getInstancePort() < 1 || listener.getInstancePort() > 65535) {
            throw new AwsException("ValidationError",
                    "InstancePort must be between 1 and 65535.", 400);
        }
        if (listener.getLoadBalancerPort() < 1 || listener.getLoadBalancerPort() > 65535) {
            throw new AwsException("ValidationError",
                    "LoadBalancerPort must be between 1 and 65535.", 400);
        }
    }

    /**
     * Rejects a health check outside the ranges the model declares — {@code Interval} 5–300,
     * {@code Timeout} 2–60, both thresholds 2–10 — and one with no {@code Target}, which the model
     * marks required.
     */
    private static void validateHealthCheck(ClassicHealthCheck hc) {
        if (hc.getTarget() == null || hc.getTarget().isBlank()) {
            throw new AwsException("ValidationError",
                    "HealthCheck.Target is required.", 400);
        }
        ElbClassicHealthChecker.Target target = ElbClassicHealthChecker.Target.parse(hc.getTarget());
        if (target == null || target.port() < 1 || target.port() > 65535) {
            // A target the checker cannot read is never probed.
            throw new AwsException("ValidationError",
                    "HealthCheck.Target must be HTTP, HTTPS, TCP or SSL, a colon and a port between 1 and 65535,"
                            + " for example HTTP:80/health.", 400);
        }
        requireRange("HealthCheck.Interval", hc.getInterval(), 5, 300);
        requireRange("HealthCheck.Timeout", hc.getTimeout(), 2, 60);
        requireRange("HealthCheck.UnhealthyThreshold", hc.getUnhealthyThreshold(), 2, 10);
        requireRange("HealthCheck.HealthyThreshold", hc.getHealthyThreshold(), 2, 10);
    }

    private static void requireRange(String member, Integer value, int min, int max) {
        if (value == null) {
            throw new AwsException("ValidationError", member + " is required.", 400);
        }
        if (value < min || value > max) {
            throw new AwsException("ValidationError",
                    member + " must be between " + min + " and " + max + ".", 400);
        }
    }

    private static boolean sameListener(ClassicListener a, ClassicListener b) {
        return java.util.Objects.equals(a.getProtocol(), b.getProtocol())
                && java.util.Objects.equals(a.getInstancePort(), b.getInstancePort())
                && java.util.Objects.equals(a.getInstanceProtocol(), b.getInstanceProtocol())
                && java.util.Objects.equals(a.getSslCertificateId(), b.getSslCertificateId());
    }
}
