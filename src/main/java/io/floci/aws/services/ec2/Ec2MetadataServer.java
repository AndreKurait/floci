package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.dns.DnsClientVpcSource;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.NetworkListeners;
import io.floci.aws.core.common.docker.RetryTimer;
import io.floci.aws.services.ec2.Ec2InstanceCredentials.RoleDelivery;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2instanceconnect.InstanceConnectKeys;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.iam.model.SessionCredential;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.jboss.logging.Logger;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * IMDS-compatible HTTP server on port 9169 of the Floci host, at the addresses {@link Ec2MetadataBindAddresses} gives.
 * EC2 containers are launched with AWS_EC2_METADATA_SERVICE_ENDPOINT pointing here.
 *
 * Implements IMDSv2 (token-based) and IMDSv1 (no token) — containers using the
 * standard AWS SDK credential chain will hit /latest/meta-data/iam/security-credentials/
 * to obtain temporary credentials backed by the instance's IAM instance profile.
 */
@ApplicationScoped
public class Ec2MetadataServer implements DnsClientVpcSource {

    private static final Logger LOG = Logger.getLogger(Ec2MetadataServer.class);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC);
    /** IMDSv2 tokens live from one second up to six hours. */
    private static final int MAX_TOKEN_TTL_SECONDS = 21_600;
    /**
     * The request header a guest's own metadata transport adds to a token request, and the response header that then
     * names the instance's current {@code HttpPutResponseHopLimit}, read at this request so a change applies to the next
     * token. That transport, inside the guest, sends the token with this IP TTL and strips the header: the limit is
     * enforced on the guest's real packets, by its own kernel's forwarding, never answered for it here. Only a guest VM
     * instance runs that transport, so only its token responses can carry the limit; a request without the header, as
     * every AWS client sends, and any other instance's request, get AWS's response unchanged.
     */
    static final String HOP_LIMIT_REQUEST_HEADER = "x-floci-put-response-hop-limit-request";
    static final String HOP_LIMIT_HEADER = "x-floci-put-response-hop-limit";

    private static final String IDENTITY_ROLE = "ec2-instance";
    private static final String LOOPBACK = "127.0.0.1";
    private static final long DOCKER_SUBNETS_REFRESH_NANOS = 5_000_000_000L;
    private static final long MAX_REQUEST_BODY_BYTES = 4096;
    private static final String INSTANCE_TAGS_PREFIX = "/meta-data/tags/instance/";
    /** Where the gate leaves the host outside EC2 whose container sent the request. */
    private static final String HOST = MetadataHost.class.getName();
    private static final Set<String> METADATA_VERSIONS = Set.of(
            "1.0", "2007-01-19", "2007-03-01", "2007-08-29", "2007-10-10", "2007-12-15",
            "2008-02-01", "2008-09-01", "2009-04-04", "2011-01-01", "2011-05-01", "2012-01-12",
            "2014-02-25", "2014-11-05", "2015-10-20", "2016-04-19", "2016-06-30", "2016-09-02",
            "2018-03-28", "2018-05-23", "2018-08-17", "2018-09-24", "2019-10-01", "2020-08-24", "2020-10-27", "2021-01-03",
            "2021-03-23", "2021-07-15", "2022-09-24", "2024-04-11", "2025-10-04", "2026-04-15");

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final Ec2InstanceCredentials credentials;
    private final Clock clock;
    private final Map<String, String> metadataCategories = new ConcurrentHashMap<>();
    private final Provider<Ec2Service> ec2Service;

    /** IMDSv2: token value → Instance */
    private final Map<String, SessionToken> tokens = new ConcurrentHashMap<>();
    /** IMDSv1 fallback: container bridge IP → Instance */
    private final Map<String, Instance> containerIpToInstance = new ConcurrentHashMap<>();
    /** The task that registered an ECS container address, so releasing another task leaves it alone. */
    private final Map<String, String> containerIpOwners = new ConcurrentHashMap<>();
    /**
     * ECS task containers about to start, by container id. Docker assigns the address at start, so a
     * request from an address IMDS does not know yet is matched against these before it is refused.
     */
    private final Map<String, PendingContainer> pendingContainers = new ConcurrentHashMap<>();
    /** IMDS registrations may survive a stopped workload in a retained helper namespace. */
    // Keep revocation visible to in-flight restarts without retaining discarded instances.
    private final Map<Instance, DnsSuspension> dnsSuspendedInstances =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Set<Instance> credentialsRevoked = Collections.newSetFromMap(
            Collections.synchronizedMap(new WeakHashMap<>()));
    /** Cluster nodes whose instance-profile identity their registrar synthesizes rather than IAM holding it. */
    private final Set<Instance> synthesizedProfiles = ConcurrentHashMap.newKeySet();
    /**
     * The relays that name each caller in X-Forwarded-For, by address, each with the callers it may name: the header
     * is read from them alone, and only for those callers.
     */
    private final Map<String, Predicate<String>> forwarders = new ConcurrentHashMap<>();

    /** The router the listeners share, set while the server is started. */
    private volatile Router router;
    /** The listeners, where {@link Ec2MetadataBindAddresses} says, or on loopback alone when it is null, as in tests. */
    private final NetworkListeners listeners;
    /** Reads Docker's network subnets; none outside CDI unless a test sets its own. */
    private volatile Supplier<List<String>> dockerSubnetSource = List::of;
    /** Docker's network subnets as last read, with when; replaced whole, so a reader sees one read. */
    private volatile DockerSubnets dockerSubnets = DockerSubnets.NONE;
    /** The read of Docker's networks under way, null when none is; guarded by this server's monitor. */
    private Future<DockerSubnets> dockerSubnetsRead;
    /** How many refusals wait for {@link #dockerSubnetsRead}; guarded by this server's monitor. */
    private int dockerSubnetsReadWaiters;
    private final InstanceConnectKeys instanceConnect;

    @Inject
    public Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, ServiceRoleAuthorizer roles,
                             InstanceConnectKeys instanceConnect, Provider<Ec2Service> ec2Service,
                             Ec2MetadataBindAddresses bindAddresses, ContainerLifecycleManager lifecycleManager) {
        this(vertx, config, iamService, roles, Clock.systemUTC(), instanceConnect, ec2Service, bindAddresses);
        dockerSubnetSource(() -> BridgeGatewayRelay.subnetsOf(
                lifecycleManager.getDockerClient().listNetworksCmd().exec()));
    }

    /** Where the explanation of a refusal may go: Docker's networks, read off the event loop. Tests set their own. */
    void dockerSubnetSource(Supplier<List<String>> source) {
        this.dockerSubnetSource = source;
    }

    /** A server that hands out no instance's role, as nothing says whether EC2 may assume it. */
    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, InstanceConnectKeys instanceConnect) {
        this(vertx, config, iamService, null, instanceConnect);
    }

    public Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, ServiceRoleAuthorizer roles,
                      InstanceConnectKeys instanceConnect) {
        this(vertx, config, iamService, roles, Clock.systemUTC(), instanceConnect, null, null);
    }

    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, ServiceRoleAuthorizer roles,
                      Clock clock, InstanceConnectKeys instanceConnect, Provider<Ec2Service> ec2Service,
                      Ec2MetadataBindAddresses bindAddresses) {
        this(vertx, config, iamService, roles, clock, instanceConnect, ec2Service, bindAddresses, null);
    }

    /** {@code retryTimer} schedules the retries of a failed network read; null means Vert.x timers. */
    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, ServiceRoleAuthorizer roles,
                      Clock clock, InstanceConnectKeys instanceConnect, Provider<Ec2Service> ec2Service,
                      Ec2MetadataBindAddresses bindAddresses, RetryTimer retryTimer) {
        this.listeners = new NetworkListeners(vertx, "EC2 IMDS server",
                () -> bindAddresses == null ? List.of(LOOPBACK) : bindAddresses.resolve(),
                () -> bindAddresses == null ? null : bindAddresses.membershipSource(), retryTimer);
        this.vertx = vertx;
        this.config = config;
        this.credentials = new Ec2InstanceCredentials(iamService, roles);
        this.clock = clock;
        this.instanceConnect = instanceConnect;
        this.ec2Service = ec2Service;
    }

    /** Admits each connection as the host's listener addresses decide, before any route; every one outside CDI. */
    private volatile ConnectionAdmission admission = ConnectionAdmission.ALL;

    /** The host's listener addresses, whose bridge-side admission every IMDS connection passes first. */
    @Inject
    void hostListeners(HostListenerAddresses addresses) {
        this.admission = addresses == null ? ConnectionAdmission.ALL : addresses;
    }

    /** The containers that stand for hosts outside EC2; null outside CDI unless a test sets its own. */
    private volatile MetadataHosts hosts;

    @Inject
    void hosts(MetadataHosts hosts) {
        this.hosts = hosts;
    }

    /** Signs the identity documents; one of its own outside CDI. */
    private volatile InstanceIdentitySignature identitySignature = new InstanceIdentitySignature();

    @Inject
    void identitySignature(InstanceIdentitySignature signature) {
        this.identitySignature = signature;
    }

    /** EC2 Instance Connect's signing material, for installing its trust anchor in guests; empty in tests. */
    public Optional<InstanceConnectKeys> instanceConnect() {
        return Optional.ofNullable(instanceConnect);
    }

    /**
     * Trusts the relay at {@code address}, which holds 169.254.169.254 for containers that cannot hold it themselves and
     * names each caller's address in {@code X-Forwarded-For}: a request from it is answered for that caller when
     * {@code callers} accepts the caller's address, the relay's own callers only. A caller it may not name, or a header
     * from any other source, is ignored, so the request is answered for the address it came from.
     */
    public void trustForwarder(String address, Predicate<String> callers) {
        if (address != null && !address.isBlank() && callers != null) {
            forwarders.put(address, callers);
        }
    }

    /** Stops trusting the relay at {@code address}, which has gone. */
    public void distrustForwarder(String address) {
        if (address != null) {
            forwarders.remove(address);
        }
    }

    /** Registers an instance address for metadata and credential requests. */
    public void registerContainer(String containerIp, String instanceId, Instance instance) {
        if (containerIp != null && !containerIp.isBlank()) {
            synchronized (instance) {
                if (!credentialsRevoked.contains(instance)) {
                    credentials.register(instance);
                }
            }
            containerIpToInstance.put(containerIp, instance);
            LOG.debugv("IMDS: registered container {0} → instance {1}", containerIp, instanceId);
        }
    }

    /**
     * Registers an ECS task container's address on behalf of its task. A later address of the same
     * value (Docker reuses a stopped container's) replaces the owner.
     */
    public void registerContainer(String containerIp, String instanceId, Instance instance, String owner) {
        if (containerIp != null && !containerIp.isBlank()) {
            // Owner first: a release of the previous owner racing this call then finds nothing of its own.
            containerIpOwners.put(containerIp, owner);
            registerContainer(containerIp, instanceId, instance);
        }
    }

    /** Drops a pending container once its address is registered. */
    public void forgetPendingContainer(String containerId) {
        pendingContainers.remove(containerId);
    }

    /**
     * Registers an ECS task container before Docker starts it, so its process is served from its
     * first request; {@code address} resolves the container's address once it runs.
     */
    public void registerPendingContainer(String containerId, String owner, Supplier<String> address,
                                         Instance instance) {
        credentials.register(instance);
        pendingContainers.put(containerId, new PendingContainer(owner, address, instance));
    }

    /** Unregisters a task's address only while that task still owns it, and forgets its pending containers. */
    public void unregisterContainer(String containerIp, Instance instance, String owner) {
        // The owner entry goes only with the mapping it guards: the caller asks every instance in turn.
        if (containerIp != null && instance != null && owner.equals(containerIpOwners.get(containerIp))
                && containerIpToInstance.remove(containerIp, instance)) {
            containerIpOwners.remove(containerIp, owner);
        }
        pendingContainers.values().removeIf(pending -> pending.owner().equals(owner));
    }

    private record PendingContainer(String owner, Supplier<String> address, Instance instance) {
        String addressOrNull() {
            try {
                return address.get();
            } catch (RuntimeException expected) {
                // Docker may not expose an address before startup; a later metadata request retries.
                return null;
            }
        }
    }

    /** The instance an address belongs to, resolving a pending ECS container on a miss. */
    /** ECS task containers registered before start and not yet matched or released. */
    public int pendingContainerCount() {
        return pendingContainers.size();
    }

    Instance instanceForAddress(String remoteIp) {
        Instance inst = containerIpToInstance.get(remoteIp);
        if (inst != null || pendingContainers.isEmpty()) {
            return inst;
        }
        for (Map.Entry<String, PendingContainer> entry : pendingContainers.entrySet()) {
            PendingContainer pending = entry.getValue();
            if (remoteIp.equals(pending.addressOrNull()) && pendingContainers.remove(entry.getKey(), pending)) {
                containerIpToInstance.put(remoteIp, pending.instance());
                containerIpOwners.put(remoteIp, pending.owner());
                return pending.instance();
            }
        }
        return null;
    }

    /**
     * Serves an instance's current record after its network interfaces change, so an interface
     * attached to (or detached from) a running instance appears in (or leaves) its
     * {@code network/interfaces/macs/} answers, as on EC2. Addresses and sessions keep their keys.
     */
    public void refreshInstance(Instance instance) {
        if (instance == null || instance.getInstanceId() == null) {
            return;
        }
        Set<Instance> previous = ConcurrentHashMap.newKeySet();
        containerIpToInstance.values().stream().filter(known -> sameInstance(known, instance)).forEach(previous::add);
        tokens.values().stream().map(SessionToken::instance)
                .filter(known -> sameInstance(known, instance)).forEach(previous::add);
        pendingContainers.values().stream().map(PendingContainer::instance)
                .filter(known -> sameInstance(known, instance)).forEach(previous::add);
        for (Instance known : previous) {
            synchronized (credentialsRevoked) {
                if (credentialsRevoked.contains(known)) {
                    credentialsRevoked.add(instance);
                }
            }
            credentials.refresh(known, instance);
            synchronized (dnsSuspendedInstances) {
                DnsSuspension suspension = dnsSuspendedInstances.get(known);
                if (suspension != null) {
                    dnsSuspendedInstances.putIfAbsent(instance, suspension);
                }
            }
            if (known != instance && synthesizedProfiles.remove(known)) {
                synthesizedProfiles.add(instance);
            }
        }
        containerIpToInstance.replaceAll((address, known) -> sameInstance(known, instance) ? instance : known);
        tokens.replaceAll((token, session) -> sameInstance(session.instance(), instance)
                ? new SessionToken(instance, session.expiresAt()) : session);
        pendingContainers.replaceAll((id, pending) -> sameInstance(pending.instance(), instance)
                ? new PendingContainer(pending.owner(), pending.address(), instance) : pending);
    }

    private static boolean sameInstance(Instance known, Instance current) {
        return Objects.equals(known.getInstanceId(), current.getInstanceId())
                && Objects.equals(known.getOwnerId(), current.getOwnerId())
                && Objects.equals(known.getRegion(), current.getRegion());
    }

    /** Called by Ec2ContainerManager when a container is terminated. */
    public void unregisterContainer(String containerIp, Instance instance) {
        if (containerIp != null && instance != null) {
            containerIpToInstance.remove(containerIp, instance);
        }
    }

    void rollbackContainerRegistration(String containerIp, Instance instance) {
        containerIpToInstance.remove(containerIp, instance);
        if (!containerIpToInstance.containsValue(instance)) {
            credentials.unregister(instance);
            tokens.values().removeIf(token -> token.instance() == instance);
        }
    }

    /** Reconcile every Docker attachment without retaining stale addresses after restart. */
    public void reconcileContainerAddresses(Set<String> addresses, Instance instance) {
        for (String address : addresses) {
            registerContainer(address, instance.getInstanceId(), instance);
        }
        containerIpToInstance.entrySet().removeIf(entry ->
                entry.getValue() == instance && !addresses.contains(entry.getKey()));
    }

    /**
     * Registers a cluster node that another service synthesizes instead of EC2 launching it. Its
     * instance-profile ARN and ID are the registrar's own, so {@code iam/info} reports them while IAM
     * holds no such profile.
     */
    public void reconcileClusterNodeAddresses(Set<String> addresses, Instance instance) {
        synthesizedProfiles.add(instance);
        reconcileContainerAddresses(addresses, instance);
    }

    public void unregisterInstance(Instance instance) {
        if (instance != null) {
            suspendDns(instance);
            containerIpToInstance.entrySet().removeIf(entry -> entry.getValue() == instance);
            synthesizedProfiles.remove(instance);
            credentials.unregister(instance);
            tokens.values().removeIf(token -> token.instance() == instance);
            containerIpOwners.keySet().retainAll(containerIpToInstance.keySet());
            pendingContainers.values().removeIf(pending -> pending.instance() == instance);
        }
    }

    /** Revoke guest authentication independently of its retained Docker address ownership. */
    void revokeInstanceCredentials(Instance instance) {
        Set<Instance> snapshots = ConcurrentHashMap.newKeySet();
        snapshots.add(instance);
        containerIpToInstance.values().stream().filter(known -> sameInstance(known, instance))
                .forEach(snapshots::add);
        pendingContainers.values().stream().map(PendingContainer::instance)
                .filter(known -> sameInstance(known, instance)).forEach(snapshots::add);
        tokens.values().stream().map(SessionToken::instance)
                .filter(known -> sameInstance(known, instance)).forEach(snapshots::add);
        for (Instance snapshot : snapshots) {
            synchronized (snapshot) {
                credentialsRevoked.add(snapshot);
                credentials.unregister(snapshot);
            }
        }
        tokens.values().removeIf(token -> sameInstance(token.instance(), instance));
    }

    static final class DnsSuspension {
    }

    DnsSuspension suspendDns(Instance instance) {
        DnsSuspension suspension = new DnsSuspension();
        if (instance == null) {
            return suspension;
        }
        synchronized (dnsSuspendedInstances) {
            Set<Instance> snapshots = new HashSet<>();
            snapshots.add(instance);
            containerIpToInstance.values().stream().filter(known -> sameDnsInstance(known, instance))
                    .forEach(snapshots::add);
            pendingContainers.values().stream().map(PendingContainer::instance)
                    .filter(known -> sameDnsInstance(known, instance)).forEach(snapshots::add);
            dnsSuspendedInstances.keySet().stream().filter(known -> sameDnsInstance(known, instance))
                    .forEach(snapshots::add);
            snapshots.forEach(snapshot -> dnsSuspendedInstances.put(snapshot, suspension));
        }
        return suspension;
    }

    void suspendContainerDns(String containerId) {
        if (containerId == null || containerId.isBlank()) {
            return;
        }
        for (Instance instance : containerIpToInstance.values()) {
            synchronized (instance) {
                if (containerId.equals(instance.getDockerContainerId())) {
                    suspendDns(instance);
                }
            }
        }
    }

    DnsSuspension dnsSuspension(Instance instance) {
        return dnsSuspendedInstances.get(instance);
    }

    void resumeDns(Instance instance, DnsSuspension suspension) {
        if (instance != null && suspension != null) {
            synchronized (dnsSuspendedInstances) {
                dnsSuspendedInstances.entrySet().removeIf(entry -> entry.getValue() == suspension
                        && sameDnsInstance(entry.getKey(), instance));
            }
        }
    }

    private static boolean sameDnsInstance(Instance known, Instance current) {
        return known != null && (known == current
                || current.getInstanceId() != null && sameInstance(known, current));
    }

    @Override
    public Optional<ClientVpc> vpcForClient(String clientAddress) {
        if (clientAddress == null || clientAddress.isBlank()) {
            return Optional.empty();
        }
        Instance instance = containerIpToInstance.get(clientAddress);
        if (instance == null || dnsSuspendedInstances.containsKey(instance) || instance.getOwnerId() == null || instance.getOwnerId().isBlank()
                || instance.getRegion() == null || instance.getRegion().isBlank()
                || instance.getVpcId() == null || instance.getVpcId().isBlank()) {
            return Optional.empty();
        }
        ClientVpc origin = new ClientVpc(instance.getOwnerId(), instance.getRegion(), instance.getVpcId());
        if (dnsSuspendedInstances.containsKey(instance) || containerIpToInstance.get(clientAddress) != instance) {
            return Optional.empty();
        }
        return Optional.of(origin);
    }

    @Override
    public Optional<String> availabilityZoneForClient(String clientAddress) {
        return vpcForClient(clientAddress).map(origin -> containerIpToInstance.get(clientAddress))
                .map(Instance::getPlacement).map(Placement::getAvailabilityZone);
    }

    Optional<Instance> registeredContainer(String containerIp) {
        return Optional.ofNullable(containerIpToInstance.get(containerIp));
    }

    public CompletableFuture<Void> start() {
        return route() ? listeners.start(router, config.services().ec2().imdsPort())
                : CompletableFuture.completedFuture(null);
    }

    /** Builds the router and watches Floci's networks; false when the server was started already. */
    private synchronized boolean route() {
        if (this.router != null) {
            return false;
        }
        Router router = Router.router(vertx);
        // First the host's listener admission: on a bridge-side address, as docker0's or the EC2 control network's
        // gateway, a source on no Docker network is closed, as a LAN host routing that address here would be.
        router.route().handler(ConnectionAdmission.routing(vertx, admission));
        // One gate before every route, method and unknown path: a source registered to no instance gets the refusal
        // and nothing else, its body unread. Then instance options apply, including to issuing tokens; methods IMDS
        // does not serve retain the router's answers when the instance permits metadata access.
        router.route().handler(this::enforceMetadataOptions);
        // IMDS takes no request bodies, so a registered caller may send only a small one.
        router.route().handler(BodyHandler.create().setBodyLimit(MAX_REQUEST_BODY_BYTES));

        // IMDSv2 token endpoint
        router.put("/latest/api/token").handler(this::handleToken);
        router.put("/:metadataVersion/api/token").handler(ctx -> ctx.response().setStatusCode(403).end());

        // Metadata endpoints
        metadataGet(router, "meta-data/instance-id", "1.0").handler(ctx -> handleText(ctx, inst -> inst.getInstanceId()));
        metadataGet(router, "meta-data/ami-id", "1.0").handler(ctx -> handleText(ctx, inst -> inst.getImageId()));
        metadataGet(router, "meta-data/ami-launch-index", "1.0").handler(ctx ->
                handleText(ctx, inst -> Integer.toString(inst.getAmiLaunchIndex())));
        metadataGet(router, "meta-data/instance-type", "2007-08-29")
                .handler(ctx -> handleText(ctx, inst -> inst.getInstanceType()));
        metadataGet(router, "meta-data/local-ipv4", "1.0").handler(ctx -> handleText(ctx, inst -> inst.getPrivateIpAddress()));
        metadataGet(router, "meta-data/public-ipv4", "2007-01-19")
                .handler(ctx -> handleText(ctx, inst -> inst.getPublicIpAddress()));
        metadataGet(router, "meta-data/public-hostname", "2007-01-19")
                .handler(ctx -> handleText(ctx, inst -> inst.getPublicDnsName()));
        metadataGet(router, "meta-data/local-hostname", "2007-01-19")
                .handler(ctx -> handleText(ctx, inst -> inst.getPrivateDnsName()));
        metadataGet(router, "meta-data/hostname", "1.0").handler(ctx -> handleText(ctx, inst -> inst.getPrivateDnsName()));
        metadataGet(router, "meta-data/mac", "2011-01-01").handler(ctx -> handleMac(ctx));
        metadataGet(router, "meta-data/security-groups", "1.0").handler(ctx -> handleSecurityGroups(ctx));
        // IPv6: the primary interface's address, and per interface (keyed by MAC) its addresses and the IPv6
        // blocks of its subnet and VPC. Each answers 404 for an interface without IPv6.
        metadataGet(router, "meta-data/ipv6", "2021-01-03")
                .handler(ctx -> handleText(ctx, Ec2MetadataServer::primaryIpv6));
        versionedGet(router, "meta-data/block-device-mapping", "2007-12-15")
                .blockingHandler(this::handleBlockDeviceMapping);
        metadataGet(router, "meta-data/block-device-mapping/", "2007-12-15")
                .blockingHandler(this::handleBlockDeviceMapping);
        metadataGet(router, "meta-data/block-device-mapping/:entry", "2007-12-15")
                .blockingHandler(this::handleBlockDeviceMapping);
        // Only the directory form is a category: network/interfaces/ lists "macs/", never "macs" beside it as well.
        versionedGet(router, "meta-data/network/interfaces/macs", "2011-01-01").blockingHandler(this::handleMacListing);
        metadataGet(router, "meta-data/network/interfaces/macs/", "2011-01-01").blockingHandler(this::handleMacListing);
        metadataGet(router, "meta-data/network/interfaces/macs/:mac/ipv6s", "2016-06-30")
                .blockingHandler(ctx -> handleInterfaceIpv6(ctx, InstanceNetworkInterface::getIpv6Addresses));
        metadataGet(router, "meta-data/network/interfaces/macs/:mac/subnet-ipv6-cidr-blocks", "2016-06-30")
                .blockingHandler(ctx -> handleInterfaceIpv6(ctx, InstanceNetworkInterface::getSubnetIpv6CidrBlocks));
        metadataGet(router, "meta-data/network/interfaces/macs/:mac/vpc-ipv6-cidr-blocks", "2016-06-30")
                .blockingHandler(ctx -> handleInterfaceIpv6(ctx, InstanceNetworkInterface::getVpcIpv6CidrBlocks));
        // The per-interface categories of the EC2 User Guide's "Instance metadata categories", for every
        // interface the instance holds, the device-index-1 interface AttachNetworkInterface adds included.
        metadataGet(router, "meta-data/network/interfaces/macs/:mac/", "2011-01-01")
                .blockingHandler(this::handleInterfaceListing);
        INTERFACE_CATEGORIES.forEach((category, values) ->
                metadataGet(router, "meta-data/network/interfaces/macs/:mac/" + category,
                        "local-hostname".equals(category) ? "2007-01-19" : "2011-01-01")
                        .blockingHandler(ctx -> handleInterfaceIpv6(ctx, values)));
        metadataGet(router, "meta-data/network/interfaces/macs/*", "2011-01-01")
                .blockingHandler(this::handleNetworkMetadata);
        metadataGet(router, "meta-data/placement/availability-zone", "2008-02-01").handler(ctx -> handleText(ctx, inst ->
                inst.getPlacement() != null
                        ? inst.getPlacement().getAvailabilityZone()
                        : config.defaultAvailabilityZone()));
        metadataGet(router, "meta-data/placement/availability-zone-id", "2019-10-01")
                .handler(ctx -> handleText(ctx, inst ->
                        AvailabilityZoneIds.forZoneName(inst.getRegion(), availabilityZone(inst))));
        metadataGet(router, "meta-data/placement/region", "2020-08-24")
                .handler(ctx -> handleText(ctx, inst -> inst.getRegion()));
        metadataGet(router, "meta-data/placement/group-name", "2020-08-24")
                .handler(ctx -> handleText(ctx, inst -> placement(inst, Placement::getGroupName)));
        metadataGet(router, "meta-data/placement/partition-number", "2020-08-24")
                .handler(ctx -> handleText(ctx, inst -> placement(inst, Placement::getPartitionNumber)));
        metadataGet(router, "meta-data/placement/host-id", "2020-08-24")
                .handler(ctx -> handleText(ctx, inst -> placement(inst, Placement::getHostId)));
        versionedGet(router, "meta-data/services", "2014-02-25").handler(this::handleServicesListing);
        versionedGet(router, "meta-data/services/", "2014-02-25").handler(this::handleServicesListing);
        metadataGet(router, "meta-data/services/partition", "2015-10-20")
                .handler(ctx -> handleText(ctx, inst -> AwsRegions.partitionFor(inst.getRegion())));
        metadataGet(router, "meta-data/services/domain", "2014-02-25")
                .handler(ctx -> handleText(ctx, inst -> AwsRegions.dnsSuffixFor(inst.getRegion())));
        metadataGet(router, "meta-data/iam/info", "2012-01-12").handler(ctx -> handleIamInfo(ctx));
        versionedGet(router, "meta-data/iam/security-credentials", "2012-01-12")
                .handler(ctx -> handleCredentialsList(ctx));
        metadataGet(router, "meta-data/iam/security-credentials/", "2012-01-12").handler(ctx -> handleCredentialsList(ctx));
        metadataGet(router, "meta-data/iam/security-credentials/:role", "2012-01-12").handler(ctx -> handleCredentials(ctx));
        versionedGet(router, "meta-data/identity-credentials", "2018-05-23").handler(ctx -> handleListing(ctx, "ec2/"));
        versionedGet(router, "meta-data/identity-credentials/", "2018-05-23").handler(ctx -> handleListing(ctx, "ec2/"));
        versionedGet(router, "meta-data/identity-credentials/ec2", "2018-05-23")
                .handler(ctx -> handleListing(ctx, "info\nsecurity-credentials/"));
        versionedGet(router, "meta-data/identity-credentials/ec2/", "2018-05-23")
                .handler(ctx -> handleListing(ctx, "info\nsecurity-credentials/"));
        metadataGet(router, "meta-data/identity-credentials/ec2/info", "2018-05-23").handler(ctx -> handleIdentityInfo(ctx));
        versionedGet(router, "meta-data/identity-credentials/ec2/security-credentials", "2018-05-23")
                .handler(ctx -> handleListing(ctx, IDENTITY_ROLE));
        versionedGet(router, "meta-data/identity-credentials/ec2/security-credentials/", "2018-05-23")
                .handler(ctx -> handleListing(ctx, IDENTITY_ROLE));
        metadataGet(router, "meta-data/identity-credentials/ec2/security-credentials/" + IDENTITY_ROLE, "2018-05-23")
                .handler(ctx -> handleIdentityCredentials(ctx));
        versionedGet(router, "meta-data/tags/instance", "2021-03-23").handler(ctx -> handleInstanceTagKeys(ctx));
        metadataGet(router, "meta-data/tags/instance/", "2021-03-23").handler(ctx -> handleInstanceTagKeys(ctx));
        metadataGet(router, "meta-data/tags/instance/*", "2021-03-23").handler(ctx -> handleInstanceTagValue(ctx));
        metadataGet(router, "user-data", "1.0").handler(ctx -> handleUserData(ctx));
        metadataGet(router, "dynamic/instance-identity/document", "2009-04-04").handler(ctx -> handleIdentityDocument(ctx));
        // Blocking: the first signature makes the RSA key pair.
        metadataGet(router, "dynamic/instance-identity/signature", "2009-04-04").blockingHandler(ctx ->
                handleText(ctx, inst -> identitySignature.of(identityDocument(inst))));
        metadataGet(router, "meta-data/public-keys/0/openssh-key", "1.0").handler(ctx ->
                handleText(ctx, inst -> inst.getKeyPairPublicKey()));
        // EC2 Instance Connect. The agent probes active-keys with HEAD before fetching it. Blocking
        // handlers: the first call generates RSA key pairs and every one signs, which must not stall the event loop.
        router.route("/latest/meta-data/managed-ssh-keys/active-keys/:user").method(HttpMethod.GET)
                .method(HttpMethod.HEAD).blockingHandler(this::handleManagedSshKeys);
        router.get("/latest/meta-data/managed-ssh-keys/signer-cert").blockingHandler(ctx -> handleInstanceConnect(ctx,
                (keys, inst) -> keys.signerCertificateChain(inst.getRegion())));
        router.get("/latest/meta-data/managed-ssh-keys/signer-ocsp").blockingHandler(ctx -> handleInstanceConnect(ctx,
                (keys, inst) -> String.join("\n", keys.ocspStaples(inst.getRegion()).keySet())));
        router.get("/latest/meta-data/managed-ssh-keys/signer-ocsp/:fingerprint").blockingHandler(ctx -> handleInstanceConnect(ctx,
                (keys, inst) -> keys.ocspStaples(inst.getRegion()).get(ctx.pathParam("fingerprint"))));
        Set<String> directories = new TreeSet<>();
        for (String category : metadataCategories.keySet()) {
            for (int separator = category.lastIndexOf('/'); separator > 0;
                    separator = category.lastIndexOf('/', separator - 1)) {
                directories.add(category.substring(0, separator + 1));
            }
        }
        for (String directory : directories) {
            router.get("/:metadataVersion" + directory).handler(this::handleDirectory);
            router.get("/:metadataVersion" + directory.substring(0, directory.length() - 1))
                    .handler(this::handleDirectory);
        }

        this.router = router;
        return true;
    }

    /**
     * Opens a listener on each address {@link Ec2MetadataBindAddresses} now gives and closes the rest
     * ({@link NetworkListeners#sync}).
     */
    public CompletableFuture<Void> syncListeners() {
        return listeners.sync();
    }

    /**
     * Completes once the server listens on {@code address}, or on every address; fails with why when it does not
     * ({@link NetworkListeners#listeningOn}).
     */
    public CompletableFuture<Void> listeningOn(String address) {
        return listeners.listeningOn(address);
    }

    /** The addresses the server listens on or is opening a listener on. */
    Set<String> listenAddresses() {
        return listeners.addresses();
    }

    private Route metadataGet(Router router, String path, String firstVersion) {
        if (!path.contains(":") && !path.contains("*")) {
            metadataCategories.put("/" + path, firstVersion);
        }
        return versionedGet(router, path, firstVersion);
    }

    private static Route versionedGet(Router router, String path, String firstVersion) {
        return router.get("/:metadataVersion/" + path).handler(ctx -> {
            if (supportsVersion(ctx, firstVersion)) {
                ctx.next();
            } else {
                ctx.response().setStatusCode(404).end();
            }
        });
    }

    private static boolean supportsVersion(RoutingContext ctx, String firstVersion) {
        String version = ctx.pathParam("metadataVersion");
        return "latest".equals(version)
                || (METADATA_VERSIONS.contains(version) && version.compareTo(firstVersion) >= 0);
    }

    private void handleServicesListing(RoutingContext ctx) {
        handleListing(ctx, supportsVersion(ctx, "2015-10-20") ? "domain\npartition" : "domain");
    }

    public synchronized void stop() {
        credentials.clear();
        tokens.clear();
        containerIpToInstance.clear();
        containerIpOwners.clear();
        pendingContainers.clear();
        dnsSuspendedInstances.clear();
        credentialsRevoked.clear();
        synthesizedProfiles.clear();
        forwarders.clear();
        listeners.stop();
        router = null;
    }

    private void handleDirectory(RoutingContext ctx) {
        if (!supportsVersion(ctx, "1.0")) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        Instance instance = resolveInstance(ctx);
        if (instance == null) {
            return;
        }
        String pathWithVersion = ctx.normalizedPath();
        String category = pathWithVersion.substring(pathWithVersion.indexOf('/', 1));
        String directory = category.endsWith("/") ? category : category + "/";
        Set<String> entries = new TreeSet<>();
        for (Map.Entry<String, String> entry : metadataCategories.entrySet()) {
            String path = entry.getKey();
            if (!path.startsWith(directory) || path.equals(directory)
                    || !supportsVersion(ctx, entry.getValue())
                    || !metadataAvailable(instance, path)) {
                continue;
            }
            String child = path.substring(directory.length());
            int separator = child.indexOf('/');
            entries.add(separator < 0 ? child : child.substring(0, separator + 1));
        }
        if (directory.equals("/meta-data/public-keys/") && !entries.isEmpty()) {
            entries = Set.of("0=" + instance.getKeyName());
        }
        if (entries.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().putHeader("content-type", "text/plain").end(String.join("\n", entries) + "\n");
    }

    /** A value of the instance's placement as its metadata gives it, null for none. */
    private static String placement(Instance instance, Function<Placement, ?> value) {
        Object held = instance.getPlacement() == null ? null : value.apply(instance.getPlacement());
        return held == null || held.toString().isEmpty() ? null : held.toString();
    }

    private boolean metadataAvailable(Instance instance, String category) {
        return switch (category) {
            case "/meta-data/ami-id" -> instance.getImageId() != null;
            case "/meta-data/instance-type" -> instance.getInstanceType() != null;
            case "/meta-data/local-ipv4" -> instance.getPrivateIpAddress() != null;
            case "/meta-data/public-ipv4" -> instance.getPublicIpAddress() != null;
            case "/meta-data/public-hostname" -> instance.getPublicDnsName() != null;
            // Listed only for an instance with an IPv6 address, as on EC2: cloud-init's EC2 datasource fetches every
            // listed key and gives up on the whole metadata on one 404.
            case "/meta-data/ipv6" -> primaryIpv6(instance) != null;
            // Listed only with an entry to answer, for the same reason: Ec2Service#blockDeviceMetadata has none for an
            // instance without a root device or a recorded device.
            case "/meta-data/block-device-mapping/" -> ec2Service != null
                    && (instance.getRootDeviceName() != null || !instance.getStartBlockDevices().isEmpty());
            case "/meta-data/placement/availability-zone-id" ->
                    AvailabilityZoneIds.forZoneName(instance.getRegion(), availabilityZone(instance)) != null;
            // Each only for an instance in a placement group, in a partition of one or on a Dedicated Host.
            case "/meta-data/placement/group-name" -> placement(instance, Placement::getGroupName) != null;
            case "/meta-data/placement/partition-number" ->
                    placement(instance, Placement::getPartitionNumber) != null;
            case "/meta-data/placement/host-id" -> placement(instance, Placement::getHostId) != null;
            case "/meta-data/hostname", "/meta-data/local-hostname" -> instance.getPrivateDnsName() != null;
            case "/meta-data/public-keys/0/openssh-key" ->
                    instance.getKeyName() != null && instance.getKeyPairPublicKey() != null;
            case "/meta-data/iam/info" -> credentials.profile(instance).isPresent()
                    || synthesizedProfiles.contains(instance) && instance.getIamInstanceProfileArn() != null
                    && !credentials.holdsProfile(instance);
            case "/meta-data/iam/security-credentials/" -> instance instanceof MetadataHost host
                    ? !hosts.roleNames(host).isEmpty() : credentials.role(instance).isPresent();
            case "/meta-data/tags/instance/" ->
                    "enabled".equals(instance.effectiveMetadataOptions().getInstanceMetadataTags());
            default -> true;
        };
    }

    // ── Token (IMDSv2) ────────────────────────────────────────────────────────

    private void handleToken(RoutingContext ctx) {
        String ttlHeader = ctx.request().getHeader("x-aws-ec2-metadata-token-ttl-seconds");
        Integer ttlSeconds = parseTokenTtl(ttlHeader);
        if (ttlSeconds == null) {
            ctx.response().setStatusCode(400).end(
                    "x-aws-ec2-metadata-token-ttl-seconds must be an integer from 1 to " + MAX_TOKEN_TTL_SECONDS);
            return;
        }

        // Only a source registered to an instance gets a token, and only from that source is it honoured.
        Instance inst = resolveInstanceByIp(ctx);
        if (inst == null) {
            refuseUnregistered(ctx);
            return;
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        synchronized (inst) {
            if (credentialsRevoked.contains(inst)) {
                refuseUnregistered(ctx);
                return;
            }
            Instant now = clock.instant();
            tokens.values().removeIf(existing -> existing.isExpiredAt(now));
            tokens.put(token, new SessionToken(inst, now.plusSeconds(ttlSeconds)));
        }

        ctx.response()
                .setStatusCode(200)
                .putHeader("x-aws-ec2-metadata-token-ttl-seconds", ttlHeader);
        if (inst.isGuestVm() && ctx.request().getHeader(HOP_LIMIT_REQUEST_HEADER) != null) {
            ctx.response().putHeader(HOP_LIMIT_HEADER, String.valueOf(putResponseHopLimit(inst)));
        }
        ctx.response().end(token);
    }

    static int putResponseHopLimit(Instance instance) {
        Integer hopLimit = instance.effectiveMetadataOptions().getHttpPutResponseHopLimit();
        return hopLimit == null ? 1 : hopLimit;
    }

    /** Returns the TTL in seconds, or null when the header is missing or outside 1..21600. */
    private static Integer parseTokenTtl(String ttlHeader) {
        if (ttlHeader == null) {
            return null;
        }
        try {
            int ttl = Integer.parseInt(ttlHeader.trim());
            return ttl >= 1 && ttl <= MAX_TOKEN_TTL_SECONDS ? ttl : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record SessionToken(Instance instance, Instant expiresAt) {
        boolean isExpiredAt(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }

    // ── Metadata helpers ──────────────────────────────────────────────────────

    @FunctionalInterface
    interface InstanceField {
        String get(Instance instance);
    }

    private void handleText(RoutingContext ctx, InstanceField field) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String value = field.get(inst);
        if (value == null) {
            ctx.response().setStatusCode(404).end("not-available");
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(value);
    }

    private void handleManagedSshKeys(RoutingContext ctx) {
        handleInstanceConnect(ctx, (keys, inst) -> keys.activeKeysDocument(inst.getRegion(),
                inst.getInstanceId(), ctx.pathParam("user")).orElse(null));
    }

    private void handleInstanceConnect(RoutingContext ctx,
                                       BiFunction<InstanceConnectKeys, Instance, String> body) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String value = instanceConnect == null ? null : body.apply(instanceConnect, inst);
        if (value == null) {
            ctx.response().setStatusCode(404).end("not-available");
            return;
        }
        ctx.response().setStatusCode(200).putHeader("content-type", "text/plain");
        if (ctx.request().method() == HttpMethod.HEAD) {
            ctx.response().putHeader("content-length", String.valueOf(value.getBytes(StandardCharsets.UTF_8).length))
                    .end();
        } else {
            ctx.response().end(value);
        }
    }

    private void handleMac(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String mac = inst.getNetworkInterfaces().isEmpty()
                ? "02:42:ac:11:00:02"
                : inst.getNetworkInterfaces().get(0).getMacAddress();
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(mac != null ? mac : "02:42:ac:11:00:02");
    }

    private void handleMacListing(RoutingContext ctx) {
        if (ec2Service != null) {
            handleNetworkMetadata(ctx);
            return;
        }
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        ctx.response().setStatusCode(200).putHeader("content-type", "text/plain").end(macListing(inst));
    }

    private void handleInterfaceIpv6(RoutingContext ctx,
                                     Function<InstanceNetworkInterface, List<String>> values) {
        if (ec2Service != null) {
            handleNetworkMetadata(ctx);
            return;
        }
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        Optional<String> answer = interfaceValues(inst, ctx.pathParam("mac"), values);
        if (answer.isEmpty()) {
            ctx.response().setStatusCode(404).end("not-available");
            return;
        }
        ctx.response().setStatusCode(200).putHeader("content-type", "text/plain").end(answer.get());
    }

    /**
     * Snapshot categories of {@code network/interfaces/macs/<mac>/}, each answered from the interface's own record.
     * The live network view also supplies the subnet and VPC IPv4 CIDRs.
     */
    static final Map<String, Function<InstanceNetworkInterface, List<String>>> INTERFACE_CATEGORIES =
            interfaceCategories();

    private static Map<String, Function<InstanceNetworkInterface, List<String>>> interfaceCategories() {
        Map<String, Function<InstanceNetworkInterface, List<String>>> categories = new LinkedHashMap<>();
        categories.put("device-number", eni -> List.of(Integer.toString(eni.getDeviceIndex())));
        categories.put("interface-id", eni -> present(eni.getNetworkInterfaceId()));
        categories.put("local-hostname", eni -> present(eni.getPrivateDnsName()));
        categories.put("local-ipv4s", eni -> present(eni.getPrivateIpAddress()));
        categories.put("mac", eni -> present(eni.getMacAddress()));
        categories.put("owner-id", eni -> present(eni.getOwnerId()));
        categories.put("security-group-ids", eni -> eni.getGroups().stream()
                .map(GroupIdentifier::getGroupId).filter(Objects::nonNull).toList());
        categories.put("security-groups", eni -> eni.getGroups().stream()
                .map(GroupIdentifier::getGroupName).filter(Objects::nonNull).toList());
        categories.put("subnet-id", eni -> present(eni.getSubnetId()));
        categories.put("vpc-id", eni -> present(eni.getVpcId()));
        return Collections.unmodifiableMap(categories);
    }

    private static List<String> present(String value) {
        return value == null || value.isBlank() ? List.of() : List.of(value);
    }

    private void handleInterfaceListing(RoutingContext ctx) {
        if (ec2Service != null) {
            handleNetworkMetadata(ctx);
            return;
        }
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        Optional<String> listing = interfaceListing(inst, ctx.pathParam("mac"));
        if (listing.isEmpty()) {
            ctx.response().setStatusCode(404).end("not-available");
            return;
        }
        ctx.response().setStatusCode(200).putHeader("content-type", "text/plain").end(listing.get());
    }

    /** {@code network/interfaces/macs/<mac>/}: the categories this interface answers, one per line. */
    static Optional<String> interfaceListing(Instance inst, String mac) {
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, Function<InstanceNetworkInterface, List<String>>> category
                : INTERFACE_CATEGORIES.entrySet()) {
            if (interfaceValues(inst, mac, category.getValue()).isPresent()) {
                names.add(category.getKey());
            }
        }
        for (String ipv6 : List.of("ipv6s", "subnet-ipv6-cidr-blocks", "vpc-ipv6-cidr-blocks")) {
            Function<InstanceNetworkInterface, List<String>> values = switch (ipv6) {
                case "ipv6s" -> InstanceNetworkInterface::getIpv6Addresses;
                case "subnet-ipv6-cidr-blocks" -> InstanceNetworkInterface::getSubnetIpv6CidrBlocks;
                default -> InstanceNetworkInterface::getVpcIpv6CidrBlocks;
            };
            if (interfaceValues(inst, mac, values).isPresent()) {
                names.add(ipv6);
            }
        }
        Collections.sort(names);
        return names.isEmpty() ? Optional.empty() : Optional.of(String.join("\n", names));
    }

    /** The primary interface's first IPv6 address, the {@code meta-data/ipv6} answer; null without one. */
    static String primaryIpv6(Instance inst) {
        for (InstanceNetworkInterface eni : inst.getNetworkInterfaces()) {
            if (eni.getDeviceIndex() == 0 && !eni.getIpv6Addresses().isEmpty()) {
                return eni.getIpv6Addresses().get(0);
            }
        }
        return null;
    }

    /** {@code network/interfaces/macs/}: one {@code <mac>/} line per interface. */
    static String macListing(Instance inst) {
        StringBuilder sb = new StringBuilder();
        for (InstanceNetworkInterface eni : inst.getNetworkInterfaces()) {
            if (eni.getMacAddress() != null) {
                sb.append(sb.isEmpty() ? "" : "\n").append(eni.getMacAddress()).append('/');
            }
        }
        return sb.toString();
    }

    /** One line per value of the interface with this MAC, or empty (404) when it has none, as IMDS answers. */
    static Optional<String> interfaceValues(Instance inst, String mac,
                                            Function<InstanceNetworkInterface, List<String>> values) {
        for (InstanceNetworkInterface eni : inst.getNetworkInterfaces()) {
            if (mac != null && mac.equalsIgnoreCase(eni.getMacAddress())) {
                List<String> found = values.apply(eni);
                return found.isEmpty() ? Optional.empty() : Optional.of(String.join("\n", found));
            }
        }
        return Optional.empty();
    }

    /** {@code block-device-mapping/}: its entries' names, or one entry's device ({@link Ec2Service#blockDeviceMetadata}). */
    private void handleBlockDeviceMapping(RoutingContext ctx) {
        Instance instance = resolveInstance(ctx);
        if (instance == null) {
            return;
        }
        Map<String, String> entries = ec2Service == null ? Map.of() : ec2Service.get().blockDeviceMetadata(instance);
        String entry = ctx.pathParam("entry");
        String value = entry == null ? String.join("\n", entries.keySet()) : entries.get(entry);
        if (value == null || value.isBlank()) {
            ctx.response().setStatusCode(404).end("not-available");
        } else {
            ctx.response().putHeader("content-type", "text/plain").end(value);
        }
    }

    private void handleNetworkMetadata(RoutingContext ctx) {
        Instance instance = resolveInstance(ctx);
        if (instance == null) {
            return;
        }
        Map<String, Map<String, String>> interfaces = ec2Service == null ? Map.of()
                : ec2Service.get().networkMetadata(instance);
        String prefix = "/" + ctx.pathParam("metadataVersion") + "/meta-data/network/interfaces/macs";
        String path = ctx.normalizedPath().substring(prefix.length());
        String value = null;
        if (path.isEmpty() || "/".equals(path)) {
            value = String.join("\n", interfaces.keySet().stream().sorted().map(mac -> mac + "/").toList());
        } else {
            String[] parts = path.substring(1).split("/", -1);
            Map<String, String> fields = interfaces.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(parts[0]))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
            if (fields != null) {
                if (parts.length == 1 || (parts.length == 2 && parts[1].isEmpty())) {
                    value = String.join("\n", fields.keySet().stream()
                            .filter(field -> supportsVersion(ctx, "2016-06-30")
                                    || !Set.of("ipv6s", "subnet-ipv6-cidr-blocks", "vpc-ipv6-cidr-blocks").contains(field))
                            .sorted().toList());
                } else if (parts.length == 2) {
                    value = fields.get(parts[1]);
                }
            }
        }
        if (value == null || value.isBlank()) {
            ctx.response().setStatusCode(404).end("not-available");
        } else {
            ctx.response().putHeader("content-type", "text/plain").end(value);
        }
    }

    private void handleSecurityGroups(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (GroupIdentifier sg : inst.getSecurityGroups()) {
            if (!sb.isEmpty()) {
                sb.append("\n");
            }
            sb.append(sg.getGroupName() != null ? sg.getGroupName() : sg.getGroupId());
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(sb.toString());
    }

    private void handleIamInfo(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        Optional<InstanceProfile> resolved = credentials.profile(inst);
        String profileArn;
        String profileId;
        if (resolved.isPresent()) {
            profileArn = resolved.get().getArn();
            profileId = resolved.get().getInstanceProfileId();
        } else if (synthesizedProfiles.contains(inst) && inst.getIamInstanceProfileArn() != null
                && !credentials.holdsProfile(inst)) {
            profileArn = inst.getIamInstanceProfileArn();
            profileId = inst.getIamInstanceProfileId();
        } else {
            ctx.response().setStatusCode(404).end("{}");
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "application/json")
                .end(new JsonObject().put("Code", "Success").put("LastUpdated", now())
                        .put("InstanceProfileArn", profileArn)
                        .put("InstanceProfileId", profileId).encode());
    }

    private void handleCredentialsList(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        List<String> names = inst instanceof MetadataHost host ? hosts.roleNames(host)
                : credentials.role(inst).stream().map(IamRole::getRoleName).toList();
        if (names.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().putHeader("content-type", "text/plain").end(String.join("\n", names));
    }

    private void handleCredentials(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        // A request resolved to an instance with a token presented one that is valid: any other token
        // was refused above, so the token's presence is what tells IMDSv2 from IMDSv1.
        String token = ctx.request().getHeader("x-aws-ec2-metadata-token");
        RoleDelivery delivery = token != null && !token.isBlank()
                ? RoleDelivery.IMDS_V2 : RoleDelivery.IMDS_V1;
        String role = ctx.pathParam("role");
        Optional<MetadataHosts.Answer> answer = roleCredentials(inst, role, delivery);
        if (answer.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().putHeader("content-type", "application/json").end(answer.get().credentials() != null
                ? credentialsJson(answer.get().credentials())
                : refusedRoleJson(role, answer.get().refusedService()));
    }

    /** What the service answers {@code inst} for the role {@code roleName}; empty when it has no role of that name. */
    Optional<MetadataHosts.Answer> roleCredentials(Instance inst, String roleName, RoleDelivery delivery) {
        return inst instanceof MetadataHost host ? hosts.credentials(host, roleName, delivery)
                : credentials.get(inst, roleName, delivery, Instant.now());
    }

    private void handleListing(RoutingContext ctx, String entries) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        ctx.response().setStatusCode(200).putHeader("content-type", "text/plain").end(entries);
    }

    private void handleIdentityInfo(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        ctx.response().putHeader("content-type", "application/json").end(new JsonObject()
                .put("Code", "Success")
                .put("LastUpdated", ISO.format(clock.instant()))
                .put("AccountId", ownerAccount(inst)).encode());
    }

    private void handleIdentityCredentials(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        Optional<SessionCredential> result = credentials.identity(inst, ownerAccount(inst), clock.instant());
        if (result.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().putHeader("content-type", "application/json").end(credentialsJson(result.get()));
    }

    /** The instance's zone; one without a placement is in the default zone of its Region. */
    private String availabilityZone(Instance inst) {
        return inst.getPlacement() != null ? inst.getPlacement().getAvailabilityZone()
                : AvailabilityZones.defaultFor(inst.getRegion(), config);
    }

    /** The account that launched the instance; instances persisted before it was recorded belong to the default one. */
    private String ownerAccount(Instance inst) {
        return inst.getOwnerId() != null ? inst.getOwnerId() : config.defaultAccountId();
    }

    /**
     * The document in place of a role's credentials when its trust policy does not let the service take it: a "Code" of
     * "AssumeRoleUnauthorizedAccess", for which the IAM User Guide says "Amazon EC2 does not have permission to assume
     * the role"
     * (https://docs.aws.amazon.com/IAM/latest/UserGuide/troubleshoot_iam-ec2.html#troubleshoot_iam-ec2_errors-info-doc).
     */
    private static String refusedRoleJson(String roleName, String servicePrincipal) {
        return new JsonObject().put("Code", "AssumeRoleUnauthorizedAccess")
                .put("Message", servicePrincipal + " cannot assume the role " + roleName + ".")
                .put("LastUpdated", now()).encode();
    }

    private static String credentialsJson(SessionCredential session) {
        return new JsonObject()
                .put("Code", "Success")
                .put("LastUpdated", ISO.format(Ec2InstanceCredentials.madeAt(session)))
                .put("Type", "AWS-HMAC")
                .put("AccessKeyId", session.getAccessKeyId())
                .put("SecretAccessKey", session.getSecretAccessKey())
                .put("Token", session.getSessionToken())
                .put("Expiration", ISO.format(session.getExpiration())).encode();
    }

    private void handleInstanceTagKeys(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(instanceTagKeys(inst));
    }

    private void handleInstanceTagValue(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }

        String path = ctx.request().path();
        String prefix = "/" + ctx.pathParam("metadataVersion") + INSTANCE_TAGS_PREFIX;
        String tagKey = path.length() <= prefix.length()
                ? ""
                : URLDecoder.decode(path.substring(prefix.length()), StandardCharsets.UTF_8);
        Optional<String> value = instanceTagValue(inst, tagKey);
        if (value.isEmpty()) {
            ctx.response().setStatusCode(404).end("not-found");
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(value.get());
    }

    private void handleUserData(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String encoded = inst.getEncodedUserData();
        byte[] userData;
        if (encoded != null) {
            try {
                userData = encoded.isBlank() ? null : Base64.getDecoder().decode(encoded);
            } catch (IllegalArgumentException e) {
                LOG.warnv("Ignoring malformed saved user-data encoding for instance {0}", inst.getInstanceId());
                userData = inst.getUserData() == null ? null : inst.getUserData().getBytes(StandardCharsets.UTF_8);
            }
        } else {
            userData = inst.getUserData() == null ? null : inst.getUserData().getBytes(StandardCharsets.UTF_8);
        }
        if (userData == null || userData.length == 0) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "application/octet-stream")
                .end(Buffer.buffer(userData));
    }

    private void handleIdentityDocument(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "application/json")
                .end(identityDocument(inst));
    }

    private String identityDocument(Instance inst) {
        return instanceIdentityDocument(inst, ownerAccount(inst),
                AvailabilityZones.defaultFor(inst.getRegion(), config));
    }

    /**
     * The document with every field AWS gives it, those without a value as null: the AWS SDK for Java 1 reads none that
     * lacks one. {@code defaultAvailabilityZone} answers for an instance with no placement, the same
     * zone {@code /latest/meta-data/placement/availability-zone} reports for it.
     */
    public static String instanceIdentityDocument(Instance inst, String accountId, String defaultAvailabilityZone) {
        String az = inst.getPlacement() != null ? inst.getPlacement().getAvailabilityZone() : defaultAvailabilityZone;
        String architecture = inst.getArchitecture() == null || inst.getArchitecture().isBlank()
                ? "x86_64"
                : inst.getArchitecture();
        return new JsonObject()
                .put("accountId", accountId)
                .put("architecture", architecture)
                .put("availabilityZone", az)
                .putNull("billingProducts")
                .putNull("devpayProductCodes")
                .put("imageId", inst.getImageId())
                .put("instanceId", inst.getInstanceId())
                .put("instanceType", inst.getInstanceType())
                .put("kernelId", inst.getKernelId())
                .putNull("marketplaceProductCodes")
                .put("pendingTime", inst.getLaunchTime() == null ? null
                        : inst.getLaunchTime().truncatedTo(ChronoUnit.SECONDS).toString())
                .put("privateIp", nvl(inst.getPrivateIpAddress()))
                .put("ramdiskId", inst.getRamdiskId())
                .put("region", inst.getRegion())
                .put("version", "2017-09-30").encodePrettily();
    }

    // ── Instance resolution ───────────────────────────────────────────────────

    private Instance resolveInstanceByIp(RoutingContext ctx) {
        MetadataHost host = ctx.get(HOST);
        if (host != null) {
            return host;
        }
        Instance instance = containerIpToInstance.get(callerAddress(ctx));
        return instance != null && credentialsRevoked.contains(instance) ? null : instance;
    }

    // The caller's address: the request's own, or the one a trusted relay names for its caller.
    private String callerAddress(RoutingContext ctx) {
        String remote = ctx.request().remoteAddress().host();
        Predicate<String> callers = forwarders.get(remote);
        String forwarded = callers == null ? null : ctx.request().getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank()) {
            return remote;
        }
        String caller = forwarded.trim();
        return callers.test(caller) ? caller : remote;
    }

    /**
     * Disabled endpoints serve neither metadata nor tokens. An enabled endpoint whose HttpTokens
     * is required refuses tokenless GET and HEAD requests before looking up any data.
     */
    private void enforceMetadataOptions(RoutingContext ctx) {
        // Nothing of the body is read before the gate: the body handler after it resumes the request, and a refusal
        // drops what is left.
        ctx.request().pause();
        String remoteIp = callerAddress(ctx);
        if (containerIpToInstance.containsKey(remoteIp) || pendingContainers.isEmpty() && hosts == null) {
            enforceResolvedMetadataOptions(ctx);
            return;
        }
        // Matching a pending ECS container, or a container Floci did not start, asks Docker: off the event loop.
        vertx.<Instance>executeBlocking(() -> {
            Instance pending = instanceForAddress(remoteIp);
            return pending != null || hosts == null ? pending : hostAt(ctx.request().remoteAddress().host());
        }, false).onComplete(found -> {
            if (found.succeeded() && found.result() instanceof MetadataHost host) {
                ctx.put(HOST, host);
            }
            enforceResolvedMetadataOptions(ctx);
        });
    }

    /**
     * The host outside EC2 whose container the request comes from: its own address alone tells, so a relay, whose caller
     * a header names, is none.
     */
    private MetadataHost hostAt(String peer) {
        return forwarders.containsKey(peer) ? null : hosts.at(peer).orElse(null);
    }

    private void enforceResolvedMetadataOptions(RoutingContext ctx) {
        HttpMethod method = ctx.request().method();
        String token = ctx.request().getHeader("x-aws-ec2-metadata-token");
        // The source alone names the instance, and a source registered to none is refused here, before any route.
        Instance inst = resolveInstanceByIp(ctx);
        if (inst == null) {
            ctx.request().resume();
            refuseUnregistered(ctx);
            return;
        }
        if ("disabled".equals(inst.effectiveMetadataOptions().getHttpEndpoint())) {
            ctx.request().resume();
            ctx.response().setStatusCode(404).end();
            return;
        }
        if ((HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method)) && (token == null || token.isBlank())) {
            if ("required".equals(inst.effectiveMetadataOptions().getHttpTokens())) {
                ctx.request().resume();
                ctx.response().setStatusCode(401).end();
                return;
            }
        }
        ctx.next();
    }

    private Instance resolveInstance(RoutingContext ctx) {
        // The source must be registered to an instance, token or not: a token is honoured only from a source
        // registered to the instance it was issued to, and a source registered to none is refused.
        Instance inst = resolveInstanceByIp(ctx);
        if (inst == null) {
            refuseUnregistered(ctx);
            return null;
        }

        // IMDSv2: a presented token must be valid; an invalid or expired one gets 401 so the
        // caller fetches a new token. A token is not valid on another instance, so a caller whose
        // IP maps to a different instance also gets 401. Requests without a token fall back to
        // IMDSv1; one whose instance requires tokens has already been refused before routing.
        String token = ctx.request().getHeader("x-aws-ec2-metadata-token");
        if (token != null && !token.isBlank()) {
            SessionToken session = tokens.get(token);
            if (session != null && !credentialsRevoked.contains(session.instance())
                    && !session.isExpiredAt(clock.instant())) {
                if (!isIssuedTo(session.instance(), inst)) {
                    ctx.response().setStatusCode(401).end();
                    return null;
                }
                return session.instance();
            }
            if (session != null) {
                tokens.remove(token, session);
            }
            ctx.response().setStatusCode(401).end();
            return null;
        }
        return inst;
    }

    /** Whether {@code holder} is what a token was issued to. A host outside EC2 is its container, whatever ID it gives itself. */
    private static boolean isIssuedTo(Instance holder, Instance caller) {
        return holder instanceof MetadataHost || caller instanceof MetadataHost
                ? Objects.equals(caller.getDockerContainerId(), holder.getDockerContainerId())
                : Objects.equals(caller.getInstanceId(), holder.getInstanceId());
    }

    /**
     * Answers a source registered to no instance with 404. Only a source on loopback or on one of Docker's networks,
     * where the containers Floci launches are, is told why; any other gets an empty 404.
     */
    private void refuseUnregistered(RoutingContext ctx) {
        String peer = ctx.request().remoteAddress().host();
        if (NetworkExposureGuard.isLoopback(peer)) {
            explainRefusal(ctx);
            return;
        }
        DockerSubnets known = dockerSubnets;
        if (known.isFreshAt(System.nanoTime())) {
            refuse(ctx, peer, known);
            return;
        }
        readDockerSubnets().onComplete(read -> refuse(ctx, peer, read.succeeded() ? read.result() : known));
    }

    private void refuse(RoutingContext ctx, String peer, DockerSubnets subnets) {
        if (BridgeGatewayRelay.inAnySubnet(peer, subnets.cidrs())) {
            explainRefusal(ctx);
        } else {
            refuseSilently(ctx, peer);
        }
    }

    /**
     * Reads Docker's networks off the event loop, sharing one read among the requests that wait for it, so a burst
     * of refusals makes one Docker call. A failed read keeps the subnets last read until the next refresh is due.
     */
    private synchronized Future<DockerSubnets> readDockerSubnets() {
        if (dockerSubnetsRead != null) {
            dockerSubnetsReadWaiters++;
            return dockerSubnetsRead;
        }
        Supplier<List<String>> source = dockerSubnetSource;
        DockerSubnets previous = dockerSubnets;
        Future<DockerSubnets> read = vertx.executeBlocking(() -> {
            DockerSubnets current;
            try {
                current = new DockerSubnets(Set.copyOf(source.get()), System.nanoTime());
            } catch (RuntimeException e) {
                LOG.warnv("IMDS: could not list Docker networks, so a refused source is told why only if it is on"
                        + " one of those last read: {0}", e.getMessage());
                current = new DockerSubnets(previous.cidrs(), System.nanoTime());
            }
            dockerSubnets = current;
            return current;
        }, false);
        dockerSubnetsRead = read;
        dockerSubnetsReadWaiters = 1;
        // Registered after the fields are set: a read already done clears them here at once rather than staying put.
        read.onComplete(done -> {
            synchronized (this) {
                if (dockerSubnetsRead == read) {
                    dockerSubnetsRead = null;
                    dockerSubnetsReadWaiters = 0;
                }
            }
        });
        return read;
    }

    /** How many refusals wait for the read of Docker's networks under way; 0 when none is. */
    synchronized int refusalsAwaitingDockerRead() {
        return dockerSubnetsReadWaiters;
    }

    /** Docker's network subnets as read at {@code readAt} ({@link System#nanoTime()}); {@code readAt} 0 is never. */
    private record DockerSubnets(Set<String> cidrs, long readAt) {
        static final DockerSubnets NONE = new DockerSubnets(Set.of(), 0);

        boolean isFreshAt(long now) {
            return readAt != 0 && now - readAt <= DOCKER_SUBNETS_REFRESH_NANOS;
        }
    }

    private void explainRefusal(RoutingContext ctx) {
        String caller = callerAddress(ctx);
        // Still registered, so refused only because terminate revoked its instance's credentials.
        Instance registered = containerIpToInstance.get(caller);
        String message = registered != null && credentialsRevoked.contains(registered)
                ? terminatingInstanceMessage(caller) : unregisteredContainerMessage(caller);
        LOG.warnv("IMDS: {0}", message);
        ctx.response().setStatusCode(404)
                .putHeader("content-type", "text/plain")
                .end(message);
    }

    private static void refuseSilently(RoutingContext ctx, String peer) {
        LOG.debugv("IMDS: refused {0}, which is registered to no instance and is not on a Docker network", peer);
        ctx.response().setStatusCode(404).end();
    }

    /**
     * Explains why IMDS has nothing to serve for a request coming from {@code remoteIp}.
     *
     * <p>IMDS only knows about containers that {@link Ec2ContainerManager} launched through EC2
     * {@code RunInstances}. Registering a container's SSM agent as a managed instance
     * ({@code UpdateInstanceInformation}) does not create an EC2 instance record, so a container
     * that was only registered with SSM ends up here.
     */
    static String unregisteredContainerMessage(String remoteIp) {
        return "Instance not found: no EC2 instance is registered for source IP " + remoteIp + ". "
                + "IMDS only serves containers launched through EC2 RunInstances; "
                + "registering a container as an SSM managed instance does not register it with IMDS. "
                + "Launch the container with RunInstances first, then register its SSM agent. "
                + "A container Floci did not start gets the roles its label " + MetadataHosts.LABEL + " names.";
    }

    /**
     * Explains a refusal of {@code remoteIp} whose instance is shutting down or terminated: TerminateInstances revokes
     * its credentials at once, while its address stays registered until its container is gone. The instance is not
     * named, as the address may already be another container's.
     */
    static String terminatingInstanceMessage(String remoteIp) {
        return "Instance not found: the EC2 instance at source IP " + remoteIp + " is shutting down or terminated, "
                + "so IMDS no longer serves it.";
    }

    // ── Utilities ─────────────────────────────────────────────────────────────

    private static String now() {
        return ISO.format(Instant.now());
    }

    private static String nvl(String s) {
        return s != null ? s : "";
    }

    static String instanceTagKeys(Instance instance) {
        StringBuilder tags = new StringBuilder();
        if (instance == null || instance.getTags() == null) {
            return "";
        }
        for (Tag tag : instance.getTags()) {
            if (tag.getKey() == null || tag.getKey().isBlank()) {
                continue;
            }
            if (!tags.isEmpty()) {
                tags.append("\n");
            }
            tags.append(tag.getKey());
        }
        return tags.toString();
    }

    static Optional<String> instanceTagValue(Instance instance, String key) {
        if (instance == null || instance.getTags() == null || key == null) {
            return Optional.empty();
        }
        for (Tag tag : instance.getTags()) {
            if (key.equals(tag.getKey())) {
                return Optional.of(nvl(tag.getValue()));
            }
        }
        return Optional.empty();
    }
}
