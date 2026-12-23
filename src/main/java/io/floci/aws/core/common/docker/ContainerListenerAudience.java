package io.floci.aws.core.common.docker;

import io.floci.aws.core.common.RepeatedWarnings;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Admits connections from certain containers alone ({@link HostListenerAddresses#forContainers}). Docker tells which
 * container holds the peer's address, by a read that starts after the connection was made, so an address that passed
 * from a container to another tells the other one. A container is known by its id: its labels are for anyone to set.
 */
final class ContainerListenerAudience implements ConnectionAdmission {

    private static final Logger LOG = Logger.getLogger(ContainerListenerAudience.class);

    private final HostListenerAddresses addresses;
    private final Predicate<String> container;
    private final RepeatedWarnings<InetAddress> refusals = new RepeatedWarnings<>();

    ContainerListenerAudience(HostListenerAddresses addresses, Predicate<String> container) {
        this.addresses = addresses;
        this.container = container;
    }

    /** Every connection waits for {@link #admits}, except one from loopback, where no container is told from another. */
    @Override
    public Verdict verdict(InetAddress local, InetAddress peer) {
        return peer.isLoopbackAddress() ? Verdict.REFUSE : Verdict.READ_DOCKER;
    }

    @Override
    public boolean admits(InetAddress local, InetAddress peer) {
        if (verdict(local, peer) == Verdict.REFUSE) {
            return false;
        }
        Set<String> holders = addresses.containersAt(peer);
        // Two containers hold one address only on networks with address spaces of their own; either may be the peer.
        if (!holders.isEmpty() && holders.stream().allMatch(container)) {
            return true;
        }
        RepeatedWarnings.Decision decision = refusals.record(peer);
        if (decision.warn()) {
            LOG.warnv("Refused a connection from {0} to {1}: only certain containers of Floci''s own may connect there, "
                    + "and Docker does not tell that it is one of them{2}", peer.getHostAddress(),
                    local.getHostAddress(), decision.more());
        }
        return false;
    }
}
