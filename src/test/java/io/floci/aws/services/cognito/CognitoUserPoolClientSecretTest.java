package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.model.UserPoolClientSecret;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ParkingStore;
import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** The secrets added to and deleted from an app client are stored, and no other change of the client undoes that. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoUserPoolClientSecretTest {

    private static final String SECRET = "a".repeat(24);

    private final ParkingStore<UserPoolClient> clients = new ParkingStore<>();
    private final Queue<RuntimeException> refusals = new ConcurrentLinkedQueue<>();
    private CognitoService service = service(clients);
    private String pool;
    private String client;

    @AfterEach
    void release() {
        clients.release();
    }

    @Test
    void aSecretAddedWhileTheClientIsUpdatedIsKept() throws InterruptedException {
        createClient();
        String first = secrets().getFirst();

        overlap(this::rename, () -> service.addUserPoolClientSecret(client, SECRET, pool));

        assertEquals(List.of(), List.copyOf(refusals));
        assertEquals("renamed", service.describeUserPoolClient(client).getClientName());
        assertEquals(List.of(first, SECRET), secrets());
    }

    @Test
    void aSecretDeletedWhileTheClientIsUpdatedStaysDeleted() throws InterruptedException {
        createClient();
        String leaked = service.listUserPoolClientSecrets(pool, client).getFirst().getClientSecretId();
        service.addUserPoolClientSecret(client, SECRET, pool);

        overlap(this::rename, () -> service.deleteUserPoolClientSecret(client, leaked, pool));

        assertEquals(List.of(), List.copyOf(refusals));
        assertEquals("renamed", service.describeUserPoolClient(client).getClientName());
        assertEquals(List.of(SECRET), secrets());
        assertNull(service.describeUserPoolClient(client).getClientSecret());
    }

    @Test
    void aClientDeletedWhileASecretIsAddedStaysDeleted() throws InterruptedException {
        createClient();

        overlap(() -> service.addUserPoolClientSecret(client, SECRET, pool),
                () -> service.deleteUserPoolClient(pool, client));

        assertEquals(List.of(), List.copyOf(refusals));
        assertEquals(List.of(), clients.scan(key -> true));
    }

    /** As CloudFormation deletes one, by its ID alone. */
    @Test
    void aClientDeletedByItsIdWhileItIsUpdatedStaysDeleted() throws InterruptedException {
        createClient();

        overlap(this::rename, () -> service.deleteUserPoolClient(client));

        assertEquals(List.of(), List.copyOf(refusals));
        assertEquals(List.of(), clients.scan(key -> true));
    }

    @Test
    void theSecretsAreAsTheyWereLeftAfterARestart(@TempDir Path directory) {
        Path file = directory.resolve("clients.json");
        service = service(new PersistentStorage<>(file, new TypeReference<>() { }));
        createClient();
        String first = service.listUserPoolClientSecrets(pool, client).getFirst().getClientSecretId();

        service.addUserPoolClientSecret(client, SECRET, pool);
        assertEquals(2, stored(file).getUserPoolClientSecrets().size());

        service.deleteUserPoolClientSecret(client, first, pool);
        assertEquals(List.of(SECRET), stored(file).getUserPoolClientSecrets().stream()
                .map(UserPoolClientSecret::getClientSecretValue).toList());
        assertNull(stored(file).getClientSecret());
    }

    @ParameterizedTest
    @ValueSource(strings = {"b2C3d4E5f6G7h8I9j0K1l2M3-x", "b2C3d4E5f6G7h8I9j0K1l2M3+x"})
    void aSecretOfTheCallersOwnMayHaveAHyphenOrAPlus(String secret) {
        createClient();

        service.addUserPoolClientSecret(client, secret, pool);

        assertEquals(secret, secrets().getLast());
    }

    @Test
    void aRefusedSecretChangesNothing() {
        createClient();
        List<String> before = secrets();

        assertThrows(AwsException.class, () -> service.addUserPoolClientSecret(client, "short", pool));
        assertThrows(AwsException.class, () -> service.deleteUserPoolClientSecret(client, "other", pool));

        assertEquals(before, secrets());
    }

    /** Holds {@code change} as it stores the client until {@code other} is done or waits for it. */
    private void overlap(Runnable change, Runnable other) throws InterruptedException {
        Thread changing = new Thread(() -> recordRefusal(change), "change");
        Thread waiting = new Thread(() -> recordRefusal(other), "other");
        clients.parkNextWrite();
        changing.start();
        assertTrue(clients.awaitParked(), "the change stores the client");
        waiting.start();
        ThreadStates.awaitBlockedOrDone(waiting);
        clients.release();
        changing.join();
        waiting.join();
    }

    private void recordRefusal(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            refusals.add(e);
        }
    }

    private void createClient() {
        pool = service.createUserPool(Map.of("PoolName", "pool"), "us-east-1").getId();
        client = service.createUserPoolClient(pool, "client", true, false, List.of(), List.of()).getClientId();
    }

    private void rename() {
        service.updateUserPoolClient(pool, client, "renamed", null, null, null);
    }

    private List<String> secrets() {
        return service.listUserPoolClientSecrets(pool, client).stream()
                .map(UserPoolClientSecret::getClientSecretValue).toList();
    }

    private UserPoolClient stored(Path file) {
        PersistentStorage<String, UserPoolClient> restarted = new PersistentStorage<>(file, new TypeReference<>() { });
        restarted.load();
        return restarted.get(client).orElseThrow();
    }

    private static CognitoService service(StorageBackend<String, UserPoolClient> clients) {
        return new CognitoService(new InMemoryStorage<>(), clients, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566", "cloudfront.net",
                new RegionResolver("us-east-1", "000000000000"), null, mock(AcmService.class));
    }
}
