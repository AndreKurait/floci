package io.floci.aws.services.cloudformation;

import io.floci.aws.services.rds.RdsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.AdditionalStorageVolumeOutput;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DBInstanceAutomatedBackup;
import software.amazon.awssdk.services.rds.model.DBSnapshot;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.FAILING_RESOURCE_REASON;
import static io.floci.aws.testing.CfnStackWaits.failedResourceReason;
import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.Ec2Requests.defaultSecurityGroupId;
import static io.floci.aws.testing.RdsRequests.auroraClusterWithMember;
import static io.floci.aws.testing.RdsRequests.vpcSecurityGroupIds;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code VPCSecurityGroups} and {@code StorageEncrypted} on {@code AWS::RDS::DBInstance}, read back
 * through the AWS SDK: the groups follow the template in place, through a failed update, a group of
 * another VPC that RDS refuses, and a template that drops them, and a change of {@code StorageEncrypted}
 * either way replaces the instance. The backup, storage and monitoring settings follow the template too, and a failed
 * update puts them back, the replication of the automated backups included. A read replica, a restored snapshot and a point in time copy their source, and a replica whose
 * source the template drops is promoted. A cluster member's groups are its cluster's, so an update that
 * changes them fails, even when the template does so only through a parameter or a replaced group.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsDbInstanceIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-db");

    @Inject
    RdsService rdsService;

    @Inject
    CloudFormationService cloudFormationService;

    @Test
    void securityGroupsFollowTheTemplateThroughChangeRollbackAndRemoval() {
        Stack created = stack.create(template("First", false, false));
        String id = output(created, "DbId");
        assertEquals(List.of(output(created, "FirstId")), vpcSecurityGroupIds(rds(), id));

        Stack changed = stack.update(template("Second", false, false), "UPDATE_COMPLETE");
        assertEquals(id, output(changed, "DbId"));
        assertEquals(List.of(output(changed, "SecondId")), vpcSecurityGroupIds(rds(), id));

        stack.update(template("First", false, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(output(changed, "SecondId")), vpcSecurityGroupIds(rds(), id));

        // RDS refuses a group of another VPC, so the update rolls back and the instance keeps its group.
        stack.update(template("Outside", false, false), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(output(changed, "SecondId")), vpcSecurityGroupIds(rds(), id));

        // As AWS's handler does, a template that drops the groups puts the instance on its VPC's default group.
        Stack cleared = stack.update(template(null, false, false), "UPDATE_COMPLETE");
        assertEquals(id, output(cleared, "DbId"));
        assertEquals(List.of(defaultSecurityGroupId(stack.client(Ec2Client.builder()),
                instance(id).dbSubnetGroup().vpcId())), vpcSecurityGroupIds(rds(), id));
    }

    @Test
    void aStorageEncryptedChangeReplacesTheInstanceAndAFailedOneKeepsIt() {
        String id = output(stack.create(template(null, true, false)), "DbId");
        assertTrue(instance(id).storageEncrypted());

        // Dropping StorageEncrypted asks for an unencrypted instance, which only a new one can be.
        stack.update(template(null, false, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(id), stackInstanceIds(), "the replacement is deleted again");
        assertTrue(instance(id).storageEncrypted());

        String unencrypted = output(stack.update(template(null, false, false), "UPDATE_COMPLETE"), "DbId");
        assertNotEquals(id, unencrypted);
        assertFalse(instance(unencrypted).storageEncrypted());
        assertEquals(List.of(unencrypted), stackInstanceIds(), "the prior instance is deleted once the update commits");

        String encrypted = output(stack.update(template(null, true, false), "UPDATE_COMPLETE"), "DbId");
        assertNotEquals(unencrypted, encrypted);
        assertTrue(instance(encrypted).storageEncrypted());
        assertEquals(List.of(encrypted), stackInstanceIds());
    }

    @Test
    void aRenamedInstanceIsDeletedOnlyWhenTheUpdateCommitsAndComesBackWhenItFails() {
        String old = stack.name() + "-old";
        String renamed = stack.name() + "-new";
        stack.create(renamedInstanceTemplate(old, null, false));
        assertEquals(List.of(old), existing(old, renamed));

        // A later resource fails the update: the new instance goes again and the old one was never touched.
        stack.update(renamedInstanceTemplate(renamed, null, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(old), existing(old, renamed));

        Stack committed = stack.update(renamedInstanceTemplate(renamed, null, false), "UPDATE_COMPLETE");
        assertEquals(renamed, output(committed, "DbId"));
        assertEquals(List.of(renamed), existing(old, renamed));
    }

    @Test
    void aRenamedInstanceUnderRetainOutlivesTheUpdate() {
        String old = stack.name() + "-old";
        String renamed = stack.name() + "-new";
        stack.create(renamedInstanceTemplate(old, "Retain", false));

        stack.update(renamedInstanceTemplate(renamed, "Retain", false), "UPDATE_COMPLETE");

        assertEquals(List.of(old, renamed), existing(old, renamed));
        rds().deleteDBInstance(request -> request.dbInstanceIdentifier(old).skipFinalSnapshot(true));
    }

    @Test
    void aRenamedInstanceUnderSnapshotLeavesASnapshotOfTheOldOne() {
        String old = stack.name() + "-old";
        String renamed = stack.name() + "-new";
        stack.create(renamedInstanceTemplate(old, "Snapshot", false));

        stack.update(renamedInstanceTemplate(renamed, "Snapshot", false), "UPDATE_COMPLETE");

        assertEquals(List.of(renamed), existing(old, renamed));
        List<String> snapshots = rds().describeDBSnapshots(request -> request.dbInstanceIdentifier(old)).dbSnapshots()
                .stream().map(DBSnapshot::dbSnapshotIdentifier).toList();
        assertEquals(1, snapshots.size());
        assertTrue(snapshots.getFirst().startsWith(old + "-"), snapshots.getFirst());
        rds().deleteDBSnapshot(request -> request.dbSnapshotIdentifier(snapshots.getFirst()));
    }

    /**
     * RDS cannot make a storage smaller, so a template that asks for it fails. A rollback keeps the larger one, and the
     * engine version that it finds.
     */
    @Test
    void anUpdateChangesTheClassStorageAndVersionAndAFailedOnePutsTheClassBack() {
        String id = output(stack.create(sized("db.t3.micro", 20, "16.3", false)), "DbId");

        stack.update(sized("db.t3.small", 30, "16.4", false), "UPDATE_COMPLETE");
        assertSize(id, "db.t3.small", 30, "16.4");

        stack.update(sized("db.t3.medium", 40, "16.4", true), "UPDATE_ROLLBACK_COMPLETE");
        assertSize(id, "db.t3.small", 40, "16.4");

        stack.update(sized("db.t3.small", 25, "16.4", false), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(failedResourceReason(stack.name()).contains("Invalid storage size"));
        assertSize(id, "db.t3.small", 40, "16.4");

        stack.update(sized("db.t3.medium", 40, "16.5", true), "UPDATE_ROLLBACK_COMPLETE");
        assertSize(id, "db.t3.small", 40, "16.5");
    }

    /** As AWS's handler, which sends the update the other way round: what the first template leaves out stays. */
    @Test
    void aRollbackPutsBackWhatThePreviousTemplateDeclaresAndLeavesTheRest() {
        String id = output(stack.create(withSettings(", \"CopyTagsToSnapshot\": false", false)), "DbId");
        List<String> groups = vpcSecurityGroupIds(rds(), id);

        stack.update(withSettings("""
                , "CopyTagsToSnapshot": true, "EnableIAMDatabaseAuthentication": true, "BackupRetentionPeriod": 6,
                "MultiAZ": true, "MaxAllocatedStorage": 200, "EnableCloudwatchLogsExports": ["postgresql"],
                "VPCSecurityGroups": [{"Fn::GetAtt": ["Second", "GroupId"]}]""", true)
                .replace("password123", "changed-Pw-2"), "UPDATE_ROLLBACK_COMPLETE");

        assertSignIn(id, 6, "password123");
        DBInstance instance = instance(id);
        assertEquals(List.of(false, true, 100, List.of(), groups), List.of(instance.copyTagsToSnapshot(),
                instance.multiAZ(), instance.maxAllocatedStorage(), instance.enabledCloudwatchLogsExports(),
                vpcSecurityGroupIds(rds(), id)));
    }

    @Test
    void theBackupStorageAndMonitoringSettingsFollowTheTemplateAndARollbackPutsThemBack() {
        String first = """
                , "BackupRetentionPeriod": 5, "PreferredBackupWindow": "01:00-02:00", "CopyTagsToSnapshot": true,
                "PreferredMaintenanceWindow": "sun:03:00-sun:04:00", "StorageType": "io1", "Iops": 1000,
                "MaxAllocatedStorage": 200, "MultiAZ": true, "AutoMinorVersionUpgrade": false,
                "MonitoringInterval": 60, "MonitoringRoleArn": "arn:aws:iam::000000000000:role/metrics",
                "EnableCloudwatchLogsExports": ["postgresql", "upgrade"],
                "EnablePerformanceInsights": true, "PerformanceInsightsRetentionPeriod": 31,
                "DeleteAutomatedBackups": false""";
        String id = output(stack.create(withSettings(first, false)), "DbId");
        assertSettings(id, 5, true, 200, List.of("postgresql", "upgrade"), 60, 31);
        DBInstance created = instance(id);
        assertEquals(List.of("01:00-02:00", "sun:03:00-sun:04:00", "io1", 1000, true, false),
                List.of(created.preferredBackupWindow(), created.preferredMaintenanceWindow(), created.storageType(),
                        created.iops(), created.copyTagsToSnapshot(), created.autoMinorVersionUpgrade()));

        // The dropped limit goes to the storage there is, which turns autoscaling off, and the log types are turned off.
        String second = first.replace("\"BackupRetentionPeriod\": 5", "\"BackupRetentionPeriod\": 9")
                .replace("\"MaxAllocatedStorage\": 200, \"MultiAZ\": true", "\"MultiAZ\": false")
                .replace("\"EnableCloudwatchLogsExports\": [\"postgresql\", \"upgrade\"],", "");
        assertEquals(id, output(stack.update(withSettings(second, false), "UPDATE_COMPLETE"), "DbId"));
        assertSettings(id, 9, false, 100, List.of(), 60, 31);

        String third = first.replace("\"BackupRetentionPeriod\": 5", "\"BackupRetentionPeriod\": 1")
                .replace("\"MonitoringInterval\": 60", "\"MonitoringInterval\": 15")
                .replace("\"PerformanceInsightsRetentionPeriod\": 31", "\"PerformanceInsightsRetentionPeriod\": 62");
        stack.update(withSettings(third, true), "UPDATE_ROLLBACK_COMPLETE");
        assertSettings(id, 9, false, 100, List.of(), 60, 31);

        CfnStackWaits.deleteStack(stack.name());
        List<DBInstanceAutomatedBackup> kept = rds().describeDBInstanceAutomatedBackups(request ->
                request.dbiResourceId(created.dbiResourceId())).dbInstanceAutomatedBackups();
        assertEquals(List.of("retained"), kept.stream().map(DBInstanceAutomatedBackup::status).toList());
        rds().deleteDBInstanceAutomatedBackup(request -> request.dbiResourceId(created.dbiResourceId()));
    }

    /** The two of SQL Server's settings that it is installed with replace the instance, the others change on it. */
    @Test
    void theSettingsOfASqlServerInstanceFollowTheTemplate() {
        String settings = """
                , "CharacterSetName": "Latin1_General_BIN2", "Timezone": "%s",
                "ProcessorFeatures": [{"Name": "coreCount", "Value": "%s"}, {"Name": "threadsPerCore", "Value": "1"}],
                "AdditionalStorageVolumes": [{"VolumeName": "%s", "StorageType": "gp3", "AllocatedStorage": "50"}]""";
        String id = output(stack.create(sqlServer(settings.formatted("UTC", 4, "RDSDBDATA2"), false)), "DbId");
        assertSqlServer(id, "UTC", "4", "rdsdbdata2");

        stack.update(sqlServer(settings.formatted("UTC", 6, "RDSDBDATA3"), true), "UPDATE_ROLLBACK_COMPLETE");
        assertSqlServer(id, "UTC", "4", "rdsdbdata2");

        Stack changed = stack.update(sqlServer(settings.formatted("UTC", 6, "RDSDBDATA3"), false), "UPDATE_COMPLETE");
        assertEquals(id, output(changed, "DbId"));
        assertSqlServer(id, "UTC", "6", "rdsdbdata3");

        String moved = output(stack.update(sqlServer(settings.formatted("GMT Standard Time", 6, "RDSDBDATA3"), false),
                "UPDATE_COMPLETE"), "DbId");
        assertNotEquals(id, moved);
        assertSqlServer(moved, "GMT Standard Time", "6", "rdsdbdata3");
        assertEquals(List.of(moved), stackInstanceIds());
    }

    private String sqlServer(String settings, boolean fails) {
        return withSettings(settings, fails).replace("\"postgres\"", "\"sqlserver-se\"")
                .replace("db.t3.micro", "db.m7i.4xlarge");
    }

    private void assertSqlServer(String id, String timezone, String cores, String volume) {
        DBInstance instance = instance(id);
        assertEquals(List.of("Latin1_General_BIN2", timezone, cores, List.of(volume)),
                List.of(instance.characterSetName(), instance.timezone(),
                        instance.processorFeatures().getFirst().value(), instance.additionalStorageVolumes().stream()
                                .map(AdditionalStorageVolumeOutput::volumeName).toList()));
    }

    @Test
    void anUpdateThatDropsPublicAccessLeavesIt() {
        String id = output(stack.create(withSettings(", \"PubliclyAccessible\": false", false)), "DbId");
        assertFalse(instance(id).publiclyAccessible());

        stack.update(withSettings(", \"PubliclyAccessible\": true", false), "UPDATE_COMPLETE");
        assertTrue(instance(id).publiclyAccessible());

        stack.update(withSettings("", false), "UPDATE_COMPLETE");
        assertTrue(instance(id).publiclyAccessible());
    }

    @Test
    void anUpdateChangesTheGroupsAndDeletionProtectionOnlyWhenItsTemplateDoes() {
        String settings = ", \"BackupRetentionPeriod\": %d, \"DeletionProtection\": %s"
                + ", \"VPCSecurityGroups\": [{\"Fn::GetAtt\": [\"%s\", \"GroupId\"]}]";
        Stack created = stack.create(withSettings(settings.formatted(2, false, "First"), false));
        String id = output(created, "DbId");
        List<String> outside = List.of(output(created, "SecondId"));
        rds().modifyDBInstance(request -> request.dbInstanceIdentifier(id).deletionProtection(true)
                .vpcSecurityGroupIds(outside).applyImmediately(true));

        stack.update(withSettings(settings.formatted(3, false, "First"), false), "UPDATE_COMPLETE");
        assertProtectionAndGroups(id, 3, true, outside);
        stack.update(withSettings(settings.formatted(4, false, "First"), true), "UPDATE_ROLLBACK_COMPLETE");
        assertProtectionAndGroups(id, 3, true, outside);

        // Changed to something else and back, both follow the template again.
        stack.update(withSettings(settings.formatted(3, true, "Second"), false), "UPDATE_COMPLETE");
        stack.update(withSettings(settings.formatted(3, false, "First"), false), "UPDATE_COMPLETE");
        assertProtectionAndGroups(id, 3, false, List.of(output(created, "FirstId")));
    }

    private void assertProtectionAndGroups(String id, int retention, boolean protection, List<String> groups) {
        DBInstance instance = instance(id);
        assertEquals(List.of(retention, protection, groups), List.of(instance.backupRetentionPeriod(),
                instance.deletionProtection(), vpcSecurityGroupIds(rds(), id)));
    }

    @Test
    void anUpdateChangesIamSignInOnlyWhenItsTemplateDoes() {
        String iam = ", \"EnableIAMDatabaseAuthentication\": ";
        String retention = ", \"BackupRetentionPeriod\": ";
        String id = output(stack.create(withSettings(iam + true + retention + 2, false)), "DbId");
        assertTrue(instance(id).iamDatabaseAuthenticationEnabled());

        stack.update(withSettings(retention + 3, false), "UPDATE_COMPLETE");
        assertEquals(3, instance(id).backupRetentionPeriod());
        assertTrue(instance(id).iamDatabaseAuthenticationEnabled());

        stack.update(withSettings(iam + false + retention + 3, false), "UPDATE_COMPLETE");
        assertFalse(instance(id).iamDatabaseAuthenticationEnabled());

        // Turned on outside the stack, it stays, too, and so does a password changed there.
        rds().modifyDBInstance(request -> request.dbInstanceIdentifier(id).enableIAMDatabaseAuthentication(true)
                .masterUserPassword("outside-Pw-1").applyImmediately(true));
        stack.update(withSettings(iam + false + retention + 4, true), "UPDATE_ROLLBACK_COMPLETE");
        assertSignIn(id, 3, "outside-Pw-1");
        stack.update(withSettings(iam + false + retention + 4, false), "UPDATE_COMPLETE");
        assertSignIn(id, 4, "outside-Pw-1");
        stack.update(withSettings(iam + false + retention + 4, false).replace("password123", "changed-Pw-2"),
                "UPDATE_COMPLETE");
        assertSignIn(id, 4, "changed-Pw-2");
    }

    /** The instance has IAM database authentication on, and the retention period and master password given. */
    private void assertSignIn(String id, int retention, String password) {
        assertEquals(retention, instance(id).backupRetentionPeriod());
        assertTrue(instance(id).iamDatabaseAuthenticationEnabled());
        assertEquals(password, rdsService.getDbInstance(id).getMasterPassword());
    }

    @Test
    void anInstanceCopiesWhatItsTemplateNamesAndAReplicaWithoutItsSourceIsPromoted() {
        Stack created = stack.create(copyTemplate("""
                "SourceDBInstanceIdentifier": {"Ref": "Primary"}, "PreferredMaintenanceWindow": "sun:07:00-sun:08:00\""""));
        String primary = output(created, "PrimaryId");
        String replica = output(created, "DbId");
        assertEquals(primary, instance(replica).readReplicaSourceDBInstanceIdentifier());
        assertEquals("sun:07:00-sun:08:00", instance(replica).preferredMaintenanceWindow());
        assertCopied(replica);

        Stack promoted = stack.update(copyTemplate("\"BackupRetentionPeriod\": 2"), "UPDATE_COMPLETE");
        assertEquals(replica, output(promoted, "DbId"));
        assertNull(instance(replica).readReplicaSourceDBInstanceIdentifier());
        assertEquals(2, instance(replica).backupRetentionPeriod());

        String snapshot = stack.name() + "-snapshot";
        rds().createDBSnapshot(request -> request.dbSnapshotIdentifier(snapshot).dbInstanceIdentifier(primary));
        String fromSnapshot = "\"DBSnapshotIdentifier\": \"" + snapshot + "\", \"BackupRetentionPeriod\": 4";
        // RDS refuses the storage type once the snapshot is restored, and the restored instance goes with it.
        stack.update(copyTemplate(fromSnapshot + ", \"StorageType\": \"standard\""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(replica), stackInstanceIds());

        String restored = output(stack.update(copyTemplate(fromSnapshot), "UPDATE_COMPLETE"), "DbId");
        assertEquals(List.of(restored), stackInstanceIds());
        assertNotEquals(replica, restored);
        assertEquals(4, instance(restored).backupRetentionPeriod());
        assertCopied(restored);

        String recovered = output(stack.update(copyTemplate("""
                "SourceDBInstanceIdentifier": {"Ref": "Primary"}, "UseLatestRestorableTime": true"""),
                "UPDATE_COMPLETE"), "DbId");
        assertEquals(List.of(recovered), stackInstanceIds());
        assertNotEquals(restored, recovered);
        assertNull(instance(recovered).readReplicaSourceDBInstanceIdentifier());
        assertCopied(recovered);
        rds().deleteDBSnapshot(request -> request.dbSnapshotIdentifier(snapshot));
    }

    @Test
    void aReplicaOfAMultiAzClusterIsLinkedToItUntilItsTemplateDropsTheCluster() {
        String template = """
                {"Resources": {
                  "Pool": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "postgres", "AllocatedStorage": 100,
                    "DBClusterInstanceClass": "db.m5d.large", "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123"}},
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {%s"DBInstanceClass": "db.m5d.xlarge"}}},
                 "Outputs": {"PoolId": {"Value": {"Ref": "Pool"}}, "DbId": {"Value": {"Ref": "Db"}}}}""";
        Stack created = stack.create(template.formatted("\"SourceDBClusterIdentifier\": {\"Ref\": \"Pool\"}, "));
        String pool = output(created, "PoolId");
        String replica = output(created, "DbId");
        assertEquals(pool, instance(replica).readReplicaSourceDBClusterIdentifier());
        assertEquals("dbadmin", instance(replica).masterUsername());
        assertEquals("db.m5d.xlarge", instance(replica).dbInstanceClass());
        assertEquals(List.of(replica), rds().describeDBClusters(request -> request.dbClusterIdentifier(pool))
                .dbClusters().getFirst().readReplicaIdentifiers());

        assertEquals(replica, output(stack.update(template.formatted(""), "UPDATE_COMPLETE"), "DbId"));
        assertNull(instance(replica).readReplicaSourceDBClusterIdentifier());
        assertEquals(List.of(), rds().describeDBClusters(request -> request.dbClusterIdentifier(pool))
                .dbClusters().getFirst().readReplicaIdentifiers());
    }

    @Test
    void theAutomatedBackupsAreReplicatedWhereTheTemplateSaysAndARollbackPutsThatBack() {
        String west = ", \"BackupRetentionPeriod\": 3, \"AutomaticBackupReplicationRegion\": \"us-west-2\"";
        String id = output(stack.create(withSettings(west, false)), "DbId");
        String resourceId = instance(id).dbiResourceId();
        assertEquals("replicating 3", replicatedBackup(resourceId, Region.US_WEST_2));
        assertEquals(1, instance(id).dbInstanceAutomatedBackupsReplications().size());

        String ireland = west.replace("us-west-2", "eu-west-1") + ", \"AutomaticBackupReplicationRetentionPeriod\": 9";
        stack.update(withSettings(ireland, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("replicating 3", replicatedBackup(resourceId, Region.US_WEST_2));
        assertEquals("retained 9", replicatedBackup(resourceId, Region.EU_WEST_1));

        stack.update(withSettings(ireland, false), "UPDATE_COMPLETE");
        assertEquals("retained 3", replicatedBackup(resourceId, Region.US_WEST_2));
        assertEquals("replicating 9", replicatedBackup(resourceId, Region.EU_WEST_1));

        // The Region of the instance itself is refused before anything changes.
        stack.update(withSettings(west.replace("us-west-2", "us-east-1").replace(": 3", ": 4"), false),
                "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(failedResourceReason(stack.name()).contains("must be in a Region other than us-east-1"));
        assertEquals(3, instance(id).backupRetentionPeriod());
        assertEquals("replicating 9", replicatedBackup(resourceId, Region.EU_WEST_1));

        stack.update(withSettings("", false), "UPDATE_COMPLETE");
        assertEquals("retained 9", replicatedBackup(resourceId, Region.EU_WEST_1));
        assertEquals(List.of(), instance(id).dbInstanceAutomatedBackupsReplications());
        for (Region region : List.of(Region.US_WEST_2, Region.EU_WEST_1)) {
            try (RdsClient rds = AwsTestClients.create(RdsClient.builder(), "test", region)) {
                rds.deleteDBInstanceAutomatedBackup(request -> request.dbiResourceId(resourceId));
            }
        }
    }

    /**
     * CloudFormation has the values of the previous deployment. Floci reads them again, so what the instance has stands
     * in for one that is gone, in the update and in its rollback.
     */
    @Test
    void aFailedUpdatePutsBackWhatTheInstanceHadWhenAValueOfThePreviousTemplateIsGone() {
        try (SsmClient ssm = stack.client(SsmClient.builder())) {
            Map<String, String> values = Map.of("retention", "7", "window", "03:00-04:00", "yes", "true",
                    "log", "postgresql", "replica", "us-west-2");
            values.forEach((name, value) -> ssm.putParameter(request ->
                    request.name(parameter(name)).value(value).type(ParameterType.STRING)));
            String before = """
                    , "BackupRetentionPeriod": "%s", "PreferredBackupWindow": "%s", "DeletionProtection": "%s",
                    "PubliclyAccessible": "%3$s", "EnableIAMDatabaseAuthentication": "%3$s",
                    "EnableCloudwatchLogsExports": ["%s"], "AutomaticBackupReplicationRegion": "%s\""""
                    .formatted(reference("retention"), reference("window"), reference("yes"), reference("log"),
                            reference("replica"));
            String id = output(stack.create(withSettings(before, false)), "DbId");
            String resourceId = instance(id).dbiResourceId();
            ssm.deleteParameters(request -> request.names(values.keySet().stream().map(this::parameter).toList()));
            forgetParameterValues();
            String after = """
                    , "BackupRetentionPeriod": 9, "PreferredBackupWindow": "07:00-08:00", "DeletionProtection": false,
                    "PubliclyAccessible": false, "EnableIAMDatabaseAuthentication": false,
                    "EnableCloudwatchLogsExports": ["upgrade"], "AutomaticBackupReplicationRegion": "eu-west-1\"""";

            stack.update(withSettings(after, true), "UPDATE_ROLLBACK_COMPLETE");

            // The later resource failed the update, not the instance.
            assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
            assertHeld(id, 7, "03:00-04:00", true, "postgresql");
            assertEquals("replicating 7", replicatedBackup(resourceId, Region.US_WEST_2));

            assertEquals(id, output(stack.update(withSettings(after, false), "UPDATE_COMPLETE"), "DbId"));
            assertHeld(id, 9, "07:00-08:00", false, "upgrade");
            assertEquals("retained 7", replicatedBackup(resourceId, Region.US_WEST_2));
            assertEquals("replicating 9", replicatedBackup(resourceId, Region.EU_WEST_1));

            stack.update(withSettings("", false), "UPDATE_COMPLETE");
            for (Region region : List.of(Region.US_WEST_2, Region.EU_WEST_1)) {
                try (RdsClient rds = AwsTestClients.create(RdsClient.builder(), "test", region)) {
                    rds.deleteDBInstanceAutomatedBackup(request -> request.dbiResourceId(resourceId));
                }
            }
        }
    }

    /** ModifyDBInstance has changed the instance by the time that the rollback's values are read. */
    @Test
    void aFailedUpdatePutsBackASettingWhosePreviousValueOnlyTheRollbackReads() {
        try (SsmClient ssm = stack.client(SsmClient.builder())) {
            ssm.putParameter(request -> request.name(parameter("yes")).value("true").type(ParameterType.STRING));
            String settings = ", \"PubliclyAccessible\": \"%1$s\", \"PromotionTier\": %2$d";
            String id = output(stack.create(withSettings(settings.formatted(reference("yes"), 1), false)), "DbId");
            ssm.deleteParameter(request -> request.name(parameter("yes")));
            forgetParameterValues();

            stack.update(withSettings(settings.formatted("false", 2), true), "UPDATE_ROLLBACK_COMPLETE");

            // DescribeDBInstances has the promotion tier of a cluster's member alone.
            assertEquals(List.of(true, 1), List.of(instance(id).publiclyAccessible(),
                    rdsService.getDbInstance(id).getPromotionTier()));
            assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
        }
    }

    private void assertHeld(String id, int retention, String window, boolean on, String log) {
        DBInstance instance = instance(id);
        assertEquals(List.of(retention, window, on, on, on, List.of(log)),
                List.of(instance.backupRetentionPeriod(), instance.preferredBackupWindow(),
                        instance.deletionProtection(), instance.publiclyAccessible(),
                        instance.iamDatabaseAuthenticationEnabled(), instance.enabledCloudwatchLogsExports()));
    }

    /** Another zone replaces the instance, and this update cannot tell what the previous one was. */
    @Test
    void anUpdateThatCannotTellWhetherItReplacesTheInstanceChangesNothing() {
        try (SsmClient ssm = stack.client(SsmClient.builder())) {
            ssm.putParameter(request -> request.name(parameter("zone")).value("us-east-1a").type(ParameterType.STRING));
            String zone = ", \"BackupRetentionPeriod\": 3, \"AvailabilityZone\": ";
            String id = output(stack.create(withSettings(zone + "\"" + reference("zone") + "\"", false)), "DbId");
            ssm.deleteParameter(request -> request.name(parameter("zone")));
            forgetParameterValues();

            stack.update(withSettings(zone.replace("3", "5") + "\"us-east-1b\"", false), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(List.of(id), stackInstanceIds());
            assertEquals("us-east-1a", instance(id).availabilityZone());
            assertEquals(3, instance(id).backupRetentionPeriod());
        }
    }

    /** The stack has the zone of its last deployment, so this update knows that it replaces the instance. */
    @Test
    void anUpdateReplacesTheInstanceWhenTheParameterOfItsPreviousZoneIsGone() {
        try (SsmClient ssm = stack.client(SsmClient.builder())) {
            ssm.putParameter(request -> request.name(parameter("zone")).value("us-east-1a").type(ParameterType.STRING));
            String zone = ", \"AvailabilityZone\": ";
            String id = output(stack.create(withSettings(zone + "\"" + reference("zone") + "\"", false)), "DbId");
            ssm.deleteParameter(request -> request.name(parameter("zone")));

            stack.update(withSettings(zone + "\"us-east-1b\"", true), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
            assertEquals(List.of(id), stackInstanceIds());

            String replacement = output(stack.update(withSettings(zone + "\"us-east-1b\"", false), "UPDATE_COMPLETE"),
                    "DbId");
            assertEquals(List.of(replacement), stackInstanceIds());
            assertNotEquals(id, replacement);
            assertEquals("us-east-1b", instance(replacement).availabilityZone());
        }
    }

    @Test
    void anUpdateThatDropsASourceItCanNoLongerReadKeepsTheInstance() {
        try (SsmClient ssm = stack.client(SsmClient.builder())) {
            String primary = output(stack.create(copyTemplate(
                    "\"SourceDBInstanceIdentifier\": {\"Ref\": \"Primary\"}")), "PrimaryId");
            String snapshot = stack.name() + "-gone";
            rds().createDBSnapshot(request -> request.dbSnapshotIdentifier(snapshot).dbInstanceIdentifier(primary));
            ssm.putParameter(request -> request.name(parameter("source")).value(snapshot).type(ParameterType.STRING));
            String restored = output(stack.update(copyTemplate("\"BackupRetentionPeriod\": 4, "
                    + "\"DBSnapshotIdentifier\": \"" + reference("source") + "\""), "UPDATE_COMPLETE"), "DbId");
            ssm.deleteParameter(request -> request.name(parameter("source")));
            forgetParameterValues();
            rds().deleteDBSnapshot(request -> request.dbSnapshotIdentifier(snapshot));

            stack.update(copyTemplate("\"BackupRetentionPeriod\": 6"), "UPDATE_COMPLETE");

            assertEquals(List.of(restored), stackInstanceIds());
            assertEquals(6, instance(restored).backupRetentionPeriod());
        }
    }

    /** An update that turns Multi-AZ drops the zone and keeps the instance, so going back to the zone keeps it too. */
    @Test
    void rollbackStackKeepsTheInstanceWhoseZoneTheFailedUpdateDropped() {
        String id = output(stack.create(withSettings(
                ", \"BackupRetentionPeriod\": 3, \"AvailabilityZone\": \"us-east-1a\"", false)), "DbId");

        failWithoutRollback(withSettings(", \"BackupRetentionPeriod\": 5, \"MultiAZ\": true", true));
        assertEquals(List.of(5, true), List.of(instance(id).backupRetentionPeriod(), instance(id).multiAZ()));
        rollbackStack();

        assertEquals(List.of(id), stackInstanceIds());
        assertEquals("us-east-1a", instance(id).availabilityZone());
        assertEquals(3, instance(id).backupRetentionPeriod());
    }

    @Test
    void rollbackStackKeepsTheInstanceWhoseSourceTheFailedUpdateDropped() {
        String primary = output(stack.create(copyTemplate(
                "\"SourceDBInstanceIdentifier\": {\"Ref\": \"Primary\"}")), "PrimaryId");
        String snapshot = stack.name() + "-kept";
        rds().createDBSnapshot(request -> request.dbSnapshotIdentifier(snapshot).dbInstanceIdentifier(primary));
        String restored = output(stack.update(copyTemplate("\"BackupRetentionPeriod\": 4, "
                + "\"DBSnapshotIdentifier\": \"" + snapshot + "\""), "UPDATE_COMPLETE"), "DbId");

        failWithoutRollback(copyTemplate("\"BackupRetentionPeriod\": 6").replace("}, \"Outputs\"",
                failingResourceAfter("Db") + "}, \"Outputs\""));
        assertEquals(6, instance(restored).backupRetentionPeriod());
        rollbackStack();

        assertEquals(List.of(restored), stackInstanceIds());
        assertEquals(4, instance(restored).backupRetentionPeriod());
        rds().deleteDBSnapshot(request -> request.dbSnapshotIdentifier(snapshot));
    }

    private void failWithoutRollback(String template) {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        cloudFormation.updateStack(request -> request.stackName(stack.name()).disableRollback(true)
                .templateBody(template));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_FAILED");
        assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
    }

    private void rollbackStack() {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        cloudFormation.rollbackStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
    }

    /** As on a stack stored before the values were kept, where what the instance has stands in for one that is gone. */
    private void forgetParameterValues() {
        cloudFormationService.describeStacks(stack.name(), "us-east-1").getFirst().replaceSsmReferenceValues(Map.of());
    }

    private String parameter(String name) {
        return "/" + stack.name() + "/" + name;
    }

    private String reference(String parameter) {
        return "{{resolve:ssm:" + parameter(parameter) + "}}";
    }

    private static String replicatedBackup(String resourceId, Region region) {
        try (RdsClient rds = AwsTestClients.create(RdsClient.builder(), "test", region)) {
            DBInstanceAutomatedBackup backup = rds.describeDBInstanceAutomatedBackups(request ->
                    request.dbiResourceId(resourceId)).dbInstanceAutomatedBackups().getFirst();
            return backup.status() + " " + backup.backupRetentionPeriod();
        }
    }

    @Test
    void theNetworkTypeFollowsTheTemplateWhereTheSubnetsHaveIpv6() {
        String id = output(stack.create(dualStackTemplate("DUAL", false)), "DbId");
        assertEquals("DUAL", instance(id).networkType());

        stack.update(dualStackTemplate("IPV4", true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("DUAL", instance(id).networkType());

        assertEquals(id, output(stack.update(dualStackTemplate("IPV4", false), "UPDATE_COMPLETE"), "DbId"));
        assertEquals("IPV4", instance(id).networkType());
    }

    @Test
    void aDualNetworkTypeIsRefusedInSubnetsWithoutIpv6() {
        String id = output(stack.create(template(null, false, false)), "DbId");

        stack.update(withSettings(", \"NetworkType\": \"DUAL\"", false), "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(failedResourceReason(stack.name()).contains("does not support the DUAL network type"));
        assertEquals("IPV4", instance(id).networkType());
    }

    /** A DB instance of {@code networkType} in a VPC whose two subnets have IPv6. */
    private static String dualStackTemplate(String networkType, boolean laterFails) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.44.0.0/16"}},
                  "Ipv6": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "AmazonProvidedIpv6CidrBlock": true}},
                  %s, %s,
                  "Group": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {"DBSubnetGroupDescription": "dual",
                    "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "DBSubnetGroupName": {"Ref": "Group"},
                    "NetworkType": "%s"}}%s
                }, "Outputs": {"DbId": {"Value": {"Ref": "Db"}}}}
                """.formatted(ipv6Subnet("SubnetA", "us-east-1a", 0), ipv6Subnet("SubnetB", "us-east-1b", 1), networkType,
                laterFails ? CfnStackWaits.failingResourceAfter("Db") : "");
    }

    private static String ipv6Subnet(String logicalId, String zone, int index) {
        return """
                "%s": {"Type": "AWS::EC2::Subnet", "DependsOn": "Ipv6", "Properties": {"VpcId": {"Ref": "Vpc"},
                  "AvailabilityZone": "%s", "CidrBlock": "10.44.%d.0/24", "Ipv6CidrBlock": {"Fn::Select": [%d, {"Fn::Cidr": [
                    {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}, 4, "64"]}]}}}"""
                .formatted(logicalId, zone, index, index);
    }

    private void assertCopied(String id) {
        DBInstance instance = instance(id);
        assertEquals(List.of("postgres", "dbadmin", "app", 30, "db.t3.small"),
                List.of(instance.engine(), instance.masterUsername(), instance.dbName(), instance.allocatedStorage(),
                        instance.dbInstanceClass()));
    }

    /** A primary instance and {@code Db}, which has {@code properties} alone. */
    private static String copyTemplate(String properties) {
        return """
                {"Resources": {
                  "Primary": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.small", "AllocatedStorage": 30, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "DBName": "app", "BackupRetentionPeriod": 3}},
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {%s}}
                }, "Outputs": {"DbId": {"Value": {"Ref": "Db"}}, "PrimaryId": {"Value": {"Ref": "Primary"}}}}
                """.formatted(properties);
    }

    private void assertSettings(String id, int retention, boolean multiAz, int storageLimit, List<String> logs,
                                int monitoring, int insightsRetention) {
        DBInstance instance = instance(id);
        assertEquals(Arrays.asList(retention, multiAz, storageLimit, logs, monitoring, insightsRetention),
                Arrays.asList(instance.backupRetentionPeriod(), instance.multiAZ(), instance.maxAllocatedStorage(),
                        instance.enabledCloudwatchLogsExports(), instance.monitoringInterval(),
                        instance.performanceInsightsRetentionPeriod()));
    }

    private static String withSettings(String settings, boolean laterFails) {
        return template(null, false, laterFails).replace("\"AllocatedStorage\": 20", "\"AllocatedStorage\": 100")
                .replace("\"MasterUserPassword\": \"password123\"", "\"MasterUserPassword\": \"password123\"" + settings);
    }

    private void assertSize(String id, String instanceClass, int storage, String version) {
        DBInstance instance = instance(id);
        assertEquals(List.of(instanceClass, storage, version),
                List.of(instance.dbInstanceClass(), instance.allocatedStorage(), instance.engineVersion()));
    }

    private static String sized(String instanceClass, int storage, String version, boolean laterFails) {
        return template(null, false, laterFails)
                .replace("\"db.t3.micro\", \"AllocatedStorage\": 20", """
                        "%s", "AllocatedStorage": %d, "EngineVersion": "%s\"""".formatted(instanceClass, storage, version));
    }

    @ParameterizedTest
    @CsvSource({"Second, first, UPDATE_ROLLBACK_COMPLETE", "First, replaced, UPDATE_ROLLBACK_COMPLETE"})
    void aMembersGroupsChangedOnlyThroughAParameterOrAReplacedGroupFailTheUpdate(String group, String firstDescription,
                                                                               String status) {
        String id = output(stack.create(memberTemplate("First", "first")), "MemberId");
        List<String> groups = vpcSecurityGroupIds(rds(), id);

        // Replacement cleanup restores the original security group before the failed member update rolls back.
        stack.update(memberTemplate(group, firstDescription), status);
        String reason = failedResourceReason(stack.name());
        assertTrue(reason.contains("Modify vpc security group for the DB Cluster"), reason);
        assertEquals(groups, vpcSecurityGroupIds(rds(), id));
    }

    /**
     * The {@link #securityGroups}, First with {@code firstDescription}, which replaces it when it
     * changes, and an Aurora cluster with a member on the group the parameter {@code Group} names, {@code group}
     * by default. The member's own properties never change.
     */
    private static String memberTemplate(String group, String firstDescription) {
        return """
                {"Parameters": {"Group": {"Type": "String", "Default": "%s"}},
                 "Conditions": {"OnSecond": {"Fn::Equals": [{"Ref": "Group"}, "Second"]}},
                 "Resources": {%s, %s},
                 "Outputs": {"MemberId": {"Value": {"Ref": "Member"}}}}
                """.formatted(group, securityGroups(firstDescription), auroraClusterWithMember("""
                "VPCSecurityGroups": [{"Fn::If": ["OnSecond",
                  {"Fn::GetAtt": ["Second", "GroupId"]}, {"Fn::GetAtt": ["First", "GroupId"]}]}]"""));
    }

    /** Two security groups of the default VPC: First, described as {@code firstDescription}, and Second. */
    private static String securityGroups(String firstDescription) {
        return """
                "First": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"GroupDescription": "%s"}},
                "Second": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"GroupDescription": "second"}}"""
                .formatted(firstDescription);
    }

    /**
     * The {@link #securityGroups}, a third, Outside, of another VPC, and a DB instance on
     * {@code group}, or on none when it is null; with {@code StorageEncrypted: true} when {@code encrypted}, and with a resource that fails
     * after the instance when {@code laterFails}.
     */
    private static String template(String group, boolean encrypted, boolean laterFails) {
        String groups = group == null ? "" : """
                , "VPCSecurityGroups": [{"Fn::GetAtt": ["%s", "GroupId"]}]""".formatted(group);
        return """
                {"Resources": {%s,
                  "Elsewhere": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.43.0.0/16"}},
                  "Outside": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"GroupDescription": "outside",
                    "VpcId": {"Ref": "Elsewhere"}}},
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123"%s%s}}%s
                }, "Outputs": {
                  "DbId": {"Value": {"Ref": "Db"}},
                  "FirstId": {"Value": {"Fn::GetAtt": ["First", "GroupId"]}},
                  "SecondId": {"Value": {"Fn::GetAtt": ["Second", "GroupId"]}}
                }}
                """.formatted(securityGroups("first"), groups, encrypted ? ", \"StorageEncrypted\": true" : "",
                laterFails ? CfnStackWaits.failingResourceAfter("Db") : "");
    }

    /**
     * A DB instance named {@code name}, with {@code policy} as its {@code UpdateReplacePolicy} unless that is null,
     * and a resource that fails after it when {@code laterFails}.
     */
    private static String renamedInstanceTemplate(String name, String policy, boolean laterFails) {
        return """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance"%s, "Properties": {"DBInstanceIdentifier": "%s",
                    "Engine": "postgres", "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20,
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"}}%s
                }, "Outputs": {"DbId": {"Value": {"Ref": "Db"}}}}
                """.formatted(policy == null ? "" : ", \"UpdateReplacePolicy\": \"" + policy + "\"", name,
                laterFails ? CfnStackWaits.failingResourceAfter("Db") : "");
    }

    /** Those of {@code ids} that RDS still lists, in the order given. */
    private List<String> existing(String... ids) {
        List<String> listed = rds().describeDBInstances().dbInstances().stream()
                .map(DBInstance::dbInstanceIdentifier).toList();
        return Arrays.stream(ids).filter(listed::contains).toList();
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }

    private DBInstance instance(String id) {
        return rds().describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }

    /** The instances this stack's {@code Db} resource has, by the name CloudFormation generates for it. */
    private List<String> stackInstanceIds() {
        return rds().describeDBInstances().dbInstances().stream()
                .map(DBInstance::dbInstanceIdentifier)
                .filter(id -> id.startsWith(stack.name() + "-db-")).toList();
    }
}
