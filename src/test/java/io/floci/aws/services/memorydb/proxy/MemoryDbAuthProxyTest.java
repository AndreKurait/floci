package io.floci.aws.services.memorydb.proxy;

import io.floci.aws.testing.FakeRespServer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(ParallelLocks.PORTS)
class MemoryDbAuthProxyTest {

    private FakeRespServer backend;

    @BeforeEach
    void startBackend() throws IOException {
        backend = FakeRespServer.answeringOk();
    }

    @AfterEach
    void stopBackend() throws IOException {
        backend.close();
    }

    @Test
    void aClusterWithAnAclOfItsOwnRunsEachSessionUnderItsUsersAccessString() throws Exception {
        MemoryDbAuthProxy proxy = proxy(true, Map.of("reader", "on ~app:* -@all +get"));

        initialize(proxy, "reader");

        List<List<String>> commands = backend.commands();
        assertEquals(List.of("ACL", "SETUSER", "default", "reset", "off"), commands.get(2),
                "the backend's default user must not stay open to a client that sends AUTH again");
        List<String> rules = commands.get(3);
        assertEquals(List.of("ACL", "SETUSER", "reader", "reset", "on", "~app:*", "-@all", "+get"), rules.subList(0, 8));
        assertTrue(rules.contains("-config"));
        assertEquals(List.of("AUTH", "reader", rules.get(rules.indexOf("resetpass") + 1).substring(1)),
                commands.get(4));
    }

    @Test
    void aSessionWithoutAuthRunsAsTheAclsDefaultUser() throws Exception {
        MemoryDbAuthProxy proxy = proxy(true, Map.of("default", "on ~* &* +@all"));

        initialize(proxy, null);

        List<String> rules = backend.commands().get(3);
        assertTrue(rules.get(2).startsWith("floci-default-"), "default must not reopen the backend's own default user");
        assertEquals(List.of("reset", "on", "~*", "&*", "+@all"), rules.subList(3, 8));
    }

    @Test
    void aUserTheAclNoLongerHoldsIsRefused() {
        MemoryDbAuthProxy proxy = proxy(true, Map.of());

        assertThrows(IOException.class, () -> initialize(proxy, "gone"));
    }

    @Test
    void anOpenAccessClusterRunsEachSessionAsARestrictedBackendUser() throws Exception {
        MemoryDbAuthProxy proxy = proxy(false, Map.of());

        initialize(proxy, null);

        List<List<String>> commands = backend.commands();
        assertEquals(List.of("ACL", "SETUSER", "default", "reset", "off"), commands.get(2),
                "the backend's own unrestricted default user goes off");
        List<String> rules = commands.get(3);
        assertTrue(rules.get(2).startsWith("floci-default-"), rules.toString());
        assertEquals(List.of("reset", "on", "~*", "&*", "+@all"), rules.subList(3, 8));
        // AWS's restricted commands: none may have the backend replicate from, or move keys into, another cluster.
        assertTrue(rules.containsAll(List.of("-replicaof", "-slaveof", "-migrate", "-config", "-module", "-sync",
                "-psync")), rules.toString());
    }

    @Test
    void aSessionOfAClusterWithAnAclOfItsOwnSignsInAgainAsItsNewUsersBackendUser() throws Exception {
        MemoryDbAuthProxy proxy = proxy(true, Map.of("reader", "on ~app:* -@all +get"));

        List<String> credentials = proxy.backendCredentials("reader");

        List<String> rules = backend.commands().get(3);
        assertEquals(List.of("ACL", "SETUSER", "reader", "reset", "on", "~app:*", "-@all", "+get"), rules.subList(0, 8));
        assertEquals(List.of("reader", rules.get(rules.indexOf("resetpass") + 1).substring(1)), credentials);
    }

    @Test
    void aSessionOfAnOpenAccessClusterSignsInAgainAsARestrictedBackendUser() throws Exception {
        MemoryDbAuthProxy proxy = proxy(false, Map.of());

        List<String> credentials = proxy.backendCredentials("reader");

        List<String> rules = backend.commands().get(3);
        assertEquals(List.of("ACL", "SETUSER", "reader", "reset", "on", "~*", "&*", "+@all"), rules.subList(0, 8));
        assertTrue(rules.contains("-replicaof") && rules.contains("-migrate"), rules.toString());
        assertEquals(List.of("reader", rules.get(rules.indexOf("resetpass") + 1).substring(1)), credentials);
    }

    @Test
    void credentialsAreCheckedAfterSignInUnlessTheClusterIsOpenAccess() {
        assertTrue(proxy(true, Map.of()).checksCredentials());
        MemoryDbAuthProxy.AuthValidator passwordless = (username, secret) -> true;
        assertFalse(new MemoryDbAuthProxy("open", false, "localhost", backend.port(), passwordless)
                .checksCredentials());
        MemoryDbAuthProxy ownAclWithoutPasswords = new MemoryDbAuthProxy("own", false, "localhost", backend.port(),
                new MemoryDbAuthProxy.AuthValidator() {
                    @Override
                    public boolean authenticate(String username, String secret) {
                        return true;
                    }

                    @Override
                    public boolean enforcesAccessStrings() {
                        return true;
                    }
                });
        assertTrue(ownAclWithoutPasswords.checksCredentials(),
                "a user of an ACL without passwords can still sign in again as another user");
    }

