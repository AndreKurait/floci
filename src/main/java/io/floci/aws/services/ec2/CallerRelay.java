package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.SocatProxyPreface;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler.ControlListener;
import io.floci.aws.services.ec2.net.VpcRoutes;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Opens connections to a protected endpoint that have the address of a caller elsewhere as their own, as a Network Load
 * Balancer does that preserves its clients' addresses.
 *
 * <p>The last step of such a connection begins in the endpoint's own network namespace, so nothing in the VPC has to
 * route it. A relay there takes a connection from Floci alone, reads from its first line whose it is and where it goes,
 * and connects with the caller's address and port, or with a free port where the namespace has that one in use, as when
 * the endpoint calls itself. Its socket has a mark. The kernel gives that mark to the socket the endpoint's program
 * accepts ({@link #ACCEPT_MARK}) and to its own refusal where no program listens ({@link #REFLECT_MARK}), and a route
 * rule keeps what has it on the loopback device. So the answers reach the relay, whatever route the namespace has to the
 * caller, or none.
 *
 * <p>The endpoint's security groups decide on the caller, as on AWS: {@link SecurityGroupNftCompiler} does not take a
 * connection with the {@link #DECIDED} mark for the namespace's own traffic. No workload can forge one, as Floci
 * starts none in a protected namespace with the capabilities a mark or a foreign address needs.
 */
public final class CallerRelay {

    private static final Logger LOG = Logger.getLogger(CallerRelay.class);

    /** Where the relay listens in an endpoint's namespace. */
    public static final int PORT = 61080;
    /** The namespace setting that hands a connection's mark on to the socket that is accepted for it. */
    static final String ACCEPT_MARK = "net.ipv4.tcp_fwmark_accept";
    /** The namespace setting that hands a packet's mark on to what the kernel answers without a socket, such as a reset. */
    static final String REFLECT_MARK = "net.ipv4.fwmark_reflect";
    /** The mark of a connection that the endpoint's security groups decide on. */
    static final int DECIDED = 0xf10c0;
    /** The mark of a connection that they admit already, by a rule that names the load balancer's group. */
    static final int ADMITTED = DECIDED + 1;
    /** Matches either mark. */
    private static final String MARKS = "0x%x/0xfffffffe".formatted(DECIDED);
    private static final int TABLE = 7101;
    /** How long either side may stay open and silent once the other ended: a Network Load Balancer's idle timeout. */
    private static final int HALF_OPEN_SECONDS = 350;
    private static final int CONNECT_SECONDS = 10;
    /** A Docker that starts many containers at once can need long for a command. */
    private static final int START_SECONDS = 60;
    private static final String CONNECT_SCRIPT = "/tmp/floci-caller.sh";

    private static final String CONNECT = """
            IFS=' ' read -r caller caller_port target target_port mark || exit 0
            grep -qs ":$(printf %%04X "$caller_port") " /proc/net/tcp /proc/net/tcp6 && caller_port=0
            exec socat -t %d FD:0,shut-down "TCP:$target:$target_port,bind=$caller:$caller_port,ip-transparent,\
            reuseaddr,nodelay,connect-timeout=%d,setsockopt-socket=1:36:i$mark"
            """.formatted(HALF_OPEN_SECONDS, CONNECT_SECONDS);

    /**
     * Safe to run again, and beside itself: what is there stays. Fails in a namespace that an older Floci made, which does
     * not hand marks on.
     */
    private static final String START = """
            set -eu
            grep -qx 1 /proc/sys/%5$s || { echo '%5$s is not 1' >&2; exit 1; }
            ip -4 rule show | grep -q 'fwmark %1$s' || ip -4 rule add fwmark %1$s lookup %2$d pref %2$d
            ip -4 route replace local 0.0.0.0/0 dev lo table %2$d
            printf '%%s' "$1" > %4$s
            listening() { ss -H -ltn 'sport = :%3$d' | grep -q .; }
            listening || setsid socat "$2" "$3" >/tmp/floci-caller.log 2>&1 </dev/null &
            for i in $(seq 1 50); do listening && exit 0; sleep 0.1; done
            exit 1
            """.formatted(MARKS, TABLE, PORT, CONNECT_SCRIPT, ACCEPT_MARK.replace('.', '/'));

    private CallerRelay() {
    }

    /**
     * What an endpoint's namespace at {@code transportAddress} admits for the relay: Floci's own address, which reaches
     * the namespace there. None when Floci has no route to it, and then no caller's address is kept.
     */
    public static List<ControlListener> listeners(String transportAddress) {
        String controller = VpcRoutes.isValidIpv4Address(transportAddress) ? controllerAddress(transportAddress) : null;
        return controller == null ? List.of() : List.of(new ControlListener(controller, PORT));
    }

    /** The address Floci connects from to {@code address}, or null without a route to it. */
    private static String controllerAddress(String address) {
        try (DatagramSocket route = new DatagramSocket()) {
            route.connect(InetAddress.getByName(address), PORT);
            String local = route.getLocalAddress().getHostAddress();
            return VpcRoutes.isValidIpv4Address(local) && !"0.0.0.0".equals(local) ? local : null;
        } catch (IOException | RuntimeException noRoute) {
            LOG.debugv(noRoute, "No route to the namespace at {0}", address);
            return null;
        }
    }

    /**
     * What stands before the bytes of a connection to the relay: that it is from {@code caller} and goes to
     * {@code port} of {@code target}. {@code admitted} says that the endpoint's security groups need not decide on it.
     */
    public static byte[] opening(String caller, int callerPort, String target, int port, boolean admitted) {
        if (!VpcRoutes.isValidIpv4Address(caller) || !VpcRoutes.isValidIpv4Address(target)) {
            throw new IllegalArgumentException("A caller's address is kept over IPv4 alone");
        }
        return "%s %d %s %d %d\n".formatted(caller, callerPort, target, port, admitted ? ADMITTED : DECIDED)
                .getBytes(StandardCharsets.US_ASCII);
    }

    /** Starts the relay in a namespace, unless it runs there. A namespace that Docker started again has none. */
    public static void start(DockerClient docker, SecurityGroupFirewallManager.Namespace namespace) {
        String transport = namespace.transportAddress();
        String controller = controllerAddress(transport);
        if (controller == null) {
            throw new IllegalStateException("Floci has no route to the namespace at " + transport);
        }
        // On every address: an EC2 namespace may turn its transport address to its private one (Ec2PublicAddressRouting).
        ContainerExec.Result result = ContainerExec.run(docker, namespace.helperId(), new String[]{"sh", "-c", START,
                "floci-caller", CONNECT, SocatTcpRelay.listen(PORT) + ",range=" + controller + "/32",
                SocatProxyPreface.run(CONNECT_SCRIPT)}, START_SECONDS).throwIfTimedOut(namespace.helperId());
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Cannot start the relay for callers' addresses: " + result.summary());
        }
    }
}
