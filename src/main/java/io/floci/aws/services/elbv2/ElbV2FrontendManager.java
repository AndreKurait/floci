package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.config.LoadBalancerProxySources.Destination;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.SocatProxyPreface;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.net.InterfaceLaunches;
import io.floci.aws.services.ec2.net.StartTimes;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.elbv2.ElbV2VpcNetworkManager.Attachment;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Frontend sockets live in the ALB's protected ENIs, alongside its native backend proxy. */
@ApplicationScoped
public class ElbV2FrontendManager {
    private static final Logger LOG = Logger.getLogger(ElbV2FrontendManager.class);
    private static final int TURNS = 64;
    private final EmulatorConfig config;
    private final ContainerLifecycleManager lifecycle;
    private final VpcRoutingManager routing;
    private final LoadBalancerProxySources sources;
    private final Map<String, Node> nodes = new LinkedHashMap<>();
    private final Map<String, Listener> listeners = new LinkedHashMap<>();
    private final Map<String, RequestedListener> requested = new LinkedHashMap<>();
    /**
     * The turns for work in the helpers of a load balancer, by its ARN. This object's monitor guards only what is asked
     * for and what serves, so no load balancer waits for the commands in another one's helpers. A turn is never waited
     * for with the monitor held.
     */
    private final Object[] turns = Stream.generate(Object::new).limit(TURNS).toArray();
    // DNS readers must not wait behind the lifecycle writer.
    private volatile List<Node> dnsNodes = List.of();
    private volatile Set<String> sharedBalancers = Set.of();

    public ElbV2FrontendManager(EmulatorConfig config, ContainerLifecycleManager lifecycle,
                               VpcRoutingManager routing, LoadBalancerProxySources sources) {
        this.config = config;
        this.lifecycle = lifecycle;
        this.routing = routing;
        this.sources = sources;
    }

    boolean enabled() {
        return !config.services().elbv2().mock() && config.services().ec2().vpcNetworks().enabled()
                && config.services().ec2().awsFaithfulPrivateIp()
                && config.network().securityGroupEnforcement().enabled() && routing.enabled()
                && config.tls().enabled() && config.tls().httpsPort() > 0
                && config.tls().httpsPort() != config.port();
    }

    void prepare(LoadBalancer balancer, NetworkInterface eni, Attachment attachment) {
        if (!enabled()) {
            return;
        }
        String account = AwsArnUtils.parse(balancer.getLoadBalancerArn()).accountId();
        Node node = new Node(account, balancer.getRegion(), balancer.getVpcId(), balancer.getLoadBalancerArn(),
                attachment, eni.getPrivateIpAddress(), eni.getSubnetId(),
                "internet-facing".equals(balancer.getScheme()), ElbV2VpcNetworkManager.networkFrontend(balancer));
        long asked = System.nanoTime();
        synchronized (this) {
            StartTimes.since(StartTimes.Step.WAITING, asked);
            if (nodes.putIfAbsent(attachment.eniId(), node) != null) {
                throw new IllegalStateException("An ALB frontend already owns this interface");
            }
        }
        String publicAddress = null;
        String publicTransport = null;
        if (node.publicFacing) {
            // Without the monitor, so the zones make their interfaces at once; a node serves nothing until reconcile.
            publicAddress = routing.attachPublicFrontend(account, node.region, eni, attachment.helperId());
            publicTransport = routing.publicFrontendTransport(account, node.region, attachment.eniId())
                    .orElseThrow(() -> new IllegalStateException("ALB public frontend has no native transport"));
        }
        long asking = System.nanoTime();
        synchronized (this) {
            StartTimes.since(StartTimes.Step.WAITING, asking);
            if (node.publicFacing) {
                node.ipv6 = frontendIpv6(balancer, attachment);
                node.publicAddress = publicAddress;
                node.publicTransport = publicTransport;
            }
            dnsNodes = List.copyOf(nodes.values());
        }
    }

    void preparePrivateLink(String account, String region, String vpc, String balancer,
                            NetworkInterface eni, Attachment attachment) {
        Node node = new Node(account, region, vpc, balancer, attachment, eni.getPrivateIpAddress(),
                eni.getSubnetId(), false, false);
        long asked = System.nanoTime();
        synchronized (this) {
            StartTimes.since(StartTimes.Step.WAITING, asked);
            if (nodes.putIfAbsent(eni.getNetworkInterfaceId(), node) != null) {
                throw new IllegalStateException("PrivateLink interface already has a frontend");
            }
        }
    }

