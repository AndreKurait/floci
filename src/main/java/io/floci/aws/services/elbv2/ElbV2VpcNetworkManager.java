package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Owns the ALB's backend connections in its VPC, including its health-check traffic. */
@ApplicationScoped
public class ElbV2VpcNetworkManager implements ContainerTeardown, Resettable {
    static final int PROXY_PORT = 1080;
    static final String ENI_LABEL = "io.floci.elbv2.network-interface";
    static final String BALANCER_LABEL = "io.floci.elbv2.load-balancer";
    private final EmulatorConfig config;
    private final Ec2Service ec2;
    private final SecurityGroupFirewallManager firewall;
    private final ContainerLifecycleManager lifecycle;
    private final VpcNetworkManager vpcNetworks;
    private final ElbV2FrontendManager frontends;
    private final Map<String, String> probeVpcs = new ConcurrentHashMap<>();
    private final Map<String, List<Attachment>> attachments = new ConcurrentHashMap<>();
    private final AtomicInteger selection = new AtomicInteger();
    private boolean draining;
    private volatile boolean shuttingDown;

    public ElbV2VpcNetworkManager(EmulatorConfig config, Ec2Service ec2,
                                SecurityGroupFirewallManager firewall, ContainerLifecycleManager lifecycle,
                                VpcNetworkManager vpcNetworks) {
        this(config, ec2, firewall, lifecycle, vpcNetworks, null);
    }

    @Inject
    public ElbV2VpcNetworkManager(EmulatorConfig config, Ec2Service ec2,
                                 SecurityGroupFirewallManager firewall, ContainerLifecycleManager lifecycle,
                                 VpcNetworkManager vpcNetworks, ElbV2FrontendManager frontends) {
        this.config = config;
        this.ec2 = ec2;
        this.firewall = firewall;
        this.lifecycle = lifecycle;
        this.vpcNetworks = vpcNetworks;
        this.frontends = frontends;
    }

    boolean enabled() {
        return firewall.enabled() && vpcNetworks.enabled() && !config.services().elbv2().mock();
    }

    static boolean needsBackendInterfaces(String type) {
        return "application".equals(type) || "network".equals(type);
    }

    static boolean networkFrontend(LoadBalancer balancer) {
        return balancer != null && "network".equals(balancer.getType());
    }

    /**
     * Whether the load balancer's nodes connect to {@code group}'s targets, with their addresses in its subnets, as a
     * Network Load Balancer's do for ip targets: a target's security groups then see those addresses, as on AWS.
     */
    static boolean nodesConnect(String loadBalancerArn, TargetGroup group) {
        return "ip".equals(group.getTargetType())
                && AwsArnUtils.resourceIfArnFor(loadBalancerArn, "elasticloadbalancing")
                        .filter(resource -> resource.startsWith(ElbResourceType.NETWORK_LOAD_BALANCER.prefix()))
                        .isPresent();
    }

    static boolean publicNetworkFrontend(LoadBalancer balancer) {
        return networkFrontend(balancer) && "internet-facing".equals(balancer.getScheme());
    }

    /** Whether the client's namespace has its VPC's routes; one whose address is not known is taken to have them. */
    boolean hasVpcRoutes(String clientAddress) {
        return clientAddress == null || firewall.hasVpcRoutes(clientAddress);
    }

    boolean frontendsEnabled() {
        return enabled() && frontends != null && frontends.enabled();
    }

    void publishFrontend(String arn, String balancer, int port, Object owner, Backend backend) {
        if (frontendsEnabled()) {
            frontends.publish(arn, balancer, port, owner, backend);
        }
    }

    boolean selectFrontend(String arn, String balancer, int port) {
        return frontendsEnabled() && frontends.select(arn, balancer, port);
    }

    String forgetFrontend(String arn) {
        return frontends == null ? null : frontends.forget(arn);
    }

    void reconcileFrontends(String balancer) {
        if (frontendsEnabled()) {
            frontends.reconcileBalancer(balancer);
        }
    }

    boolean usesSharedFrontend(String balancer) {
        return frontends != null && frontends.usesSharedListener(balancer);
    }

    void withdrawFrontend(String arn, Object owner) {
        if (frontends != null) {
            frontends.withdraw(arn, owner);
        }
    }