    @Test
    void theAclDecidesWhichUsersSignInWithIam() {
        MemoryDbAuthProxy proxy = new MemoryDbAuthProxy("cluster", true, "localhost", backend.port(),
                new MemoryDbAuthProxy.AuthValidator() {
                    @Override
                    public boolean authenticate(String username, String secret) {
                        return true;
                    }

                    @Override
                    public boolean signsInWithIam(String username) {
                        return "iam-user".equals(username);
                    }
                });

        assertTrue(proxy.signsInWithIam("iam-user"));
        assertFalse(proxy.signsInWithIam("reader"));
    }

    @Test
    void aChangedAccessStringReachesTheBackendUserOfOpenSessions() throws Exception {
        Map<String, String> accessStrings = new ConcurrentHashMap<>(Map.of("reader", "on ~app:* -@all +get"));
        MemoryDbAuthProxy proxy = proxy(true, accessStrings);
        initialize(proxy, "reader");
        int before = backend.commands().size();

        accessStrings.put("reader", "on ~other:* -@all +ping");
        proxy.refreshUser("reader");
        proxy.refreshUser("nobody-signed-in-as");

        List<List<String>> commands = backend.commands().subList(before, backend.commands().size());
        assertEquals(2, commands.size(), commands.toString());
        assertEquals("AUTH", commands.get(0).getFirst());
        assertEquals(List.of("ACL", "SETUSER", "reader", "reset", "on", "~other:*", "-@all", "+ping"),
                commands.get(1).subList(0, 8));
    }

    @Test
    void sessionsEndWhenTheBackendDoesNotTakeTheirNewAccessString() throws Exception {
        AtomicBoolean refuses = new AtomicBoolean();
        try (FakeRespServer refusing = new FakeRespServer(command -> refuses.get() && command.contains("SETUSER")
                ? "-ERR\r\n" : "+OK\r\n")) {
            MemoryDbAuthProxy proxy = proxy(refusing.port(), true, Map.of("reader", "on ~app:* -@all +get"));
            int port = start(proxy);
            try (Socket client = signIn(port, "reader")) {
                refuses.set(true);
                proxy.refreshUser("reader");

                assertEquals(-1, client.getInputStream().read());
            } finally {
                proxy.stop();
            }
        }
    }

    @Test
    void anAclChangeEndsTheSessionsItNamesAndDecidesWhetherNewOnesMustSignIn() throws Exception {
        MemoryDbAuthProxy proxy = proxy(true, Map.of("reader", "on ~* +@all", "writer", "on ~* +@all"));
        int port = start(proxy);
        try (Socket reader = signIn(port, "reader"); Socket writer = signIn(port, "writer")) {
            proxy.aclChanged(false, "reader"::equals);

            assertEquals(-1, reader.getInputStream().read());
            send(writer, "PING");
            assertEquals("+OK", line(writer));
            assertFalse(proxy.authRequired());
            proxy.aclChanged(true, user -> false);
            assertTrue(proxy.authRequired());
        } finally {
            proxy.stop();
        }
    }

    private static int start(MemoryDbAuthProxy proxy) throws IOException {
        int port;
        try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = free.getLocalPort();
        }
        proxy.start(port);
        return port;
    }

    private static Socket signIn(int port, String username) throws IOException {
        Socket client = new Socket(InetAddress.getLoopbackAddress(), port);
        client.setSoTimeout(5_000);
        send(client, "AUTH", username, "secret");
        assertEquals("+OK", line(client));
        return client;
    }

    private static void send(Socket client, String... command) throws IOException {
        StringBuilder request = new StringBuilder("*" + command.length + "\r\n");
        for (String argument : command) {
            request.append(FakeRespServer.bulk(argument));
        }
        client.getOutputStream().write(request.toString().getBytes(StandardCharsets.UTF_8));
        client.getOutputStream().flush();
    }

    private static String line(Socket client) throws IOException {
        StringBuilder line = new StringBuilder();
        int value;
        while ((value = client.getInputStream().read()) != '\r' && value != -1) {
            line.append((char) value);
        }
        client.getInputStream().read();
        return line.toString();
    }

    private void initialize(MemoryDbAuthProxy proxy, String username) throws IOException {
        try (Socket socket = new Socket("localhost", backend.port())) {
            proxy.initializeBackend(socket, username);
        }
    }

    private MemoryDbAuthProxy proxy(boolean ownAcl, Map<String, String> accessStrings) {
        return proxy(backend.port(), ownAcl, accessStrings);
    }

    private static MemoryDbAuthProxy proxy(int backendPort, boolean ownAcl, Map<String, String> accessStrings) {
        return new MemoryDbAuthProxy("cluster", true, "localhost", backendPort,
                new MemoryDbAuthProxy.AuthValidator() {
                    @Override
                    public boolean authenticate(String username, String secret) {
                        return true;
                    }

                    @Override
                    public boolean enforcesAccessStrings() {
                        return ownAcl;
                    }

                    @Override
                    public String accessString(String username) {
                        return accessStrings.get(username);
                    }
                });
    }
}