    /**
     * Starts the frontends of one load balancer or endpoint that registered together, those of each load balancer in its
     * own turn. Those of one all serve, or none; after a failure the caller retires every one.
     */
    void reconcile(List<String> enis) {
        byBalancer(nodes(enis)).forEach(this::reconcile);
    }

    private void reconcile(String balancer, List<Node> batch) {
        long asked = System.nanoTime();
        synchronized (turn(balancer)) {
            StartTimes.since(StartTimes.Step.WAITING, asked);
            synchronized (this) {
                batch.forEach(node -> node.registered = true);
            }
            synchronize(batch);
        }
    }

    /** An endpoint of a service with several load balancers has interfaces of each. */
    private static Map<String, List<Node>> byBalancer(List<Node> nodes) {
        return nodes.stream().collect(
                Collectors.groupingBy(node -> node.balancer, LinkedHashMap::new, Collectors.toList()));
    }

    private Object turn(String balancer) {
        return turns[Math.floorMod(balancer.hashCode(), TURNS)];
    }

    private synchronized List<Node> nodes(List<String> enis) {
        return enis.stream().map(nodes::get).filter(Objects::nonNull).toList();
    }

    /** Brings the load balancer's nodes to its listeners in its turn, unless the turn before has done that already. */
    private void synchronize(String balancer) {
        synchronized (turn(balancer)) {
            for (Node node : outdated(balancer)) {
                // Its retirement waits for this turn and stops its listeners itself.
                if (!node.leaving) {
                    synchronize(List.of(node));
                }
            }
        }
    }

    /** The registered nodes of a load balancer, an endpoint's among them, that do not serve what is asked for. */
    private synchronized List<Node> outdated(String balancer) {
        return nodes.values().stream().filter(node -> node.balancer.equals(balancer) && node.registered
                && !(node.ready && select(node).equals(node.selection))).toList();
    }

    private static String frontendIpv6(LoadBalancer balancer, Attachment attachment) {
        String address = attachment.transportIpv6Address();
        return "dualstack".equals(balancer.getIpAddressType()) && address != null && !address.isBlank()
                ? new Destination(address, 443).address() : null;
    }

    void reconcile(List<String> enis, LoadBalancer balancer) {
        synchronized (this) {
            for (Node node : nodes(enis)) {
                if (node.publicFacing) {
                    node.ipv6 = frontendIpv6(balancer, node.attachment);
                }
            }
        }
        reconcile(enis);
    }

    /** Select the whole ALB before its asynchronous native sockets are published. */
    synchronized boolean select(String arn, String balancer, int port) {
        new Destination("127.0.0.1", port);
        RequestedListener next = new RequestedListener(balancer, port);
        RequestedListener previous = requested.put(arn, next);
        if (next.equals(previous)) {
            return false;
        }
        invalidate(balancer);
        updateSharedBalancers();
        if (usesSharedListener(balancer)) {
            LOG.infov("ALB {0} retains its shared listeners because port {1} belongs to its backend control socket",
                    balancer, String.valueOf(ElbV2VpcNetworkManager.PROXY_PORT));
        }
        return true;
    }

    synchronized String forget(String arn) {
        RequestedListener previous = requested.remove(arn);
        if (previous != null) {
            invalidate(previous.balancer());
            updateSharedBalancers();
            return previous.balancer();
        }
        return null;
    }

    boolean usesSharedListener(String balancer) {
        return sharedBalancers.contains(balancer);
    }

    private void updateSharedBalancers() {
        sharedBalancers = requested.values().stream()
                .filter(listener -> listener.port() == ElbV2VpcNetworkManager.PROXY_PORT)
                .map(RequestedListener::balancer).collect(Collectors.toUnmodifiableSet());
    }

    private void invalidate(String balancer) {
        // Revoke every subnet admission together, before any Docker work or DNS fallback.
        for (Node node : nodes.values()) {
            if (node.balancer.equals(balancer)) {
                withdraw(node);
            }
        }
    }

    void reconcileBalancer(String balancer) {
        synchronize(balancer);
    }