    List<String> frontendAddresses(LoadBalancer balancer, ClientVpc origin) {
        return frontendsEnabled() ? frontends.addresses(balancer, origin) : List.of();
    }

    List<String> frontendAddresses(LoadBalancer balancer, ClientVpc origin, String zoneName) {
        if (!frontendsEnabled()) {
            return List.of();
        }
        if (zoneName == null) {
            return frontends.addresses(balancer, origin);
        }
        return balancer.getAvailabilityZones().stream()
                .filter(zone -> zoneName.equalsIgnoreCase(zone.getZoneName()))
                .findFirst()
                .map(zone -> frontends.addresses(balancer, origin, zone.getSubnetId()))
                .orElse(List.of());
    }

    List<String> externalIpv6Addresses(LoadBalancer balancer, ClientVpc origin) {
        return frontendsEnabled() && origin == null ? frontends.externalIpv6Addresses(balancer) : List.of();
    }

    private void retireFrontend(String eni) {
        if (frontends == null) {
            return;
        }
        if (shuttingDown) {
            frontends.retireWithHelper(eni);
        } else {
            frontends.retire(eni);
        }
    }

    /** Marks the coming teardown as the process shutdown, not a reset. */
    @Override
    public void beginShutdown() {
        shuttingDown = true;
    }

    /** The owner persists ENI identities before starting their network processes. */
    synchronized void reconcile(LoadBalancer balancer, Runnable persist) {
        if (!enabled() || !needsBackendInterfaces(balancer.getType())) {
            return;
        }
        if (draining) {
            throw new IllegalStateException("ALB backend networking is shutting down or resetting");
        }
        String account = AwsArnUtils.parse(balancer.getLoadBalancerArn()).accountId();
        RequestScopes.callAs(account, balancer.getRegion(), () -> {
            reconcileInAccount(balancer, account, persist);
            return null;
        });
    }

    private void reconcileInAccount(LoadBalancer balancer, String account, Runnable persist) {
        String arn = balancer.getLoadBalancerArn();
        String region = balancer.getRegion();
        List<Attachment> previous = attachments.remove(arn);
        Map<String, Attachment> live = previous == null ? new LinkedHashMap<>() : previous.stream()
                .collect(Collectors.toMap(Attachment::eniId, value -> value));
        List<Supplier<Attachment>> launches = new ArrayList<>();
        Map<String, NetworkInterface> interfaces = new LinkedHashMap<>();
        for (String eniId : List.copyOf(balancer.getBackendNetworkInterfaceIds())) {
            try {
                NetworkInterface eni = ec2.describeNetworkInterfaces(region, List.of(eniId), Map.of())
                        .networkInterfaces().getFirst();
                interfaces.put(eni.getSubnetId(), eni);
            } catch (AwsException failure) {
                if (!"InvalidNetworkInterfaceID.NotFound".equals(failure.getErrorCode())) {
                    throw failure;
                }
                // A previous deletion can finish before its updated owner record is saved.
                retireFrontend(eniId);
                firewall.unregister(eniId);
                removeSavedHelpers(arn, eniId);
                balancer.getBackendNetworkInterfaceIds().remove(eniId);
                persist.run();
            }
        }
        try {
            for (AvailabilityZone zone : balancer.getAvailabilityZones()) {
                NetworkInterface eni = interfaces.remove(zone.getSubnetId());
                if (eni == null) {
                    eni = ec2.createNetworkInterface(region, zone.getSubnetId(),
                            "ELB " + AwsArnUtils.parse(arn).resource().substring(ElbResourceType.LOAD_BALANCER.prefix().length()),
                            null, List.of(), balancer.getSecurityGroups(), List.of());
                    balancer.getBackendNetworkInterfaceIds().add(eni.getNetworkInterfaceId());
                    persist.run();
                }
                ec2.holdNetworkInterfaceForService(region, eni.getNetworkInterfaceId());
                List<String> groups = nodeGroups(balancer, region, eni, persist);
                Attachment attachment = live.remove(eni.getNetworkInterfaceId());
                if (attachment == null) {
                    NetworkInterface node = eni;
                    launches.add(() -> {
                        retireFrontend(node.getNetworkInterfaceId());
                        firewall.unregister(node.getNetworkInterfaceId());
                        removeSavedHelpers(arn, node.getNetworkInterfaceId());
                        return prepare(balancer, account, region, arn, node, groups);
                    });
                } else {
                    register(account, region, eni, groups, attachment);
                    if (frontendsEnabled()) {
                        frontends.reconcile(eni.getNetworkInterfaceId(), balancer);
                    }
                    launches.add(() -> attachment);
                }
            }
            List<Attachment> ready = together(account, region, launches);
            for (NetworkInterface obsolete : interfaces.values()) {
                releaseInterface(balancer, obsolete.getNetworkInterfaceId(), persist);
            }
            if ("network".equals(balancer.getType()) && balancer.getVpcId() != null) {
                probeVpcs.put(arn, balancer.getVpcId());
            }
            attachments.put(arn, List.copyOf(ready));
        } catch (RuntimeException failure) {
            // Helpers and ENIs stay recorded for retry or deletion. There is no direct-network fallback.
            throw failure;
        }
    }

