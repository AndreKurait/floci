package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.ParameterGroup;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.NamedVpcs;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Forward-compatibility guard: a {@code memorydb-clusters.json} snapshot written by an
 * older build still carried the now-removed {@code authToken}/{@code authMode} fields.
 * {@link PersistentStorage} uses a plain ObjectMapper (which fails on unknown properties
 * by default), so without {@code @JsonIgnoreProperties(ignoreUnknown = true)} on
 * {@link Cluster} the load would throw and the entire cluster store would start empty.
 */
class MemoryDbPersistenceTest {

    private static final String ACCOUNT = "111111111111";
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String PARAMETER_GROUPS = "memorydb-parameter-groups.json";
    private static final String SUBNET_GROUPS = "memorydb-subnet-groups.json";

    @Test
    void persistsBackendVolumeIdentityAcrossReload(@TempDir Path dir) {
        Path file = dir.resolve("memorydb-clusters.json");
        PersistentStorage<String, Cluster> original =
                new PersistentStorage<>(file, new TypeReference<Map<String, Cluster>>() {});
        Cluster cluster = new Cluster();
        cluster.setName("durable");
        cluster.setVolumeId("incarnation-a");
        original.put("durable", cluster);
        original.flush();

        PersistentStorage<String, Cluster> reloaded =
                new PersistentStorage<>(file, new TypeReference<Map<String, Cluster>>() {});
        reloaded.load();

        assertEquals("incarnation-a", reloaded.get("durable").orElseThrow().getVolumeId());
    }

    @Test
    void loadsLegacySnapshotContainingRemovedAuthFields(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("memorydb-clusters.json");
        Files.writeString(file, """
                {
                  "legacy-cluster": {
                    "name": "legacy-cluster",
                    "status": "AVAILABLE",
                    "nodeType": "db.t4g.small",
                    "aclName": "open-access",
                    "authMode": "PASSWORD",
                    "authToken": "old-plaintext-token",
                    "arn": "arn:aws:memorydb:us-east-1:000000000000:cluster/legacy-cluster"
                  }
                }
                """);

        PersistentStorage<String, Cluster> storage =
                new PersistentStorage<>(file, new TypeReference<Map<String, Cluster>>() {});
        storage.load();

        Optional<Cluster> loaded = storage.get("legacy-cluster");
        assertTrue(loaded.isPresent(), "legacy cluster must survive the schema change");
        assertEquals("legacy-cluster", loaded.get().getName());
        assertEquals("open-access", loaded.get().getAclName());
    }

