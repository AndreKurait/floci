package io.floci.aws.core.common.docker;

/**
 * Relay containers of Floci's own that hand connections made to an endpoint at another address on to a listener of
 * Floci's. The listener sees the relay's address and not the client's, so a relay names its client in a PROXY preface
 * ({@link SocatProxyPreface}) where the listener can tell the relay from its other clients: it believes a preface from
 * these containers alone ({@link HostListenerAddresses#behindRelays}).
 */
public interface EndpointRelays {

    /** For a listener whose clients all dial it themselves. */
    EndpointRelays NONE = new EndpointRelays() {
        @Override
        public boolean anyTo(int port) {
            return false;
        }

        @Override
        public boolean namesClientsTo(String containerId, int port) {
            return false;
        }
    };

    /** Whether a relay may hand connections on to the listener on {@code port}; never blocks. */
    boolean anyTo(int port);

    /**
     * Whether the container {@code containerId} is a relay to the listener on {@code port} that names its clients there;
     * true before its first connection comes.
     */
    boolean namesClientsTo(String containerId, int port);
}
