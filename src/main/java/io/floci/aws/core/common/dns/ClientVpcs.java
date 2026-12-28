package io.floci.aws.core.common.dns;

import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;

/**
 * The VPC a client is in, as the {@link DnsClientVpcSource}s claim its address: for a DNS query, the address it came
 * from, and for an API request, the address it was made from ({@link RequestSourceAddress}).
 */
@ApplicationScoped
public class ClientVpcs {

    private static final Logger LOG = Logger.getLogger(ClientVpcs.class);

    /**
     * What the sources claim of an address: the one VPC they agree on, none when no source claims it, and
     * {@code conflicting} when two claim it for different VPCs. A source that {@code failed} may have claimed it too.
     */
    record Origin(ClientVpc vpc, boolean conflicting, boolean failed) {

        static final Origin NONE = new Origin(null, false, false);

        Optional<ClientVpc> agreed() {
            return conflicting ? Optional.empty() : Optional.ofNullable(vpc);
        }
    }

    /**
     * What the sources claim of an address, for a caller that must not take the lack of an answer for one.
     *
     * @param vpc     the VPC they agree on, null for none
     * @param certain whether every source answered and no two disagree
     */
    public record Claim(ClientVpc vpc, boolean certain) {

        public static final Claim NONE = new Claim(null, true);
    }

    private final Instance<DnsClientVpcSource> sources;
    private final CurrentVertxRequest currentRequest;

    @Inject
    ClientVpcs(Instance<DnsClientVpcSource> sources, CurrentVertxRequest currentRequest) {
        this.sources = sources;
        this.currentRequest = currentRequest;
    }

    /** The VPC of the client the current API request came from, when one source alone claims its address. */
    public Optional<ClientVpc> ofCurrentRequest() {
        return origin(sources, currentRequestAddress().orElse(null)).agreed();
    }

    /** The VPC of the client at {@code clientAddress}, when one source alone claims it. */
    public Optional<ClientVpc> of(String clientAddress) {
        return origin(sources, clientAddress).agreed();
    }

    /** What the sources claim of the client at {@code clientAddress}, and whether that is all there is to know. */
    public Claim claimOf(String clientAddress) {
        Origin origin = origin(sources, clientAddress);
        return new Claim(origin.agreed().orElse(null), !origin.conflicting() && !origin.failed());
    }

    /** The name of the Availability Zone of the client at {@code clientAddress}, empty when no source knows it. */
    public Optional<String> availabilityZoneOf(String clientAddress) {
        if (clientAddress == null || clientAddress.isBlank()) {
            return Optional.empty();
        }
        for (DnsClientVpcSource source : sources) {
            try {
                Optional<String> zone = source.availabilityZoneForClient(clientAddress.trim());
                if (zone != null && zone.filter(ClientVpcs::isPresent).isPresent()) {
                    return zone;
                }
            } catch (Exception e) {
                LOG.debugv("Client VPC source {0} failed for the zone of {1}: {2}",
                        source.getClass().getSimpleName(), clientAddress, e.getMessage());
            }
        }
        return Optional.empty();
    }

    /** The address the current API request came from ({@link RequestSourceAddress}), empty off a request. */
    public Optional<String> currentRequestAddress() {
        return Optional.ofNullable(RequestSourceAddress.ofCurrent(currentRequest));
    }

    /** What {@code sources} claim of {@code clientAddress}. */
    static Origin origin(Iterable<? extends DnsClientVpcSource> sources, String clientAddress) {
        if (sources == null || clientAddress == null || clientAddress.isBlank()) {
            return Origin.NONE;
        }
        ClientVpc result = null;
        boolean failed = false;
        for (DnsClientVpcSource source : sources) {
            try {
                Optional<ClientVpc> clientVpc = source.vpcForClient(clientAddress.trim());
                if (clientVpc != null && clientVpc.isPresent() && isUsable(clientVpc.orElseThrow())) {
                    ClientVpc found = clientVpc.orElseThrow();
                    if (result != null && !result.equals(found)) {
                        return new Origin(null, true, failed);
                    }
                    result = found;
                }
            } catch (Exception e) {
                failed = true;
                LOG.debugv("Client VPC source {0} failed for {1}: {2}",
                        source.getClass().getSimpleName(), clientAddress, e.getMessage());
            }
        }
        return new Origin(result, false, failed);
    }

    private static boolean isUsable(ClientVpc clientVpc) {
        return isPresent(clientVpc.accountId()) && isPresent(clientVpc.region()) && isPresent(clientVpc.vpcId());
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }
}
