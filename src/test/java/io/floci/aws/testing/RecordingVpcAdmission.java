package io.floci.aws.testing;

import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.VpcResource;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Loopback listener addresses that keep what a listener asks of a resource in a VPC: who connects, and where the
 * resource is, empty when any VPC reaches it. Only such a resource admits a connection, and the one at
 * {@link #peersVpc}.
 */
public final class RecordingVpcAdmission extends HostListenerAddresses {

    public final List<String> peers = new CopyOnWriteArrayList<>();
    public final List<Optional<VpcResource>> resources = new CopyOnWriteArrayList<>();
    /** How many listeners, or resources of one, asked for an admission of their own. */
    public final AtomicInteger admissions = new AtomicInteger();
    /** Where every peer is; null, the default, for a VPC of no resource. */
    public volatile VpcResource peersVpc;

    public RecordingVpcAdmission() {
        super(null, () -> "127.0.0.1", null, null, address -> false, Map::of, List::of);
    }

    @Override
    public List<String> resolve(Optional<String> configured, Listener listener) {
        return List.of("127.0.0.1");
    }

    @Override
    public Verdict verdict(InetAddress local, InetAddress peer) {
        return Verdict.ADMIT;
    }

    @Override
    public ConnectionAdmission forVpc(Supplier<VpcResource> resource) {
        admissions.incrementAndGet();
        return new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return admits(local, peer) ? Verdict.ADMIT : Verdict.REFUSE;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                Optional<VpcResource> asked = Optional.ofNullable(resource.get());
                peers.add(peer.getHostAddress());
                resources.add(asked);
                return asked.isEmpty() || asked.get().equals(peersVpc);
            }
        };
    }
}