    // Catches: parameter groups, their values or their tags gone after the upgrade from the older form of a record.
    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void takesOverParameterGroupsOfAnEarlierFloci(String mode, @TempDir Path dir) {
        StorageFactory earlier = StorageFactories.open(dir, mode, ACCOUNT);
        AccountAwareStorageBackend<Map<String, Object>> records =
                earlier.create("memorydb", PARAMETER_GROUPS, new TypeReference<>() {});
        JsonMapper.shared().readValue("""
                {
                  "%1$s/aws:us-east-1:orders": {
                    "accountId": "%1$s", "region": "us-east-1", "partition": "aws", "name": "orders",
                    "arn": "arn:aws:memorydb:us-east-1:%1$s:parametergroup/orders", "family": "memorydb_redis7",
                    "description": "ours", "generation": "g-1", "revision": 2,
                    "catalogVersion": "floci-memorydb-parameters-v1",
                    "overrides": {"timeout": "20", "proto-max-bulk-len": "1048576"}, "tags": {"team": "blue"}
                  },
                  "%2$s/aws:us-east-1:default.memorydb-redis7": {
                    "accountId": "%2$s", "region": "us-east-1", "partition": "aws",
                    "name": "default.memorydb-redis7",
                    "arn": "arn:aws:memorydb:us-east-1:%2$s:parametergroup/default.memorydb-redis7",
                    "family": "memorydb_redis7", "description": "Default parameter group for memorydb_redis7",
                    "generation": "default", "revision": 1, "catalogVersion": "floci-memorydb-parameters-v1",
                    "overrides": {}, "tags": {"keep": "yes"}
                  }
                }
                """.formatted(ACCOUNT, OTHER_ACCOUNT), new TypeReference<Map<String, Map<String, Object>>>() {})
                .forEach((key, value) -> records.putForAccount(key.substring(0, key.indexOf('/')),
                        key.substring(key.indexOf('/') + 1), value));
        earlier.shutdownAll();

        // Twice: as the earlier Floci left the records, and as the first start wrote them.
        for (int start = 0; start < 2; start++) {
            StorageFactory storage = StorageFactories.open(dir, mode, ACCOUNT);
            MemoryDbGroupService groups = groups(storage);
            AccountAwareStorageBackend<ParameterGroup> stored = storage.create("memorydb", PARAMETER_GROUPS,
                    new TypeReference<Map<String, ParameterGroup>>() {});
            assertEquals(Set.of(ACCOUNT + "/us-east-1:orders", OTHER_ACCOUNT + "/us-east-1:default.memorydb-redis7"),
                    stored.scanAllAccountsRaw().keySet());

            ParameterGroup orders = groups.describeParameterGroups("orders", REGION).getFirst();
            assertEquals(new ParameterGroup("orders", "memorydb_redis7", "ours",
                    "arn:aws:memorydb:us-east-1:" + ACCOUNT + ":parametergroup/orders",
                    Map.of("timeout", "20", "proto-max-bulk-len", "1048576"), Map.of("team", "blue")), orders);
            assertEquals(Map.of("team", "blue"), groups.parameterGroupTags(orders.arn(), "aws", REGION, ACCOUNT));
            assertEquals("20", groups.describeParameters("orders", REGION).stream()
                    .filter(value -> value.parameter().name().equals("timeout")).findFirst().orElseThrow().value());
            assertEquals(Map.of("keep", "yes"),
                    groups.storedTags(OTHER_ACCOUNT, "parametergroup", "default.memorydb-redis7", REGION));
            groups.updateParameterGroup("orders", List.of(Map.entry("activedefrag", "yes")), REGION);
            groups.resetParameterGroup("orders", false, List.of("activedefrag"), REGION);
            storage.shutdownAll();
        }
    }

    // Catches: a subnet group without its subnets, and so a cluster its VPC's workloads no longer reach.
    @Test
    void takesOverSubnetGroupsOfAnEarlierFloci(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(SUBNET_GROUPS);
        Files.writeString(file, """
                {
                  "%1$s/us-east-1:orders": {
                    "name": "orders", "arn": "arn:aws:memorydb:us-east-1:%1$s:subnetgroup/orders",
                    "description": "ours", "vpcId": "vpc-1",
                    "subnetAvailabilityZones": {"subnet-2": "us-east-1b", "subnet-1": "us-east-1a"},
                    "tags": {"team": "blue"}
                  }
                }
                """.formatted(ACCOUNT));

        for (int start = 0; start < 2; start++) {
            PersistentStorage<String, SubnetGroup> stored =
                    new PersistentStorage<>(file, new TypeReference<Map<String, SubnetGroup>>() {});
            stored.load();
            MemoryDbGroupService groups = groups(new InMemoryStorageFactory(ACCOUNT).withStore(SUBNET_GROUPS, stored));

            SubnetGroup orders = groups.describeSubnetGroups("orders", REGION).getFirst();
            assertEquals("vpc-1", orders.vpcId());
            assertEquals(List.of(new SubnetGroup.Member("subnet-2", "us-east-1b"),
                    new SubnetGroup.Member("subnet-1", "us-east-1a")), orders.subnets());
            assertEquals(Map.of("team", "blue"), groups.storedTags(ACCOUNT, "subnetgroup", "orders", REGION));
            groups.updateSubnetGroup("orders", start == 0 ? "changed" : "changed again", List.of(), REGION);
            stored.flush();
        }
    }

    private static MemoryDbGroupService groups(StorageFactory storage) {
        return new MemoryDbGroupService(storage, new RegionResolver(REGION, ACCOUNT), mock(Ec2Service.class),
                new NamedVpcs());
    }
}
