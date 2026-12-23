package io.floci.aws.testutil;

import io.floci.aws.core.common.docker.HostListenerAddresses;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Listener addresses for a test on loopback alone: 127.0.0.1, and 127.0.0.2 standing for the Docker bridge address,
 * where every connection is refused, as one from a peer on no Docker network would be.
 */
public final class RefusingListenerAddresses extends HostListenerAddresses {

    public static final String OPEN = "127.0.0.1";
    public static final String BRIDGE = "127.0.0.2";

    public RefusingListenerAddresses() {
        super(null, () -> OPEN, null, null, address -> false, Map::of, List::of);
    }

    @Override
    public List<String> resolve(Optional<String> configured, Listener listener) {
        return List.of(OPEN, BRIDGE);
    }

    @Override
    public Verdict verdict(InetAddress local, InetAddress peer) {
        return BRIDGE.equals(local.getHostAddress()) ? Verdict.REFUSE : Verdict.ADMIT;
    }

    @Override
    public boolean admits(InetAddress local, InetAddress peer) {
        return verdict(local, peer) == Verdict.ADMIT;
    }
}
