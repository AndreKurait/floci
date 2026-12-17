package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.testing.ParallelLocks;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * floci.dns.forward-enabled: the resolver handed to containers forwards names Floci does not own unless it is
 * {@code false}, when it answers Floci's own names and refuses the rest, as the host listener does (owned networks
 * whose evidence must show no external resolution).
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmbeddedDnsForwardingTest {
    private static final String CONTROL = "127.0.0.1";
    private static final String PRIVATE_ENDPOINT = "0123456789abcdef0123456789abcdef.gr7.us-east-1.eks.amazonaws.com";
    private static final String PRIVATE_DNS_NAME = "ip-10-202-1-10.ec2.internal";
    /** Names Floci holds records for, as EKS (the private endpoint) and EC2 (private DNS names) answer them. */
    private static final DnsRecordSource OWNED = name -> {
        String normalized = name.toLowerCase(Locale.ROOT).replaceAll("\\.$", "");
        if (normalized.equals(PRIVATE_ENDPOINT)) {
            return Optional.of(DnsAnswer.records(List.of("10.202.1.20"), 60));
        }
        return normalized.equals(PRIVATE_DNS_NAME)
                ? Optional.of(DnsAnswer.records(List.of("10.202.1.10"), 60)) : Optional.empty();
    };

    @Test
    void theKeyMapsFromTheEnvironmentAndIsUnsetByDefault() {
        String prefix = "floci.dns";
        EmulatorConfig.DnsConfig off = new SmallRyeConfigBuilder()
                .withMapping(EmulatorConfig.DnsConfig.class, prefix)
                .withSources(new EnvConfigSource(Map.of("FLOCI_DNS_FORWARD_ENABLED", "false"), 300))
                .build().getConfigMapping(EmulatorConfig.DnsConfig.class, prefix);
        assertEquals(Optional.of(false), off.forwardEnabled());
        EmulatorConfig.DnsConfig unset = new SmallRyeConfigBuilder()
                .withMapping(EmulatorConfig.DnsConfig.class, prefix)
                .build().getConfigMapping(EmulatorConfig.DnsConfig.class, prefix);
        assertEquals(Optional.empty(), unset.forwardEnabled(), "unset forwards, as a VPC resolver does");
    }

    @Test
    void offRefusesAnExternalNameAndStillAnswersFlociNames() throws Exception {
        try (Fixture fixture = start(Optional.of(false))) {
            assertEquals(Boolean.FALSE, fixture.forwards());
            byte[] external = DnsTestQuery.query(fixture.socket(), "sts.us-east-1.amazonaws.com", 1);
            assertEquals(5, DnsTestQuery.rcode(external), "REFUSED, never sent upstream");
            assertEquals(5, DnsTestQuery.rcode(DnsTestQuery.query(fixture.socket(), "example.org", 1)));
            DnsTestQuery.assertAddress(DnsTestQuery.query(fixture.socket(), PRIVATE_ENDPOINT, 1), "10.202.1.20",
                    PRIVATE_ENDPOINT);
            DnsTestQuery.assertAddress(DnsTestQuery.query(fixture.socket(), PRIVATE_DNS_NAME, 1), "10.202.1.10",
                    PRIVATE_DNS_NAME);
        }
    }

    @Test
    void unsetAndTrueKeepForwarding() throws Exception {
        for (Optional<Boolean> setting : List.of(Optional.<Boolean>empty(), Optional.of(true))) {
            try (Fixture fixture = start(setting)) {
                assertEquals(Boolean.TRUE, fixture.forwards(), setting.toString());
                DnsTestQuery.assertAddress(DnsTestQuery.query(fixture.socket(), PRIVATE_ENDPOINT, 1), "10.202.1.20",
                        PRIVATE_ENDPOINT);
            }
        }
    }

    private static Fixture start(Optional<Boolean> forwardEnabled) throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().listenAddress()).thenReturn(Optional.of(CONTROL));
        when(config.dns().containerFallbackServers()).thenReturn(List.of());
        when(config.dns().authoritativeSuffixes()).thenReturn(Optional.empty());
        when(config.dns().forwardEnabled()).thenReturn(forwardEnabled);
        AtomicReference<Boolean> forwards = new AtomicReference<>();
        AtomicReference<DatagramSocket> socket = new AtomicReference<>();
        Vertx vertx = Vertx.vertx();
        try {
            EmbeddedDnsServer server = new EmbeddedDnsServer(config, mock(ContainerDetector.class), vertx,
                    List.of(OWNED), List.of(), List.of(), mock(CurrentContainerNetworkResolver.class), 0) {
                @Override
                Future<DatagramSocket> bind(Vertx instance, String host, int port, boolean forwardsUnknownNames) {
                    forwards.set(forwardsUnknownNames);
                    return super.bind(instance, host, port, forwardsUnknownNames).onSuccess(socket::set);
                }
            };
            return new Fixture(server, vertx, forwards.get(), socket.get());
        } catch (Exception failure) {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            throw failure;
        }
    }

    private record Fixture(EmbeddedDnsServer server, Vertx vertx, Boolean forwards, DatagramSocket socket)
            implements AutoCloseable {
        @Override
        public void close() throws Exception {
            server.stop();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }
}