    /**
     * Runs {@code launches}, one for each interface of a load balancer or an endpoint, at once and returns their
     * results in order. Each interface joins the policies of every protected namespace: those that register together
     * share one refresh of them, where one after another each waited out its own. All end before a failure is thrown,
     * so the caller's cleanup races none of them.
     */
    static <T> List<T> together(String account, String region, List<Supplier<T>> launches) {
        if (launches.size() == 1) {
            return List.of(launches.getFirst().get());
        }
        List<Future<T>> started = new ArrayList<>();
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Supplier<T> launch : launches) {
                started.add(workers.submit(() -> RequestScopes.callAs(account, region, launch)));
            }
        }
        List<T> results = new ArrayList<>();
        RuntimeException failure = null;
        for (Future<T> launch : started) {
            try {
                results.add(launch.get());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while connecting network interfaces", interrupted);
            } catch (ExecutionException failed) {
                RuntimeException cause = failed.getCause() instanceof RuntimeException runtime ? runtime
                        : new IllegalStateException("Could not connect a network interface", failed.getCause());
                if (failure == null) {
                    failure = cause;
                } else if (failure != cause) {
                    failure.addSuppressed(cause);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        return List.copyOf(results);
    }

    /**
     * Gives a node's interface the load balancer's security groups and returns their IDs. An Application Load Balancer
     * created without any takes its VPC's default group. A Network Load Balancer goes without and filters nothing.
     */
    private List<String> nodeGroups(LoadBalancer balancer, String region, NetworkInterface eni, Runnable persist) {
        if (balancer.getSecurityGroups().isEmpty()) {
            if (networkFrontend(balancer)) {
                ec2.removeNetworkInterfaceGroupsForService(region, eni.getNetworkInterfaceId());
                return List.of();
            }
            balancer.setSecurityGroups(new ArrayList<>(eni.getGroups().stream().map(GroupIdentifier::getGroupId).toList()));
            persist.run();
        }
        List<String> groups = List.copyOf(balancer.getSecurityGroups());
        ec2.setNetworkInterfaceGroupsForService(region, eni.getNetworkInterfaceId(), groups);
        return groups;
    }

    /** The rules of an interface without any security group. It holds none, so no rule of another group admits it by name. */
    private static SecurityGroup unfiltered(String account, String vpcId) {
        IpRange ipv4 = new IpRange();
        ipv4.setCidrIp("0.0.0.0/0");
        Ipv6Range ipv6 = new Ipv6Range();
        ipv6.setCidrIpv6("::/0");
        IpPermission everything = new IpPermission();
        everything.setIpProtocol("-1");
        everything.setIpRanges(List.of(ipv4));
        everything.setIpv6Ranges(List.of(ipv6));
        SecurityGroup none = new SecurityGroup();
        none.setOwnerId(account);
        none.setVpcId(vpcId);
        none.setIpPermissions(List.of(everything));
        none.setIpPermissionsEgress(List.of(everything));
        return none;
    }

    private Attachment prepare(LoadBalancer balancer, String account, String region, String arn, NetworkInterface eni,
                               List<String> groups) {
        SecurityGroupFirewallManager.Namespace namespace = firewall.createNamespace("elbv2",
                "alb-" + eni.getNetworkInterfaceId(), account, region, config.docker().network(), Map.of(),
                Map.of(ENI_LABEL, eni.getNetworkInterfaceId(), BALANCER_LABEL, arn));
        try {
            if (vpcNetworks.attach(account, region, eni.getVpcId(), eni.getSubnetId(), namespace.helperId(),
                    eni.getPrivateIpAddress()).isEmpty()) {
                throw new IllegalStateException("ALB backend namespace could not attach to its VPC");
            }
            String controller = controllerAddress(namespace.transportAddress());
            Attachment attachment = new Attachment(eni.getNetworkInterfaceId(), namespace.helperId(),
                    namespace.transportAddress(), controller, namespace.transportIpv6Address());
            if (frontendsEnabled()) {
                frontends.prepare(balancer, eni, attachment);
            }
            register(account, region, eni, groups, attachment);
            String contents = proxyConfiguration(controller, namespace.transportAddress(), eni.getPrivateIpAddress());
            ContainerExec.Result configured = ContainerExec.run(lifecycle.getDockerClient(), namespace.helperId(),
                    new String[]{"sh", "-c", "umask 077; printf '%s' \"$1\" > /tmp/floci-alb-sockd.conf",
                            "floci-alb-proxy", contents}, 10).throwIfTimedOut(namespace.helperId());
            requireSuccess(configured, "write ALB proxy configuration");
            // sockd closes every file its limit allows when it starts. Where Docker sets no limit, that takes minutes.
            requireSuccess(ContainerExec.run(lifecycle.getDockerClient(), namespace.helperId(),
                    new String[]{"sh", "-c", "ulimit -n 65536; exec sockd -D -f /tmp/floci-alb-sockd.conf"}, 10)
                    .throwIfTimedOut(namespace.helperId()), "start ALB backend proxy");
            requireSuccess(ContainerExec.run(lifecycle.getDockerClient(), namespace.helperId(),
                    new String[]{"sh", "-c",
                            "for i in $(seq 1 50); do ss -ltnH 'sport = :1080' | grep -q . && exit 0;"
                                    + " sleep 0.1; done; exit 1"}, 6)
                    .throwIfTimedOut(namespace.helperId()), "wait for ALB backend proxy");
            if (frontendsEnabled()) {
                frontends.reconcile(eni.getNetworkInterfaceId());
            }
            return attachment;
        } catch (RuntimeException failure) {
            try {
                retireFrontend(eni.getNetworkInterfaceId());
                firewall.unregister(eni.getNetworkInterfaceId());
                lifecycle.removeIfExistsStrict(namespace.helperId());
                if (frontends != null) {
                    frontends.releaseRoute(account, region, eni.getNetworkInterfaceId());
                }
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private List<SecurityGroup> securityGroups(String region, List<String> groupIds) {
        List<SecurityGroup> groups = ec2.describeSecurityGroups(region, groupIds, List.of(), Map.of());
        if (!Set.copyOf(groupIds).equals(groups.stream().map(SecurityGroup::getGroupId).collect(Collectors.toSet()))) {
            throw new IllegalStateException("An ALB security group disappeared");
        }
        return groups;
    }

    /** Registers the interface's policy: its security groups' rules, or with none everything. */
    private void register(String account, String region, NetworkInterface eni, List<String> groupIds,
                          Attachment attachment) {
        List<SecurityGroup> groups = groupIds.isEmpty() ? List.of(unfiltered(account, eni.getVpcId()))
                : securityGroups(region, groupIds);
        Map<String, List<String>> prefixLists = new LinkedHashMap<>();
        for (SecurityGroup group : groups) {
            Stream.concat(group.getIpPermissions().stream(), group.getIpPermissionsEgress().stream())
                    .flatMap(permission -> permission.getPrefixListIds().stream())
                    .map(reference -> reference.getPrefixListId()).distinct()
                    .forEach(id -> prefixLists.put(id, ec2.getManagedPrefixListEntries(region, id, null)
                            .stream().map(PrefixListEntry::getCidr).toList()));
        }
        firewall.register(new SecurityGroupNftCompiler.Endpoint(account, region, eni.getVpcId(),
                eni.getNetworkInterfaceId(), eni.getPrivateIpAddress(), eni.getIpv6Addresses(), attachment.transportAddress(),
                attachment.transportIpv6Address(),
                Set.copyOf(groupIds), groups, frontendsEnabled() ? List.of(
                        new SecurityGroupNftCompiler.ControlConnection(attachment.controllerAddress(),
                                config.tls().httpsPort())) : List.of(), false, Set.of(eni.getPrivateIpAddress()),
                List.of(new SecurityGroupNftCompiler.ControlListener(attachment.controllerAddress(), PROXY_PORT))),
                attachment.helperId(), prefixLists);
    }

    private final PrivateLinkFrontends privateLinks = new PrivateLinkFrontends(this);

    public void reconcilePrivateLink(String account, VpcEndpoint endpoint,
                                     Ec2PrivateLinkService services) {
        privateLinks.reconcile(account, endpoint, ec2, services);
    }

    Optional<DnsAnswer> privateLinkDns(String name, String zone,
                                    int type, ClientVpc owner) {
        return privateLinks.resolveAliasTargetInVpc(name, zone, type, owner);
    }

    void attachPrivateLink(String account, String region, String balancer, NetworkInterface eni,
                           List<String> groups) {
        if (groups.isEmpty()) {
            throw new IllegalStateException("A PrivateLink interface needs a security group");
        }
        String id = eni.getNetworkInterfaceId();
        // Match the exact endpoint, provider and resource namespace when recovering after a killed parent.
        removeSavedHelpers(balancer, id, account);
        SecurityGroupFirewallManager.Namespace namespace = firewall.createNamespace("elbv2", "vpce-" + id,
                account, region, config.docker().network(), Map.of(),
                Map.of(ENI_LABEL, id, BALANCER_LABEL, balancer));
        try {
            if (vpcNetworks.attach(account, region, eni.getVpcId(), eni.getSubnetId(), namespace.helperId(),
                    eni.getPrivateIpAddress()).isEmpty()) {
                throw new IllegalStateException("PrivateLink interface failed to attach to its consumer subnet");
            }
            String controller = controllerAddress(namespace.transportAddress());
            Attachment attachment = new Attachment(id, namespace.helperId(), namespace.transportAddress(), controller, namespace.transportIpv6Address());
            frontends.preparePrivateLink(account, region, eni.getVpcId(), balancer, eni, attachment);
            register(account, region, eni, groups, attachment);
            frontends.reconcile(id);
        } catch (RuntimeException failure) {
            try {
                detachPrivateLink(id);
                lifecycle.removeIfExistsStrict(namespace.helperId());
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    void detachPrivateLink(String eni) {
        retireFrontend(eni);
        firewall.unregister(eni);
    }

    synchronized void release(LoadBalancer balancer, Runnable persist) {
        probeVpcs.remove(balancer.getLoadBalancerArn());
        attachments.remove(balancer.getLoadBalancerArn());
        String account = AwsArnUtils.parse(balancer.getLoadBalancerArn()).accountId();
        RequestScopes.callAs(account, balancer.getRegion(), () -> {
            for (String eniId : List.copyOf(balancer.getBackendNetworkInterfaceIds())) {
                releaseInterface(balancer, eniId, persist);
            }
            return null;
        });
    }

    private void releaseInterface(LoadBalancer balancer, String eniId, Runnable persist) {
        retireFrontend(eniId);
        firewall.unregister(eniId);
        removeSavedHelpers(balancer.getLoadBalancerArn(), eniId);
        ec2.releaseNetworkInterfaceFromService(balancer.getRegion(), eniId);
        try {
            ec2.deleteNetworkInterface(balancer.getRegion(), eniId);
        } catch (AwsException failure) {
            if (!"InvalidNetworkInterfaceID.NotFound".equals(failure.getErrorCode())) {
                throw failure;
            }
        }
        balancer.getBackendNetworkInterfaceIds().remove(eniId);
        persist.run();
    }

    private void removeSavedHelpers(String arn, String eniId) {
        removeSavedHelpers(arn, eniId, AwsArnUtils.parse(arn).accountId());
    }

    private void removeSavedHelpers(String arn, String eniId, String account) {
        Map<String, String> labels = Map.of(ContainerStorageHelper.OWNER_LABEL,
                ContainerStorageHelper.ownerIdentity(config), ContainerStorageHelper.SERVICE_LABEL, "elbv2",
                ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true", BALANCER_LABEL, arn, ENI_LABEL, eniId);
        for (Container helper : lifecycle.getDockerClient().listContainersCmd().withShowAll(true)
                .withLabelFilter(labels).exec()) {
            lifecycle.removeIfExistsStrict(helper.getId());
        }
        if (frontends != null) {
            frontends.releaseRoute(account, AwsArnUtils.parse(arn).region(), eniId);
        }
    }

    /** Retire runtime helpers while preserving the stored load balancers and their ENIs for restart. */
    @Override
    public synchronized void stopManagedContainers() {
        draining = true;
        if (!enabled()) {
            return;
        }
        Map<String, String> selection = Map.of(ContainerStorageHelper.OWNER_LABEL,
                ContainerStorageHelper.ownerIdentity(config), ContainerStorageHelper.SERVICE_LABEL, "elbv2",
                ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true");
        List<Container> helpers = lifecycle.getDockerClient().listContainersCmd().withShowAll(true)
                .withLabelFilter(selection).exec().stream()
                .filter(helper -> helper.getLabels() != null
                        && helper.getLabels().entrySet().containsAll(selection.entrySet())).toList();
        if (helpers.isEmpty()) {
            return;
        }
        RuntimeException failure = null;
        for (Container helper : helpers) {
            try {
                retireFrontend(retirementEni(helper));
            } catch (RuntimeException error) {
                if (failure == null) {
                    failure = new IllegalStateException("ALB frontend helpers remain pending retirement");
                }
                failure.addSuppressed(error);
            }
        }
        boolean batchRetired = false;
        try {
            firewall.unregisterAll(helpers.stream().map(ElbV2VpcNetworkManager::retirementEni).toList());
            batchRetired = true;
        } catch (RuntimeException error) {
            if (failure == null) {
                failure = new IllegalStateException("ALB backend helpers remain pending retirement");
            }
            failure.addSuppressed(error);
        }
        for (Container helper : helpers) {
            try {
                String eniId = retirementEni(helper);
                if (!batchRetired) {
                    try {
                        firewall.unregister(eniId);
                    } catch (RuntimeException error) {
                        try {
                            lifecycle.removeIfExistsStrict(helper.getId());
                        } catch (RuntimeException cleanupFailure) {
                            error.addSuppressed(cleanupFailure);
                        }
                        throw error;
                    }
                }
                lifecycle.removeIfExistsStrict(helper.getId());
                attachments.replaceAll((arn, current) -> current.stream()
                        .filter(attachment -> !helper.getId().equals(attachment.helperId())).toList());
                attachments.entrySet().removeIf(entry -> entry.getValue().isEmpty());
            } catch (RuntimeException error) {
                if (failure == null) {
                    failure = new IllegalStateException("ALB backend helpers remain pending retirement");
                }
                failure.addSuppressed(error);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static String retirementEni(Container helper) {
        Map<String, String> labels = helper.getLabels();
        String eniId = labels.get(ENI_LABEL);
        if (eniId == null || eniId.isBlank() || !labels.containsKey(BALANCER_LABEL)) {
            throw new IllegalStateException("ALB helper has no confirmed resource ownership");
        }
        return eniId;
    }

    @Override
    public int teardownOrder() {
        // Unregister ALB endpoints before the shared VPC routing teardown.
        return -10;
    }

    @Override
    public synchronized void beforeReset() {
        draining = true;
    }

    @Override
    public synchronized void clear() {
        privateLinks.clear();
        stopManagedContainers();
        probeVpcs.clear();
        attachments.clear();
    }

    @Override
    public synchronized void afterReset() {
        draining = false;
    }

    BackendProxy proxy(String loadBalancerArn) {
        if (!enabled() || loadBalancerArn == null
                || !AwsArnUtils.parse(loadBalancerArn).resource().startsWith(ElbResourceType.APPLICATION_LOAD_BALANCER.prefix())) {
            return BackendProxy.DIRECT;
        }
        return backendProxy(loadBalancerArn);
    }

    BackendProxy backendProxy(String loadBalancerArn) {
        List<Attachment> selected = attachments.get(loadBalancerArn);
        if (selected == null || selected.isEmpty()) {
            throw new IllegalStateException("ALB backend network is not ready");
        }
        Attachment attachment = selected.get(Math.floorMod(selection.getAndIncrement(), selected.size()));
        return new BackendProxy(attachment.transportAddress());
    }

    /** The SOCKS namespace dials from its allocated node ENI and enforces both endpoint policies. */
    BackendProxy healthProbeProxy(TargetGroup group, String origin) {
        AwsArnUtils.Arn node = AwsArnUtils.parse(origin);
        AwsArnUtils.Arn target = AwsArnUtils.parse(group.getTargetGroupArn());
        if (!node.partition().equals(target.partition())
                || !node.service().equals("elasticloadbalancing")
                || !target.service().equals("elasticloadbalancing")
                || !node.resource().startsWith(ElbResourceType.NETWORK_LOAD_BALANCER.prefix())
                || !target.resource().startsWith(ElbResourceType.TARGET_GROUP.prefix())
                || !node.accountId().equals(target.accountId()) || !node.region().equals(target.region())
                || group.getVpcId() == null || !group.getVpcId().equals(probeVpcs.get(origin))) {
            throw new IllegalStateException("Health probe and target group have different network owners");
        }
        return backendProxy(origin);
    }

    BackendProxy proxy(TargetGroup group) {
        return proxy(group.getLoadBalancerArns().stream().sorted().findFirst().orElse(null));
    }

    static String controllerAddress(String transportAddress) {
        try (DatagramSocket route = new DatagramSocket()) {
            route.connect(InetAddress.getByName(transportAddress), PROXY_PORT);
            return route.getLocalAddress().getHostAddress();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot determine the ALB proxy control route", failure);
        }
    }

    static String proxyConfiguration(String controller, String transport, String source) {
        // Reuse the compiler's literal validation before placing any address in a daemon configuration.
        new SecurityGroupNftCompiler.ControlListener(controller, PROXY_PORT);
        new SecurityGroupNftCompiler.ControlListener(transport, PROXY_PORT);
        new SecurityGroupNftCompiler.ControlListener(source, PROXY_PORT);
        String controllerMask = controller.contains(":") ? "/128" : "/32";
        String transportMask = transport.contains(":") ? "/128" : "/32";
        return "logoutput: /tmp/floci-alb-sockd.log\ninternal: " + transport
                + " port = " + PROXY_PORT + "\nexternal: " + source
                + "\nclientmethod: none\nsocksmethod: none\nuser.privileged: root\nuser.unprivileged: nobody\n"
                // The proxy gives up on a target when the load balancer does (BackendProxy.CONNECT_TIMEOUT).
                + "timeout.connect: " + BackendProxy.CONNECT_TIMEOUT.toSeconds() + "\n"
                + "client pass {\n from: " + controller + controllerMask + " to: " + transport + transportMask
                + "\n log: error\n}\nsocks pass {\n from: " + controller + controllerMask
                + " to: 0.0.0.0/0\n command: connect\n log: error\n}\n";
    }

    private static void requireSuccess(ContainerExec.Result result, String action) {
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Cannot " + action + ": " + result.summary());
        }
    }

    record Attachment(String eniId, String helperId, String transportAddress, String controllerAddress,
                      String transportIpv6Address) {
        Attachment(String eniId, String helperId, String transportAddress, String controllerAddress) {
            this(eniId, helperId, transportAddress, controllerAddress, null);
        }
    }

    record BackendProxy(String host) {
        static final BackendProxy DIRECT = new BackendProxy(null);
        /**
         * How long a new target connection may take, as an ALB's own target connect timeout: about 10 s on AWS,
         * after which the client gets a 504 (measured in us-east-1). Pinned
         * rather than left to Vert.x's default for the SOCKS handshake.
         */
        static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

        Proxy javaProxy() {
            return host == null ? Proxy.NO_PROXY : new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(host, PROXY_PORT));
        }

        ProxyOptions vertxProxy() {
            return host == null ? null : new ProxyOptions().setType(ProxyType.SOCKS5).setHost(host).setPort(PROXY_PORT)
                    .setConnectTimeout(CONNECT_TIMEOUT);
        }
    }
}
