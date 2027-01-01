package io.floci.aws.services.redshiftserverless;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.rds.proxy.PasswordValidator;
import io.floci.aws.services.rds.proxy.RdsProxyTlsCertificates;
import io.floci.aws.services.rds.proxy.RdsSigV4Validator;
import io.floci.aws.services.redshift.RedshiftCredentialBroker;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.proxy.RedshiftAuthProxy;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Who logs in to a workgroup whose database has the user {@code admin} as master, since the admin is {@code chief}. */
@ResourceLock(ParallelLocks.PORTS)
class RedshiftServerlessRenamedAdminLoginTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";

    private final RedshiftCredentialBroker broker = new RedshiftCredentialBroker();
    private final BlockingQueue<Map.Entry<String, String>> backendLogins = new LinkedBlockingQueue<>();
    private ServerSocket backend;
    private RedshiftAuthProxy proxy;
    private int port;

    @BeforeEach
    void startWorkgroup() throws IOException {
        RedshiftContainerManager containers = mock(RedshiftContainerManager.class);
        RedshiftProxyManager proxies = mock(RedshiftProxyManager.class);
        String backendId = RedshiftServerlessRuntime.backendId(REGION, "wg");
        when(containers.start(ACCOUNT, backendId, "admin", "Changed123", "dev", "serverless"))
                .thenReturn(new RedshiftContainerHandle("container-id", backendId, "localhost", 5432));
        new RedshiftServerlessRuntime(containers, proxies, broker).start(ACCOUNT, REGION, "wg", "admin", "Changed123",
                "dev", new Endpoint("localhost", 7100), false,
                () -> Optional.of(new RedshiftServerlessRuntime.AdminCredentials("chief", "Changed123")), "arn",
                new RedshiftServerlessRuntime.NamespaceRoles(List.of(), null));
        ArgumentCaptor<PasswordValidator> validator = ArgumentCaptor.forClass(PasswordValidator.class);
        verify(proxies).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(), any(), validator.capture(),
                any(), any(), any());

        backend = new ServerSocket(0);
        Thread.ofVirtual().start(this::serveBackend);
        port = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy(ACCOUNT + ":" + backendId, "localhost", backend.getLocalPort(), "admin",
                "Changed123", "dev", mock(RdsSigV4Validator.class), mock(RdsProxyTlsCertificates.class),
                validator.getValue(), mock(S3Service.class), mock(IamService.class), ACCOUNT, List.of(), 5000, 5000,
                10, null, null, null, broker, mock(RedshiftDbIdentityProvisioner.class), "arn");
        proxy.start(port);
    }

    @AfterEach
    void stop() throws IOException {
        proxy.stop();
        backend.close();
    }

    @Test
    void theAdminLogsInUnderHisNewName() throws Exception {
        assertEquals('R', login("chief", "Changed123"));

        assertEquals(Map.entry("admin", "Changed123"), backendLogins.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void theMastersNameInTheDatabaseTakesTheAdminsPasswordAlone() throws Exception {
        assertEquals('E', login("admin", "wrong"));
        assertNull(backendLogins.poll());

        assertEquals('R', login("admin", "Changed123"));
        assertEquals(Map.entry("admin", "Changed123"), backendLogins.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void aWrongPasswordOfTheAdminIsRefused() throws Exception {
        assertEquals('E', login("chief", "wrong"));
        assertNull(backendLogins.poll());
    }

    @Test
    void anotherUserLogsInAsHimself() throws Exception {
        assertEquals('R', login("analyst", "own"));

        assertEquals(Map.entry("analyst", "own"), backendLogins.poll(5, TimeUnit.SECONDS));
    }

    /** The type of the message that answers the password. */
    private char login(String user, String password) throws IOException {
        try (Socket client = new Socket("localhost", port)) {
            client.setSoTimeout(5000);
            client.getOutputStream().write(PostgresWire.startupMessage(Map.of("user", user, "database", "dev")));
            client.getOutputStream().flush();
            assertEquals('R', PostgresWire.read(client.getInputStream(), 10000, "password request").type());
            PostgresWire.write(client.getOutputStream(), 'p', PostgresWire.cStringBytes(password));
            client.getOutputStream().flush();
            return (char) PostgresWire.read(client.getInputStream(), 10000, "answer").type();
        }
    }

    /** Asks for the password, lets everybody in and notes who came. */
    private void serveBackend() {
        while (!backend.isClosed()) {
            try (Socket session = backend.accept()) {
                Map<String, String> startup = PostgresWire.startupParameters(
                        PostgresWire.readStartup(session.getInputStream(), 10000, "startup").body());
                PostgresWire.write(session.getOutputStream(), 'R', PostgresWire.int32(3));
                session.getOutputStream().flush();
                byte[] password = PostgresWire.read(session.getInputStream(), 10000, "password").body();
                backendLogins.add(Map.entry(startup.get("user"), PostgresWire.cString(password, 0).value()));
                PostgresWire.write(session.getOutputStream(), 'R', new byte[4]);
                PostgresWire.write(session.getOutputStream(), 'Z', new byte[]{'I'});
                session.getOutputStream().flush();
                session.getInputStream().readAllBytes();
            } catch (IOException closed) {
                // A test ends by closing the sockets.
            }
        }
    }
}
