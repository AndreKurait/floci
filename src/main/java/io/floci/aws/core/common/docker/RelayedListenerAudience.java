package io.floci.aws.core.common.docker;

import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Optional;
import java.util.Set;

/**
 * The admission of a listener that clients reach directly and through relays of Floci's own that name them
 * ({@link HostListenerAddresses#behindRelays}). A relay's connection is judged by the client its preface names, as if
 * that client had dialled the listener, and any other by its own peer: what another container sends that looks like a
 * preface is not read, and stays in the stream for the listener to refuse.
 *
 * <p>A relay also listens on the Docker network it shares with Floci. A client that dials it there gains nothing: it is
 * judged as it is at the listener itself, which it reaches there too.
 */
final class RelayedListenerAudience implements ConnectionAdmission {

    private static final Logger LOG = Logger.getLogger(RelayedListenerAudience.class);

    private final HostListenerAddresses addresses;
    private final ConnectionAdmission clients;
    private final EndpointRelays relays;

    RelayedListenerAudience(HostListenerAddresses addresses, ConnectionAdmission clients, EndpointRelays relays) {
        this.addresses = addresses;
        this.clients = clients;
        this.relays = relays;
    }

    /** By addresses alone nothing tells a relay's client: {@link #admits(Socket)} does. */
    @Override
    public Verdict verdict(InetAddress local, InetAddress peer) {
        return clients.verdict(local, peer);
    }

    @Override
    public boolean admits(InetAddress local, InetAddress peer) {
        return clients.admits(local, peer);
    }

    @Override
    public boolean admits(InetAddress local, int localPort, InetAddress peer) {
        return clients.admits(local, localPort, peer);
    }

    /** Waits for a read of Docker's containers while there are relays to the listener, and for a relay's preface. */
    @Override
    public boolean admits(Socket connection) {
        InetAddress local = connection.getLocalAddress();
        InetAddress peer = connection.getInetAddress();
        int port = connection.getLocalPort();
        // A peer known at once is refused, or this host or a gateway: no container, so no relay.
        if (!relays.anyTo(port) || clients.verdict(local, peer) != Verdict.READ_DOCKER) {
            return clients.admits(local, port, peer);
        }
        Set<String> holders = addresses.containersAt(peer);
        if (holders.stream().noneMatch(container -> relays.namesClientsTo(container, port))) {
            if (holders.isEmpty() && addresses.onNetworkOfNoVpc(peer)) {
                return refused(peer, "no running container could be found at its address, which may be a relay's");
            }
            return clients.admits(local, port, peer);
        }
        // Two containers hold one address only on networks with address spaces of their own; either may be the peer.
        if (!holders.stream().allMatch(container -> relays.namesClientsTo(container, port))) {
            return refused(peer, "a relay and another container hold its address");
        }
        InetAddress client = client(connection).orElse(null);
        // A loopback address would pass for this host's: it is the relay's own, and no client's.
        if (client == null || client.isLoopbackAddress()) {
            return refused(peer, "the relay named no client");
        }
        return clients.admits(local, port, client);
    }

    private static Optional<InetAddress> client(Socket connection) {
        try {
            return SocatProxyPreface.readClient(connection);
        } catch (IOException e) {
            LOG.debugv("Could not read which client a relay hands on: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    private static boolean refused(InetAddress peer, String why) {
        LOG.debugv("Refused {0}: {1}", peer.getHostAddress(), why);
        return false;
    }
}
