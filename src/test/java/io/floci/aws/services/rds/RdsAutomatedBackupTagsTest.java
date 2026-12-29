package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceAutomatedBackup;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Automated backups have tags of their own, which are not those of the database they are of: given when they start,
 * changed through the tag operations on their ARN, kept with a retained backup and gone with the backups.
 */
@ResourceLock(ParallelLocks.PORTS)
class RdsAutomatedBackupTagsTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final Map<String, String> OWN = Map.of("Owner", "database");
    private static final Map<String, String> BACKUP = Map.of("Owner", "backup");

    private final StorageBackend<String, DbInstance> instances = spy(new InMemoryStorage<String, DbInstance>());
    private RdsService rds;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.RdsServiceConfig rdsConfig = mock(EmulatorConfig.RdsServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(services.rds()).thenReturn(rdsConfig);
        when(rdsConfig.mock()).thenReturn(true);
        when(rdsConfig.proxyBasePort()).thenReturn(7000);
        when(rdsConfig.proxyMaxPort()).thenReturn(7099);
        when(rdsConfig.defaultPostgresImage()).thenReturn(Optional.empty());
        when(rdsConfig.defaultMysqlImage()).thenReturn(Optional.empty());
        when(rdsConfig.defaultMariadbImage()).thenReturn(Optional.empty());
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.resolveDefaultVpcId(any())).thenReturn("vpc-default");
        when(ec2.describeSubnets(any(), anyList(), any())).thenReturn(List.of(subnet("a"), subnet("b")));
        rds = new RdsService(mock(RdsContainerManager.class), mock(RdsProxyManager.class), ec2,
                new RegionResolver(REGION, ACCOUNT), config, instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), null, null,
                new InMemoryStorage<>(), new InMemoryStorage<>());
    }

    private static Subnet subnet(String zone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-" + zone);
        subnet.setVpcId("vpc-default");
        subnet.setAvailabilityZone(REGION + zone);
        return subnet;
    }

    private static DbInstanceSettings settings(Integer retention, Map<String, String> backupTags) {
        return new DbInstanceSettings(null, null, retention, null, null, null).withAutomatedBackupTags(backupTags);
    }

    private DbInstance create(String id, Integer retention, Map<String, String> backupTags) {
        return rds.createDbInstance(id, "postgres", "16.3", "admin", "password123", null, "db.t3.micro", 20, false,
                null, null, null, null, false, false, null, OWN, List.of(), null, REGION, true,
                settings(retention, backupTags));
    }

    private void modify(String id, Integer retention, Map<String, String> backupTags) {
        rds.modifyDbInstance(id, null, null, null, null, null, REGION, null, settings(retention, backupTags));
    }

    private static String backupArn(DbInstance instance, String region) {
        return "arn:aws:rds:" + region + ":" + ACCOUNT + ":auto-backup:ab-"
                + instance.getDbiResourceId().substring("db-".length());
    }

    private static void notFound(String code, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(404, refused.getHttpStatus());
    }

    @Test
    void theBackupsACreateStartsHaveTheTagsGivenForThem() {
        DbInstance instance = create("orders", null, BACKUP);
        String arn = backupArn(instance, REGION);

        assertEquals(BACKUP, rds.storedTags(arn));
        assertEquals(BACKUP, rds.listTagsForResource(arn, REGION));
        assertEquals(OWN, rds.storedTags(instance.getDbInstanceArn()));
        assertTrue(rds.holds(arn));
        assertFalse(rds.holds(arn.replace(ACCOUNT, "111111111111")));
        assertFalse(rds.holds(arn.replace(REGION, OTHER_REGION)));

        rds.addTagsToResource(arn, Map.of("Review", "ok"), REGION);
        rds.removeTagsFromResource(arn, List.of("Owner"), REGION);
        assertEquals(Map.of("Review", "ok"), rds.storedTags(arn));
        assertEquals(OWN, rds.storedTags(instance.getDbInstanceArn()));
        assertEquals(Map.of("Review", "ok"), described(instance, REGION).getTags());
    }

    @Test
    void tagsAreGivenOnlyToBackupsThatStart() {
        DbInstance instance = create("orders", 0, BACKUP);
        String arn = backupArn(instance, REGION);
        assertFalse(rds.holds(arn));
        notFound("DBInstanceAutomatedBackupNotFound", () -> rds.listTagsForResource(arn, REGION));

        modify("orders", 3, BACKUP);
        assertEquals(BACKUP, rds.storedTags(arn));
        // "If automated backups already exists, use AddTagsToResource API instead."
        modify("orders", 5, Map.of("Owner", "other"));
        assertEquals(BACKUP, rds.storedTags(arn));

        // A retention of 0 ends the backups, and those a later one starts are new.
        modify("orders", 0, Map.of());
        assertFalse(rds.holds(arn));
        modify("orders", 3, Map.of());
        assertTrue(rds.holds(arn));
        assertEquals(Map.of(), rds.storedTags(arn));
    }

    @Test
    void aRestoredInstancesBackupsAreTaggedOnceItIsThere() {
        DbInstance backedUp = create("restored", 1, Map.of());
        rds.tagNewInstanceBackups(REGION, "restored", BACKUP);
        assertEquals(BACKUP, rds.storedTags(backupArn(backedUp, REGION)));

        DbInstance without = create("plain", 0, Map.of());
        rds.tagNewInstanceBackups(REGION, "plain", BACKUP);
        assertFalse(rds.holds(backupArn(without, REGION)));
        assertEquals(Map.of(), rds.getDbInstance("plain", REGION).getAutomatedBackupTags());
    }

    @Test
    void aRetainedBackupKeepsItsTagsAndCanBeTagged() {
        DbInstance instance = create("orders", 3, BACKUP);
        String arn = backupArn(instance, REGION);
        rds.deleteDbInstance("orders", REGION, false);

        assertEquals(DbInstanceAutomatedBackup.RETAINED, described(instance, REGION).getStatus());
        assertEquals(BACKUP, rds.storedTags(arn));
        rds.addTagsToResource(arn, Map.of("Review", "ok"), REGION);
        assertEquals(Map.of("Owner", "backup", "Review", "ok"), rds.storedTags(arn));
        assertEquals(Map.of("Owner", "backup", "Review", "ok"), described(instance, REGION).getTags());

        rds.deleteDbInstanceAutomatedBackup(REGION, null, arn);
        assertFalse(rds.holds(arn));
        notFound("DBInstanceAutomatedBackupNotFound",
                () -> rds.addTagsToResource(arn, Map.of("Review", "ok"), REGION));
    }

    @Test
    void aReplicaHasTheTagsItsReplicationWasStartedWith() {
        DbInstance source = create("orders", 3, BACKUP);
        String replica = backupArn(source, OTHER_REGION);
        rds.startDbInstanceAutomatedBackupsReplication(OTHER_REGION, source.getDbInstanceArn(), null, null,
                Map.of("Owner", "replica"), null);

        assertEquals(Map.of("Owner", "replica"), rds.storedTags(replica));
        assertEquals(BACKUP, rds.storedTags(backupArn(source, REGION)));
        rds.stopDbInstanceAutomatedBackupsReplication(OTHER_REGION, source.getDbInstanceArn());
        assertEquals(Map.of("Owner", "replica"), rds.storedTags(replica));
        rds.startDbInstanceAutomatedBackupsReplication(OTHER_REGION, source.getDbInstanceArn(), null, null, null);
        assertEquals(Map.of(), rds.storedTags(replica));
    }

    @Test
    void aClustersBackupsHaveTagsOfTheirOwn() {
        DbCluster cluster = rds.createDbCluster("sales", "aurora-postgresql", "16.4", "admin", "password123", null,
                false, null);
        String arn = "arn:aws:rds:" + REGION + ":" + ACCOUNT + ":cluster-auto-backup:"
                + cluster.getDbClusterResourceId();
        assertEquals(Map.of(), rds.storedTags(arn));
        assertTrue(rds.holds(arn));
        rds.tagNewClusterBackups(REGION, "sales", BACKUP);
        assertEquals(BACKUP, rds.listTagsForResource(arn, REGION));
        assertEquals(Map.of(), rds.storedTags(cluster.getDbClusterArn()));

        rds.deleteDbCluster("sales", REGION, false);
        assertEquals(BACKUP, rds.storedTags(arn));
        rds.removeTagsFromResource(arn, List.of("Owner"), REGION);
        assertEquals(Map.of(), rds.storedTags(arn));
        rds.deleteDbClusterAutomatedBackup(REGION, cluster.getDbClusterResourceId());
        assertFalse(rds.holds(arn));
        notFound("DBClusterAutomatedBackupNotFoundFault", () -> rds.listTagsForResource(arn, REGION));
    }

    @Test
    void aTagChangeTheStoreRefusesLeavesTheTagsTheyHad() {
        DbInstance instance = create("orders", 3, BACKUP);
        String arn = backupArn(instance, REGION);
        doThrow(new IllegalStateException("disk full")).when(instances).put(anyString(), any());
        assertEquals("disk full", assertThrows(IllegalStateException.class,
                () -> rds.addTagsToResource(arn, Map.of("Owner", "other"), REGION)).getMessage());
        assertEquals(BACKUP, rds.storedTags(arn));
    }

    private DbInstanceAutomatedBackup described(DbInstance instance, String region) {
        return rds.describeDbInstanceAutomatedBackups(region, instance.getDbiResourceId(), null, null, List.of(),
                List.of(), List.of(), null, null).backups().getFirst();
    }
}