    void publish(String arn, String balancer, int port, Object owner, Backend backend) {
        synchronized (this) {
            if (!backend.current().getAsBoolean()
                    || !new RequestedListener(balancer, port).equals(requested.get(arn))) {
                return;
            }
            new Destination("127.0.0.1", port);
            Listener next = new Listener(arn, balancer, port, owner, backend);
            for (Listener current : listeners.values()) {
                if (!current.arn().equals(arn) && current.balancer().equals(balancer) && current.port() == port) {
                    throw new IllegalStateException("Another listener owns this ALB frontend port");
                }
            }
            listeners.put(arn, next);
        }
        synchronize(balancer);
    }

    void withdraw(String arn, Object owner) {
        String balancer;
        synchronized (this) {
            Listener current = listeners.get(arn);
            if (current == null || current.owner() != owner) {
                return;
            }
            listeners.remove(arn);
            balancer = current.balancer();
        }
        synchronize(balancer);
    }

    /**
     * Brings nodes of one owner and load balancer to its listeners, in its turn. All of them refuse traffic before
     * a listener changes in any, and serve again only once every one has its listeners. The monitor is free while the
     * helpers work. Whatever is asked for in the meantime leaves the nodes withdrawn and comes with a turn of its own.
     */
    private void synchronize(List<Node> batch) {
        Node owner = batch.getFirst();
        RequestScopes.runAs(owner.account, owner.region, () -> {
            withdraw(batch);
            try {
                publishPorts(batch, node -> Set.of());
                Map<Node, Selection> selections = selections(batch);
                eachAtOnce(batch, node -> listen(node, selections.get(node).listeners().keySet()));
                if (!admit(selections)) {
                    return;
                }
                if (selections.values().stream().anyMatch(selection -> !selection.listeners().isEmpty())) {
                    publishPorts(batch, node -> selections.get(node).listeners().keySet());
                }
                serve(selections);
            } catch (RuntimeException failure) {
                withdraw(batch);
                // One by one, so that a node which cannot be withdrawn keeps no other published.
                for (Node node : batch) {
                    try {
                        publishPorts(List.of(node), withdrawn -> Set.of());
                    } catch (RuntimeException cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
        });
    }

    private synchronized void withdraw(List<Node> batch) {
        batch.forEach(this::withdraw);
    }

    private void withdraw(Node node) {
        node.ready = false;
        sources.revoke(node);
    }

    private synchronized Map<Node, Selection> selections(List<Node> batch) {
        Map<Node, Selection> selections = new LinkedHashMap<>();
        batch.forEach(node -> selections.put(node, select(node)));
        return selections;
    }

    /** Tells the listeners behind them who connects through these nodes; false once something else is asked for. */
    private synchronized boolean admit(Map<Node, Selection> selections) {
        if (!stillAskedFor(selections)) {
            return false;
        }
        selections.forEach((node, selection) -> {
            if (selection.complete() && !node.leaving) {
                sources.register(node, node.attachment.transportAddress(), admitted(node, selection.listeners()));
            }
        });
        return true;
    }

    private synchronized void serve(Map<Node, Selection> selections) {
        if (!stillAskedFor(selections)) {
            selections.keySet().forEach(this::withdraw);
            return;
        }
        selections.forEach((node, selection) -> {
            node.selection = selection;
            node.listeningIpv6 = selection.listeners().isEmpty() ? null : node.ipv6;
            node.ready = selection.complete() && !node.leaving;
        });
    }

    private boolean stillAskedFor(Map<Node, Selection> selections) {
        return selections.entrySet().stream().allMatch(entry ->
                nodes.get(entry.getKey().attachment.eniId()) == entry.getKey()
                        && select(entry.getKey()).equals(entry.getValue()));
    }

    /** The current listeners of a node's load balancer; none, and not complete, while one of them cannot be served. */
    private Selection select(Node node) {
        Map<Integer, Listener> selected = listeners.values().stream()
                .filter(listener -> node.balancer.equals(listener.balancer())
                        && new RequestedListener(listener.balancer(), listener.port())
                        .equals(requested.get(listener.arn()))
                        && listener.backend().current().getAsBoolean())
                .collect(Collectors.toMap(Listener::port, value -> value, (first, second) -> {
                    throw new IllegalStateException("An ALB frontend port has conflicting listeners");
                }, LinkedHashMap::new));
        long expected = requested.values().stream()
                .filter(listener -> listener.balancer().equals(node.balancer)).count();
        boolean complete = !usesSharedListener(node.balancer) && selected.size() == expected
                && (!node.requiresListener || !selected.isEmpty());
        return new Selection(complete ? selected : Map.of(), complete);
    }

    /** Runs in the load balancer's turn, for several nodes at once: it changes nothing but its own node. */
    private void listen(Node node, Set<Integer> ports) {
        for (int port : Set.copyOf(node.running)) {
            if (!ports.contains(port) || !node.boundAddresses.equals(node.addresses())) {
                stopListener(node, port);
                node.running.remove(port);
            }
        }
        for (int port : ports) {
            if (!node.running.contains(port)) {
                startListener(node, port);
                node.running.add(port);
            }
        }
        node.boundAddresses = node.addresses();
    }

    private static Map<Destination, Backend> admitted(Node node, Map<Integer, Listener> selected) {
        Map<Destination, Backend> admitted = new LinkedHashMap<>();
        for (Map.Entry<Integer, Listener> entry : selected.entrySet()) {
            Backend target = entry.getValue().backend();
            BooleanSupplier current = () -> node.ready && target.current().getAsBoolean();
            for (String address : node.addresses()) {
                admitted.put(new Destination(address, entry.getKey()),
                        new Backend(target.port(), target.tls(), current, target.stream()));
            }
        }
        return admitted;
    }

    private void publishPorts(List<Node> batch, Function<Node, Set<Integer>> ports) {
        List<VpcRoutingManager.FrontendListeners> published = batch.stream()
                .filter(node -> node.publicFacing && node.registered)
                .map(node -> new VpcRoutingManager.FrontendListeners(node.account, node.region, node.attachment.eniId(),
                        node.attachment.helperId(), Set.copyOf(ports.apply(node)), node.attachment.transportAddress(),
                        node.ipv6)).toList();
        if (!published.isEmpty()) {
            routing.publishFrontendListeners(published);
        }
    }

    private static void eachAtOnce(List<Node> batch, Consumer<Node> work) {
        Node owner = batch.getFirst();
        InterfaceLaunches.together(owner.account, owner.region, batch.stream().<Supplier<Node>>map(node -> () -> {
            work.accept(node);
            return node;
        }).toList());
    }

    /**
     * Withdraws the identities of frontends that leave together, before firewall retirement removes their helpers and
     * releases their route leases. No command runs for one whose helper has stopped.
     */
    void retire(List<String> enis) {
        List<Node> leaving = nodes(enis);
        leaving.forEach(node -> node.leaving = true);
        withdraw(leaving);
        byBalancer(leaving).forEach(this::retire);
    }

    private void retire(String balancer, List<Node> batch) {
        synchronized (turn(balancer)) {
            // Again, for the turn that was under way.
            withdraw(batch);
            List<Node> running = batch.stream().filter(node -> !node.stopped).toList();
            if (!running.isEmpty()) {
                RequestScopes.runAs(running.getFirst().account, running.getFirst().region, () -> {
                    publishPorts(running, node -> Set.of());
                    eachAtOnce(running, node -> listen(node, Set.of()));
                });
            }
            synchronized (this) {
                batch.forEach(node -> nodes.remove(node.attachment.eniId(), node));
                dnsNodes = List.copyOf(nodes.values());
            }
        }
    }

    /**
     * Takes a node whose helper has stopped out of DNS, and its load balancer's turns leave it out, as no command runs
     * in it. It waits for no turn: whoever stopped the helper holds the monitors that one can need.
     */
    synchronized void stopped(String eni, String helper) {
        Node node = nodes.get(eni);
        if (node != null && node.attachment.helperId().equals(helper)) {
            node.stopped = true;
            node.leaving = true;
            withdraw(node);
        }
    }

    /**
     * As {@link #retire} for a helper that has stopped, in which no command runs any more, and for the process
     * shutdown, which removes each helper, and the listeners inside it, right after: nothing is stopped or unpublished
     * first, which cost several commands in every helper and which VPC routing, once it drains, refuses anyway.
     */
    void retireWithHelper(String eni) {
        for (Node node : nodes(List.of(eni))) {
            synchronized (turn(node.balancer)) {
                synchronized (this) {
                    withdraw(node);
                    nodes.remove(eni, node);
                    dnsNodes = List.copyOf(nodes.values());
                }
            }
        }
    }

    /** The interface of the Network Load Balancer's own node that serves at {@code address}; none of a PrivateLink endpoint. */
    Optional<String> nodeAt(String balancer, String address) {
        return dnsNodes.stream().filter(node -> node.requiresListener && node.balancer.equals(balancer)
                && node.addresses().contains(address)).map(node -> node.attachment.eniId()).findFirst();
    }

    void releaseRoute(String account, String region, String eni) {
        routing.unregister(account, region, eni);
    }

    void releaseRoutes(String account, String region, List<String> enis) {
        routing.unregisterRest(account, region, enis);
    }

    /** {@link #releaseRoutes} for interfaces that are deleted next. */
    void releaseRoutesForGood(String account, String region, List<String> enis) {
        routing.unregisterRestForGood(account, region, enis);
    }

    List<String> externalIpv6Addresses(LoadBalancer balancer) {
        if (!"dualstack".equals(balancer.getIpAddressType())) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Node node : dnsNodes) {
            if (node.balancer.equals(balancer.getLoadBalancerArn()) && node.ready && node.listeningIpv6 != null) {
                routing.publicFrontendIpv6Transport(node.account, node.region, node.attachment.eniId(),
                        node.attachment.helperId()).filter(ipv6 -> node.ready && ipv6.equals(node.listeningIpv6))
                        .ifPresent(result::add);
            }
        }
        return List.copyOf(result);
    }

    List<String> addresses(LoadBalancer balancer, ClientVpc origin) {
        return addresses(balancer, origin, null);
    }

    List<String> addresses(LoadBalancer balancer, ClientVpc origin, String subnetId) {
        String account = AwsArnUtils.parse(balancer.getLoadBalancerArn()).accountId();
        if (!"internet-facing".equals(balancer.getScheme()) && (origin == null
                || !new ClientVpc(account, balancer.getRegion(), balancer.getVpcId()).equals(origin))) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Node node : dnsNodes) {
            if (!node.balancer.equals(balancer.getLoadBalancerArn()) || !node.ready
                    || (subnetId != null && !subnetId.equals(node.subnetId))) {
                continue;
            }
            if (!node.publicFacing) {
                result.add(node.privateAddress);
            } else {
                routing.publicFrontendTransport(node.account, node.region, node.attachment.eniId())
                        .filter(transport -> node.ready)
                        .map(transport -> origin == null ? transport : node.publicAddress)
                        .ifPresent(result::add);
            }
        }
        return List.copyOf(result);
    }

    private void startListener(Node node, int port) {
        String stem = stem(port);
        stopListener(node, port);
        copy(node, stem + "-connect.sh", connector(node.attachment.controllerAddress(),
                node.attachment.transportAddress(), config.tls().httpsPort()));
        copy(node, stem + ".sh", listenerScript(port, node.addresses()));
        execute(node, "sh", "-c", "setsid sh \"$1\" >\"$2\" 2>&1 </dev/null &",
                "floci-alb-start", "/tmp/" + stem + ".sh", "/tmp/" + stem + ".log");
        String checks = node.addresses().stream().map(address -> "ss -H -ltn 'sport = :" + port
                + "' | awk '{print $4}' | grep -Fx '" + socketHost(address) + ":" + port + "' >/dev/null")
                .collect(Collectors.joining(" && "));
        execute(node, "sh", "-c", "for i in $(seq 1 50); do "
                + "test -s /tmp/" + stem + ".pid && " + checks + " && exit 0; sleep 0.1; done; exit 1");
    }

    private void stopListener(Node node, int port) {
        execute(node, "sh", "-c", """
                set -eu
                file="$1"
                if [ ! -s "$file.pid" ]; then exit 0; fi
                read -r pid started < "$file.pid"
                case "$pid:$started" in *[!0-9:]*|:*) exit 1;; esac
                test "$pid" -gt 1
                group_alive() {
                    for status_file in /proc/[0-9]*/stat; do
                        if IFS= read -r process_status < "$status_file" 2>/dev/null; then
                            set -- ${process_status##*) }
                            if [ "$3" = "$pid" ] && [ "$1" != Z ]; then return 0; fi
                        fi
                    done
                    return 1
                }
                if [ -r "/proc/$pid/stat" ]; then
                    test "$(awk '{print $22}' "/proc/$pid/stat")" = "$started"
                    test "$(awk '{print $5}' "/proc/$pid/stat")" = "$pid"
                    if [ "$(awk '{print $3}' "/proc/$pid/stat")" != Z ]; then
                        tr '\\000' '\\n' < "/proc/$pid/cmdline" | grep -Fx "$file.sh" >/dev/null
                    fi
                    if ! kill -TERM "-$pid"; then
                        if group_alive; then exit 1; fi
                    fi
                elif group_alive; then
                    exit 1
                fi
                for i in $(seq 1 50); do
                    if ! group_alive; then rm -f "$file.pid"; exit 0; fi
                    sleep 0.1
                done
                exit 1
                """, "floci-alb-stop", "/tmp/" + stem(port));
    }

    static String connector(String controller, String source, int port) {
        if (new Destination(controller, port).address().contains(":")
                || new Destination(source, port).address().contains(":")) {
            throw new IllegalArgumentException("The controller transport requires IPv4");
        }
        return SocatProxyPreface.script(SocatTcpRelay.connect(controller, port) + ",bind=" + source);
    }

    static String listenerScript(int port, Set<String> addresses) {
        String stem = stem(port);
        StringBuilder script = new StringBuilder("set -eu\npids=''\n");
        for (String address : addresses.stream().sorted().toList()) {
            script.append("socat -d -d ").append(SocatTcpRelay.listen(port, new Destination(address, port).address()))
                    .append(" ").append(SocatProxyPreface.run("/tmp/" + stem + "-connect.sh")).append(" &\n")
                    .append("pids=\"$pids $!\"\n");
        }
        // Each look starts a process, and a node has such a shell for each of its listeners, for as long as it is there.
        return script.append("printf '%s %s\\n' \"$$\" \"$(awk '{print $22}' /proc/$$/stat)\" > /tmp/")
                .append(stem).append(".pid\n")
                .append("trap 'kill $pids 2>/dev/null || true' EXIT\n")
                .append("while :; do for pid in $pids; do kill -0 \"$pid\" 2>/dev/null || exit 1; done; sleep 1; done\n")
                .toString();
    }

    private static String socketHost(String address) {
        return address.contains(":") ? "[" + address + "]" : address;
    }

    private static String stem(int port) {
        new Destination("127.0.0.1", port);
        return "floci-alb-frontend-" + port;
    }

    private void copy(Node node, String name, String contents) {
        RetryingTarCopier.copyBytes(lifecycle.getDockerClient(), node.attachment.helperId(), "/tmp", name,
                contents.getBytes(StandardCharsets.UTF_8), 0600);
    }

    private void execute(Node node, String... argv) {
        ContainerExec.Result result = ContainerExec.run(lifecycle.getDockerClient(), node.attachment.helperId(),
                argv, 10).throwIfTimedOut(node.attachment.helperId());
        if (result.exitCode() != 0) {
            throw new IllegalStateException("ALB frontend command failed: " + result.summary());
        }
    }

    private record Listener(String arn, String balancer, int port, Object owner, Backend backend) {}
    private record RequestedListener(String balancer, int port) {}
    private record Selection(Map<Integer, Listener> listeners, boolean complete) {}

    private static final class Node {
        final String account;
        final String region;
        final String vpc;
        final String balancer;
        final Attachment attachment;
        final String privateAddress;
        final String subnetId;
        final boolean publicFacing;
        final boolean requiresListener;
        final Set<Integer> running = new LinkedHashSet<>();
        String publicTransport;
        String publicAddress;
        String ipv6;
        volatile String listeningIpv6;
        Set<String> boundAddresses = Set.of();
        boolean registered;
        /** What it serves while it is ready. */
        Selection selection;
        volatile boolean ready;
        /** Set once it is to retire, which it does for good. */
        volatile boolean leaving;
        /** Set once its helper has stopped. */
        volatile boolean stopped;

        Node(String account, String region, String vpc, String balancer, Attachment attachment,
             String privateAddress, String subnetId, boolean publicFacing, boolean requiresListener) {
            this.account = account;
            this.region = region;
            this.vpc = vpc;
            this.balancer = balancer;
            this.attachment = attachment;
            this.privateAddress = privateAddress;
            this.subnetId = subnetId;
            this.publicFacing = publicFacing;
            this.requiresListener = requiresListener;
        }

        Set<String> addresses() {
            Set<String> result = new LinkedHashSet<>();
            result.add(privateAddress);
            if (publicFacing) {
                result.add(attachment.transportAddress());
                if (ipv6 != null) {
                    result.add(ipv6);
                }
                if (publicTransport != null) {
                    result.add(publicTransport);
                }
            }
            return Set.copyOf(result);
        }
    }
}
