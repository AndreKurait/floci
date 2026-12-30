package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.redshift.proxy.RedshiftInternalAuth;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RedshiftDataConnectionFactoryTest {

    private static final String NO_SUCH_DATABASE = "3D000";

    @ParameterizedTest
    @ValueSource(strings = {"dev", "dev?user=other&x=", "dev?PGPORT=1&x=", "my db+1%/caf\u00e9"})
    void theBackendIsAskedForExactlyTheRequestedDatabaseAsTheTargetsUser(String database) throws Exception {
        try (ServerSocket backend = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            backend.setSoTimeout(10_000);
            Future<Map<String, String>> startup = executor.submit(() -> refuseLogin(backend));
            RedshiftDataResourceResolver.DatabaseTarget target = new RedshiftDataResourceResolver.DatabaseTarget(
                    "arn:aws:redshift:us-east-1:000000000000:cluster:wh", backend.getInetAddress().getHostAddress(),
                    backend.getLocalPort(), database, "admin", "Secret123");

            SQLException refused = assertThrows(SQLException.class,
                    () -> new RedshiftDataConnectionFactory().open(target));

            assertEquals(NO_SUCH_DATABASE, refused.getSQLState());
            Map<String, String> sent = startup.get(10, TimeUnit.SECONDS);
            assertEquals(database, sent.get("database"));
            assertEquals("admin", sent.get("user"));
            assertTrue(RedshiftInternalAuth.consumeDataApiToken(sent.get("application_name")));
        }
    }

    /** Reads one login's startup parameters and answers that its database does not exist. */
    private static Map<String, String> refuseLogin(ServerSocket backend) throws Exception {
        try (Socket client = backend.accept()) {
            client.setSoTimeout(10_000);
            PostgresWire.Startup packet = PostgresWire.readStartup(client.getInputStream(), 10_000, "startup");
            while (packet.code() != PostgresWire.PROTOCOL_3) {
                client.getOutputStream().write('N');
                packet = PostgresWire.readStartup(client.getInputStream(), 10_000, "startup");
            }
            PostgresWire.write(client.getOutputStream(), 'E', PostgresWire.fields(Map.of(
                    'S', "FATAL", 'C', NO_SUCH_DATABASE, 'M', "database does not exist")));
            return PostgresWire.startupParameters(packet.body());
        }
    }
}
