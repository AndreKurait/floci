package io.floci.aws.services.secretsmanager;

import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A secret's resource policy and tags are authorization inputs IAM reads from the stored secret: a store that refuses
 * the write, of the secret or of one of its replicas, must leave the policy and tags it evaluates unchanged, and every
 * writer of the secret takes the one lock its policy and tag writes take.
 */
class SecretsManagerPolicyCommitTest {
    private static final String REGION = "us-east-1";
    private static final String REPLICA_REGION = "eu-west-1";
    private static final String OLD_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String NEW_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\"}]}";

    private final AtomicBoolean refuseAll = new AtomicBoolean();
    private final AtomicBoolean refuseReplicas = new AtomicBoolean();
    private final List<SecretsManagerService> owned = new ArrayList<>();

    private SecretsManagerService service(StorageBackend<String, Secret> store) {
        SecretsManagerService service = new SecretsManagerService(store, 30);
        owned.add(service);
        return service;
    }

    @AfterEach
    void shutdown() {
        owned.forEach(SecretsManagerService::shutdown);
    }

    private InMemoryStorage<String, Secret> refusingStore() {
        return new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, Secret value) {
                if (refuseAll.get() || refuseReplicas.get() && value.isReplica()) {
                    throw new IllegalStateException("the secret store refused the write");
                }
                super.put(key, value);
            }
        };
    }

    @BeforeEach
    void reset() {
        refuseAll.set(false);
        refuseReplicas.set(false);
    }

    @Test
    void aRefusedPolicyWriteLeavesThePolicyIamReads() {
        SecretsManagerService service = service(refusingStore());
        Secret secret = service.createSecret("guarded", "v", null, null, null, null, REGION);
        service.putResourcePolicy("guarded", OLD_POLICY, REGION);
        refuseAll.set(true);

        assertThrows(IllegalStateException.class, () -> service.putResourcePolicy("guarded", NEW_POLICY, REGION));
        assertEquals(Optional.of(OLD_POLICY), service.storedResourcePolicy(secret.getArn()));
        assertThrows(IllegalStateException.class, () -> service.deleteResourcePolicy("guarded", REGION));
        assertEquals(Optional.of(OLD_POLICY), service.storedResourcePolicy(secret.getArn()));

        refuseAll.set(false);
        service.putResourcePolicy("guarded", NEW_POLICY, REGION);
        assertEquals(Optional.of(NEW_POLICY), service.storedResourcePolicy(secret.getArn()));
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsIamReads() {
        SecretsManagerService service = service(refusingStore());
        Secret secret = service.createSecret("guarded", "v", null, null, null,
                List.of(new Secret.Tag("owner", "platform")), REGION);
        refuseAll.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource("guarded", List.of(new Secret.Tag("env", "dev")), REGION));
        assertEquals(Map.of("owner", "platform"), service.storedTags(secret.getArn()));
        assertThrows(IllegalStateException.class, () -> service.untagResource("guarded", List.of("owner"), REGION));
        assertEquals(Map.of("owner", "platform"), service.storedTags(secret.getArn()));
    }

    /** The primary is written first and then each replica: a replica that refuses must not leave the primary changed. */
    @Test
    void aReplicaThatRefusesTheWriteLeavesThePolicyAndTagsOfEveryRegion() {
        SecretsManagerService service = service(refusingStore());
        service.createSecret("guarded", "v", null, null, null, List.of(new Secret.Tag("owner", "platform")), REGION);
        Secret primary = service.replicateSecretToRegions("guarded",
                List.of(new SecretsManagerService.ReplicaRegion(REPLICA_REGION, null)), false, REGION);
        service.putResourcePolicy("guarded", OLD_POLICY, REGION);
        refuseReplicas.set(true);

        assertThrows(IllegalStateException.class, () -> service.putResourcePolicy("guarded", NEW_POLICY, REGION));
        assertEquals(Optional.of(OLD_POLICY), service.storedResourcePolicy(primary.getArn()));
        assertThrows(IllegalStateException.class,
                () -> service.tagResource("guarded", List.of(new Secret.Tag("env", "dev")), REGION));
        assertEquals(Map.of("owner", "platform"), service.storedTags(primary.getArn()));

        refuseReplicas.set(false);
        assertEquals(Map.of("owner", "platform"), tagsOf(service, "guarded", REPLICA_REGION));
    }

    @Test
    void aTagWriteWaitsForAPolicyWriteInFlight() throws Exception {
        ParkingStore<Secret> store = new ParkingStore<>();
        SecretsManagerService service = service(store);
        Secret secret = service.createSecret("guarded", "v", null, null, null,
                List.of(new Secret.Tag("owner", "platform")), REGION);
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store,
                () -> service.putResourcePolicy("guarded", NEW_POLICY, REGION),
                () -> service.untagResource("guarded", List.of("owner"), REGION));

        assertEquals(Optional.of(NEW_POLICY), service.storedResourcePolicy(secret.getArn()));
        assertEquals(Map.of(), service.storedTags(secret.getArn()));
    }

    @Test
    void aPolicyDeleteWaitsForAPolicyWriteInFlight() throws Exception {
        ParkingStore<Secret> store = new ParkingStore<>();
        SecretsManagerService service = service(store);
        Secret secret = service.createSecret("guarded", "v", null, null, null, null, REGION);
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store,
                () -> service.putResourcePolicy("guarded", NEW_POLICY, REGION),
                () -> service.deleteResourcePolicy("guarded", REGION));

        assertEquals(Optional.empty(), service.storedResourcePolicy(secret.getArn()).filter(p -> !p.isBlank()));
    }

    private static Map<String, String> tagsOf(SecretsManagerService service, String name, String region) {
        Map<String, String> tags = new LinkedHashMap<>();
        service.describeSecret(name, region).getTags().forEach(tag -> tags.put(tag.key(), tag.value()));
        return tags;
    }
}
