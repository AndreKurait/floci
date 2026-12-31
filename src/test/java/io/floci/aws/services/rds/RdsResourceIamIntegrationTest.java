package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.OlderBuildRecords;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.CreateDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.RdsException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class RdsResourceIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({"pg,us-east-1", "cluster-pg,us-east-1", "subgrp,us-east-1", "db,us-east-1", "cluster,us-east-1",
            "pg,cn-north-1", "cluster-pg,cn-north-1", "subgrp,cn-north-1", "db,cn-north-1", "cluster,cn-north-1",
            "pg,us-gov-west-1", "cluster-pg,us-gov-west-1", "subgrp,us-gov-west-1",
            "db,us-gov-west-1", "cluster,us-gov-west-1"})
    void exactArnGrantsAndStoredTagsControlTheResourceLifecycle(String type, String regionName) {
        Region region = Region.of(regionName);
        String name = "iam-rds-" + UUID.randomUUID().toString().substring(0, 12);
        String arn = "arn:" + AwsRegions.partitionFor(regionName) + ":rds:" + regionName + ":" + ACCOUNT + ":" + type + ":" + name;
        String user = "rds-iam-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        policy(user, """
                [{"Effect":"Allow","Action":["rds:Create*","rds:AddTagsToResource"],"Resource":"%s",
                  "Condition":{"StringEquals":{"aws:RequestTag/Owner":"team-a"}}},
                 {"Effect":"Allow","Action":["rds:Describe*","rds:ListTagsForResource"],"Resource":"%s"},
                 {"Effect":"Allow","Action":["rds:Delete*","rds:Modify*","rds:AddTagsToResource","rds:RemoveTagsFromResource"],
                  "Resource":"%s","Condition":{"StringEquals":{"aws:ResourceTag/Owner":"team-a"}}}]
                """.formatted(arn, arn, arn));
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, region);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), region)) {
            denied(() -> create(limited, type, name + "-other", regionName, "team-a"));
            denied(() -> create(limited, type, name, regionName, "team-b"));
            assertEquals(arn, create(limited, type, name, regionName, "team-a"));
            try {
                assertEquals(List.of(tag("Owner", "team-a")), limited.listTagsForResource(r -> r.resourceName(arn)).tagList());
                modify(limited, type, name, regionName);
                limited.addTagsToResource(r -> r.resourceName(arn).tags(tag("Review", "ok")));
                limited.removeTagsFromResource(r -> r.resourceName(arn).tagKeys("Review"));
                root.addTagsToResource(r -> r.resourceName(arn).tags(tag("Owner", "team-b")));
                denied(() -> modify(limited, type, name, regionName));
                denied(() -> delete(limited, type, name));
                root.addTagsToResource(r -> r.resourceName(arn).tags(tag("Owner", "team-a")));
                delete(limited, type, name);
            } finally {
                try {
                    delete(root, type, name);
                } catch (RdsException expected) {
                    // Deletion above succeeded, or this finally removes the fixture after an assertion failure.
                    if (!expected.awsErrorDetails().errorCode().contains("NotFound")) {
                        throw expected;
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"pg,aws:ResourceTag/", "cluster-pg,aws:ResourceTag/", "subgrp,aws:ResourceTag/",
            "pg,rds:pg-tag/", "cluster-pg,rds:cluster-pg-tag/", "subgrp,rds:subgrp-tag/"})
    void resourceTagGrantsCannotBorrowTagsFromAnotherAccountOrRegion(String type, String prefix) {
        String name = "iam-tags-" + UUID.randomUUID().toString().substring(0, 12);
        String user = "rds-tags-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        policy(user, """
                [{"Effect":"Allow","Action":"rds:ListTagsForResource","Resource":"*",
                  "Condition":{"StringEquals":{"%sOwner":"team-a"}}}]
                """.formatted(prefix));
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            String arn = create(root, type, name, "us-east-1", "team-a");
            try {
                assertEquals(List.of(tag("Owner", "team-a")), limited.listTagsForResource(r -> r.resourceName(arn)).tagList());
                for (String foreign : List.of(arn.replace(ACCOUNT, "111111111111"),
                        arn.replace("us-east-1", "us-west-2"), arn.replace("arn:aws:", "arn:aws-cn:"), arn + "-absent")) {
                    denied(() -> limited.listTagsForResource(r -> r.resourceName(foreign)));
                }
                root.removeTagsFromResource(r -> r.resourceName(arn).tagKeys("Owner"));
                denied(() -> limited.listTagsForResource(r -> r.resourceName(arn)));
            } finally {
                delete(root, type, name);
            }
        }
    }

    /** The user guide's policy to "Limit the set of tag keys and values that can be used to tag a resource". */
    @Test
    void theRequestTagKeyLimitsTheTagsAResourceCanBeGiven() {
        String name = "iam-req-tag-" + UUID.randomUUID().toString().substring(0, 12);
        String user = "rds-req-tag-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        policy(user, """
                [{"Effect":"Allow","Action":["rds:CreateDBParameterGroup","rds:AddTagsToResource"],"Resource":"*",
                  "Condition":{"StringEquals":{"rds:req-tag/Owner":["team-a","team-c"]}}}]
                """);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            denied(() -> create(limited, "pg", name, "us-east-1", "team-b"));
            String arn = create(limited, "pg", name, "us-east-1", "team-a");
            try {
                limited.addTagsToResource(r -> r.resourceName(arn).tags(tag("Owner", "team-c")));
                denied(() -> limited.addTagsToResource(r -> r.resourceName(arn).tags(tag("Owner", "team-b"))));
                denied(() -> limited.addTagsToResource(r -> r.resourceName(arn).tags(tag("Review", "ok"))));
                assertEquals(List.of(tag("Owner", "team-c")),
                        root.listTagsForResource(r -> r.resourceName(arn)).tagList());
            } finally {
                delete(root, "pg", name);
            }
        }
    }

    /**
     * A tag specification of a CreateDBInstance tags the instance's automated backup, the one type the API reference
     * takes there, so its tags do not stand in for the instance's own.
     */
    @Test
    void theTagsOfTheAutomatedBackupAreNotTheInstances() {
        String name = "iam-spec-" + UUID.randomUUID().toString().substring(0, 12);
        String user = "rds-spec-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        for (String key : List.of("rds:req-tag/Owner", "aws:RequestTag/Owner")) {
            policy(user, """
                    [{"Effect":"Allow","Action":["rds:CreateDBInstance","rds:AddTagsToResource"],"Resource":"*",
                      "Condition":{"StringEquals":{"%s":"team-a"}}}]
                    """.formatted(key));
            try (RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                    credentials.secretAccessKey(), Region.US_EAST_1)) {
                denied(() -> limited.createDBInstance(r -> r.dbInstanceIdentifier(name).engine("postgres")
                        .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("admin")
                        .masterUserPassword("Password12345").tagSpecifications(specification ->
                                specification.resourceType("auto-backup").tags(tag("Owner", "team-a")))));
            }
        }
    }

    /** An automated backup is checked with its own tags, while its instance lives and once it is retained. */
    @Test
    void anAutomatedBackupIsCheckedWithItsTags() {
        String name = "iam-backup-" + UUID.randomUUID().toString().substring(0, 12);
        String user = "rds-backup-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        policy(user, """
                [{"Effect":"Allow","Action":["rds:ListTagsForResource","rds:DeleteDBInstanceAutomatedBackup"],
                  "Resource":"*"},
                 {"Effect":"Deny","Action":["rds:ListTagsForResource","rds:DeleteDBInstanceAutomatedBackup"],
                  "Resource":"*","Condition":{"StringEquals":{"aws:ResourceTag/Keep":"yes"}}}]
                """);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            String resourceId = root.createDBInstance(r -> r.dbInstanceIdentifier(name).engine("postgres")
                    .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("admin")
                    .masterUserPassword("Password12345").tagSpecifications(specification ->
                            specification.resourceType("auto-backup").tags(tag("Keep", "yes"))))
                    .dbInstance().dbiResourceId();
            String arn = "arn:aws:rds:us-east-1:" + ACCOUNT + ":auto-backup:ab-" + resourceId.substring("db-".length());
            denied(() -> limited.listTagsForResource(r -> r.resourceName(arn)));
            root.deleteDBInstance(r -> r.dbInstanceIdentifier(name).skipFinalSnapshot(true)
                    .deleteAutomatedBackups(false));
            denied(() -> limited.listTagsForResource(r -> r.resourceName(arn)));
            denied(() -> limited.deleteDBInstanceAutomatedBackup(r -> r.dbiResourceId(resourceId)));
            denied(() -> limited.deleteDBInstanceAutomatedBackup(r -> r.dbInstanceAutomatedBackupsArn(arn)));
            root.removeTagsFromResource(r -> r.resourceName(arn).tagKeys("Keep"));
            assertEquals(List.of(), limited.listTagsForResource(r -> r.resourceName(arn)).tagList());
            limited.deleteDBInstanceAutomatedBackup(r -> r.dbiResourceId(resourceId));
        }
    }

    @ParameterizedTest
    @CsvSource({"cluster,cluster-pg,CreateDBCluster", "db,pg,CreateDBInstance"})
    void aCreateNeedsItsExplicitParameterGroupButTagsOnlyTheNewDatabase(String type, String groupType, String action) {
        String name = "iam-secondary-" + UUID.randomUUID().toString().substring(0, 12);
        String arn = "arn:aws:rds:us-east-1:" + ACCOUNT + ":" + type + ":" + name;
        String user = "rds-secondary-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            String group = name + "-parameters";
            String groupArn = create(root, groupType, group, "us-east-1", "team-a");
            boolean created = false;
            try {
                Runnable create = () -> {
                    if ("cluster".equals(type)) {
                        limited.createDBCluster(r -> r.dbClusterIdentifier(name).engine("aurora-postgresql")
                                .dbClusterParameterGroupName(group).masterUsername("admin")
                                .masterUserPassword("Password12345").tags(tag("Owner", "team-a")));
                    } else {
                        limited.createDBInstance(r -> r.dbInstanceIdentifier(name).engine("postgres")
                                .dbParameterGroupName(group).dbInstanceClass("db.t3.micro").allocatedStorage(20)
                                .masterUsername("admin").masterUserPassword("Password12345").tags(tag("Owner", "team-a")));
                    }
                };
                String statements = """
                        [{"Effect":"Allow","Action":"rds:%s","Resource":[%s]},
                         {"Effect":"Allow","Action":"rds:AddTagsToResource","Resource":"%s",
                          "Condition":{"StringEquals":{"aws:RequestTag/Owner":"team-a"}}}]
                        """;
                policy(user, statements.formatted(action, "\"" + arn + "\"", arn));
                denied(create);
                policy(user, statements.formatted(action, "\"" + arn + "\",\"" + groupArn + "\"", arn));
                create.run();
                created = true;
                assertEquals(List.of(tag("Owner", "team-a")), root.listTagsForResource(r -> r.resourceName(arn)).tagList());
            } finally {
                if (created) {
                    delete(root, type, name);
                }
                delete(root, groupType, group);
            }
        }
    }

    /** The user guide's policy to create an instance, conditioned on what the request asks for, on every resource. */
    @Test
    void aCreateIsCheckedWithTheInstanceItAsksFor() {
        String name = "iam-asked-" + UUID.randomUUID().toString().substring(0, 12);
        String user = "rds-asked-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        policy(user, """
                [{"Effect":"Allow","Action":"rds:CreateDBInstance","Resource":[
                   "arn:aws:rds:*:%1$s:og:default*","arn:aws:rds:*:%1$s:pg:default*",
                   "arn:aws:rds:*:%1$s:subgrp:default"],
                  "Condition":{"StringEquals":{"rds:DatabaseEngine":"postgres","rds:DatabaseClass":"db.t3.micro"},
                   "Bool":{"rds:MultiAz":false}}},
                 {"Effect":"Allow","Action":"rds:CreateDBInstance","Resource":"arn:aws:rds:*:%1$s:db:%2$s",
                  "Condition":{"StringEquals":{"rds:DatabaseEngine":"postgres","rds:DatabaseClass":"db.t3.micro",
                    "rds:DatabaseName":"orders"},
                   "Bool":{"rds:MultiAz":false,"rds:StorageEncrypted":true,"rds:Vpc":true},
                   "NumericLessThanEquals":{"rds:StorageSize":"100"}}},
                 {"Effect":"Deny","Action":"rds:CreateDBInstance","Resource":"*",
                  "Condition":{"NumericNotEquals":{"rds:Piops":"0"}}}]
                """.formatted(ACCOUNT, name));
        CreateDbInstanceRequest allowed = CreateDbInstanceRequest.builder().dbInstanceIdentifier(name)
                .engine("postgres").dbInstanceClass("db.t3.micro").dbName("orders").storageEncrypted(true)
                .allocatedStorage(20).masterUsername("admin").masterUserPassword("Password12345").build();
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.US_EAST_1)) {
            List<Consumer<CreateDbInstanceRequest.Builder>> refused = List.of(r -> r.engine("mysql"),
                    r -> r.dbInstanceClass("db.r5.large"), r -> r.dbName("billing"), r -> r.multiAZ(true),
                    r -> r.storageEncrypted(false), r -> r.storageEncrypted(null), r -> r.allocatedStorage(200),
                    r -> r.storageType("io1").iops(1000));
            for (Consumer<CreateDbInstanceRequest.Builder> change : refused) {
                denied(() -> limited.createDBInstance(allowed.toBuilder().applyMutation(change).build()));
            }
            limited.createDBInstance(allowed);
            delete(root, "db", name);
        }
    }

    /** An engine is read in any letter case and compared as the one AWS lists, and one that is not given is refused. */
    @ParameterizedTest
    @CsvSource({"mysql, MySQL, postgres", "docdb, DocDB, postgres", "neptune, NEPTUNE, postgres"})
    void anEngineIsComparedAsAwsListsIt(String engine, String spelled, String other) {
        String name = "iam-engine-" + UUID.randomUUID().toString().substring(0, 12);
        String user = "rds-engine-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        String statements = """
                [{"Effect":"Allow","Action":["rds:CreateDBInstance","rds:CreateDBCluster"],"Resource":"*"},
                 {"Effect":"Deny","Action":["rds:CreateDBInstance","rds:CreateDBCluster"],"Resource":"*",
                  "Condition":{"StringEquals":{"rds:DatabaseEngine":"%s"}}}]
                """;
        CreateDbInstanceRequest instance = CreateDbInstanceRequest.builder().dbInstanceIdentifier(name)
                .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("admin")
                .masterUserPassword("Password12345").build();
        try (RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1)) {
            policy(user, statements.formatted(engine));
            for (String given : List.of(engine, spelled)) {
                denied(() -> limited.createDBInstance(instance.toBuilder().engine(given).build()));
                denied(() -> limited.createDBCluster(r -> r.dbClusterIdentifier(name).engine(given)));
            }
            policy(user, statements.formatted(other));
            assertEquals("MissingParameter", assertThrows(RdsException.class,
                    () -> limited.createDBInstance(instance)).awsErrorDetails().errorCode());
            assertEquals("MissingParameter", assertThrows(RdsException.class,
                    () -> limited.createDBCluster(r -> r.dbClusterIdentifier(name))).awsErrorDetails().errorCode());
            if (!"mysql".equals(engine)) {
                limited.createDBCluster(r -> r.dbClusterIdentifier(name).engine(spelled)
                        .masterUsername("neptune".equals(engine) ? null : "admin")
                        .masterUserPassword("neptune".equals(engine) ? null : "Password12345"));
                deleteAfterwards(client -> delete(client, "cluster", name));
                // What is made in the cluster has its engine, so another is refused and not made as that one.
                for (String refused : Arrays.asList(null, "mysql")) {
                    assertEquals(refused == null ? "MissingParameter" : "InvalidParameterValue",
                            assertThrows(RdsException.class, () -> limited.createDBInstance(r -> r
                                    .dbInstanceIdentifier(name).dbClusterIdentifier(name).engine(refused)
                                    .dbInstanceClass("db.r5.large"))).awsErrorDetails().errorCode());
                }
            }
        }
    }

    /** An operation naming an instance is checked with the one stored, and with what a change asks for it to be. */
    @Test
    void aStoredInstanceGivesTheKeysARequestDoesNot() {
        String name = "iam-stored-" + UUID.randomUUID().toString().substring(0, 12);
        String user = "rds-stored-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        String statements = """
                [{"Effect":"Allow","Action":["rds:AddTagsToResource","rds:ModifyDBInstance"],"Resource":"*",
                  "Condition":{"StringEquals":{"rds:DatabaseEngine":"%s","rds:DatabaseClass":"%s"},
                   "NumericEquals":{"rds:Piops":"0"},"Bool":{"rds:MultiAz":false,"rds:Vpc":true}}}]
                """;
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.US_EAST_1)) {
            String arn = root.createDBInstance(r -> r.dbInstanceIdentifier(name).engine("postgres")
                    .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("admin")
                    .masterUserPassword("Password12345")).dbInstance().dbInstanceArn();
            try {
                policy(user, statements.formatted("neptune", "db.t3.micro"));
                denied(() -> limited.addTagsToResource(r -> r.resourceName(arn).tags(tag("Owner", "a"))));
                policy(user, statements.formatted("postgres", "db.t3.micro"));
                limited.addTagsToResource(r -> r.resourceName(arn).tags(tag("Owner", "a")));
                limited.modifyDBInstance(r -> r.dbInstanceIdentifier(name).backupRetentionPeriod(2));
                denied(() -> limited.modifyDBInstance(r -> r.dbInstanceIdentifier(name)
                        .dbInstanceClass("db.r5.large")));
                // The engine a modify gives is one to convert to, so naming another does not change the one stored.
                policy(user, statements.formatted("mysql", "db.t3.micro"));
                denied(() -> limited.modifyDBInstance(r -> r.dbInstanceIdentifier(name).engine("mysql")
                        .backupRetentionPeriod(3)));
                policy(user, statements.formatted("postgres", "db.t3.small"));
                denied(() -> limited.modifyDBInstance(r -> r.dbInstanceIdentifier(name).backupRetentionPeriod(3)));
                limited.modifyDBInstance(r -> r.dbInstanceIdentifier(name).dbInstanceClass("db.t3.small")
                        .applyImmediately(true));
            } finally {
                delete(root, "db", name);
            }
        }
    }

    /** An instance DocumentDB or Neptune holds is checked with its class, its engine and its cluster's encryption. */
    @ParameterizedTest
    @ValueSource(strings = {"docdb", "neptune"})
    void aStoredInstanceOfAnotherServiceGivesItsKeys(String engine) {
        String name = "iam-held-" + UUID.randomUUID().toString().substring(0, 12);
        String cluster = name + "-cluster";
        String user = "rds-held-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        String statements = """
                [{"Effect":"Allow","Action":["rds:AddTagsToResource","rds:ModifyDBInstance"],"Resource":"*"},
                 {"Effect":"Deny","Action":["rds:AddTagsToResource","rds:ModifyDBInstance"],"Resource":"*",
                  "Condition":{"StringEquals":{"rds:DatabaseEngine":"%s","rds:DatabaseClass":"%s"},
                   "Bool":{"rds:StorageEncrypted":%s}}}]
                """;
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.US_EAST_1)) {
            root.createDBCluster(r -> r.dbClusterIdentifier(cluster).engine(engine).storageEncrypted(true)
                    .masterUsername("neptune".equals(engine) ? null : "admin")
                    .masterUserPassword("neptune".equals(engine) ? null : "Password12345"));
            deleteAfterwards(client -> delete(client, "cluster", cluster));
            String arn = root.createDBInstance(r -> r.dbInstanceIdentifier(name).engine(engine)
                    .dbInstanceClass("db.r5.large").dbClusterIdentifier(cluster)).dbInstance().dbInstanceArn();
            deleteAfterwards(client -> delete(client, "db", name));
            policy(user, statements.formatted(engine, "db.r5.large", true));
            denied(() -> limited.addTagsToResource(r -> r.resourceName(arn).tags(tag("Owner", "a"))));
            denied(() -> limited.modifyDBInstance(r -> r.dbInstanceIdentifier(name).promotionTier(2)));
            for (String other : List.of(statements.formatted("postgres", "db.r5.large", true),
                    statements.formatted(engine, "db.t3.medium", true),
                    statements.formatted(engine, "db.r5.large", false))) {
                policy(user, other);
                limited.addTagsToResource(r -> r.resourceName(arn).tags(tag("Owner", "a")));
            }
        }
    }

    /**
     * A restore or a read replica leaving a member out is checked with what it takes from what it restores or
     * replicates, as botocore documents the member's default: a snapshot's class and engine, and no Provisioned IOPS
     * for a snapshot without them, and the class of a replica's source instance. A member the request gives is the
     * one checked.
     */
    @Test
    void aRestoreOrAReplicaIsCheckedWithWhatItTakesFromItsSource() {
        String name = "iam-source-" + UUID.randomUUID().toString().substring(0, 12);
        String user = "rds-source-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        String statements = """
                [{"Effect":"Allow","Action":["rds:RestoreDBInstanceFromDBSnapshot","rds:CreateDBInstanceReadReplica"],
                  "NotResource":"arn:aws:rds:*:%1$s:db:*"},
                 {"Effect":"Allow","Action":"rds:RestoreDBInstanceFromDBSnapshot","Resource":"arn:aws:rds:*:%1$s:db:*",
                  "Condition":{"StringEquals":{"rds:DatabaseClass":"%2$s","rds:DatabaseEngine":"%3$s"},
                   "NumericEquals":{"rds:Piops":"0"}}},
                 {"Effect":"Allow","Action":"rds:CreateDBInstanceReadReplica","Resource":"arn:aws:rds:*:%1$s:db:*",
                  "Condition":{"StringEquals":{"rds:DatabaseClass":"%2$s"}}}]
                """;
        String snapshot = name + "-snap";
        String restored = name + "-restored";
        String replica = name + "-replica";
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.US_EAST_1)) {
            root.createDBInstance(r -> r.dbInstanceIdentifier(name).engine("postgres").dbInstanceClass("db.t3.micro")
                    .allocatedStorage(20).backupRetentionPeriod(1).masterUsername("admin")
                    .masterUserPassword("Password12345"));
            try {
                root.createDBSnapshot(r -> r.dbInstanceIdentifier(name).dbSnapshotIdentifier(snapshot));
                policy(user, statements.formatted(ACCOUNT, "db.t3.small", "mysql"));
                denied(() -> limited.restoreDBInstanceFromDBSnapshot(r -> r.dbInstanceIdentifier(restored)
                        .dbSnapshotIdentifier(snapshot)));
                denied(() -> limited.createDBInstanceReadReplica(r -> r.dbInstanceIdentifier(replica)
                        .sourceDBInstanceIdentifier(name)));
                policy(user, statements.formatted(ACCOUNT, "db.t3.micro", "postgres"));
                denied(() -> limited.restoreDBInstanceFromDBSnapshot(r -> r.dbInstanceIdentifier(restored)
                        .dbSnapshotIdentifier(snapshot).engine("mysql")));
                denied(() -> limited.restoreDBInstanceFromDBSnapshot(r -> r.dbInstanceIdentifier(restored)
                        .dbSnapshotIdentifier(snapshot).dbInstanceClass("db.r5.large")));
                denied(() -> limited.createDBInstanceReadReplica(r -> r.dbInstanceIdentifier(replica)
                        .sourceDBInstanceIdentifier(name).dbInstanceClass("db.r5.large")));
                limited.restoreDBInstanceFromDBSnapshot(r -> r.dbInstanceIdentifier(restored)
                        .dbSnapshotIdentifier(snapshot));
                limited.createDBInstanceReadReplica(r -> r.dbInstanceIdentifier(replica)
                        .sourceDBInstanceIdentifier(name));
            } finally {
                for (String instance : List.of(replica, restored)) {
                    try {
                        delete(root, "db", instance);
                    } catch (RdsException notMade) {
                        // A check the test expects to pass refused it, which the assertion above reports.
                    }
                }
                try {
                    root.deleteDBSnapshot(r -> r.dbSnapshotIdentifier(snapshot));
                } catch (RdsException notTaken) {
                    // The snapshot was not taken, which the step taking it reports.
                } finally {
                    delete(root, "db", name);
                }
            }
        }
    }

    @Test
    void taggedClusterEndpointHonorsExplicitDeny() {
        String name = "iam-endpoint-" + UUID.randomUUID().toString().substring(0, 8);
        String user = "endpoint-reader-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        policy(user, """
                [{"Effect":"Allow","Action":"rds:ListTagsForResource","Resource":"*"},
                 {"Effect":"Deny","Action":"rds:ListTagsForResource","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/Owner":"team-a"}}}]
                """);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.US_EAST_1)) {
            create(root, "cluster", name, "us-east-1", "team-a");
            try {
                String arn = root.createDBClusterEndpoint(r -> r.dbClusterIdentifier(name)
                        .dbClusterEndpointIdentifier(name + "-reader").endpointType("READER")
                        .tags(tag("Owner", "team-a"))).dbClusterEndpointArn();
                try {
                    denied(() -> limited.listTagsForResource(r -> r.resourceName(arn)));
                    root.removeTagsFromResource(r -> r.resourceName(arn).tagKeys("Owner"));
                    assertEquals(List.of(), limited.listTagsForResource(r -> r.resourceName(arn)).tagList());
                } finally {
                    root.deleteDBClusterEndpoint(r -> r.dbClusterEndpointIdentifier(name + "-reader"));
                }
            } finally {
                delete(root, "cluster", name);
            }
        }
    }

    @Test
    void documentDbTagsUseTheServiceThatOwnsTheSharedRdsArn() {
        String name = "iam-docdb-" + UUID.randomUUID().toString().substring(0, 8);
        String user = "docdb-reader-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        policy(user, """
                [{"Effect":"Allow","Action":["rds:ListTagsForResource","rds:DeleteDBCluster"],"Resource":"*"},
                 {"Effect":"Deny","Action":["rds:ListTagsForResource","rds:DeleteDBCluster"],"Resource":"*",
                  "Condition":{"StringEquals":{"rds:cluster-tag/Owner":"team-a"}}}]
                """);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.US_EAST_1)) {
            String arn = root.createDBCluster(r -> r.dbClusterIdentifier(name).engine("docdb")
                    .masterUsername("admin").masterUserPassword("Password12345").tags(tag("Owner", "team-a")))
                    .dbCluster().dbClusterArn();
            try {
                denied(() -> limited.listTagsForResource(r -> r.resourceName(arn)));
                denied(() -> limited.deleteDBCluster(r -> r.dbClusterIdentifier(name).skipFinalSnapshot(true)));
                root.removeTagsFromResource(r -> r.resourceName(arn).tagKeys("Owner"));
                assertEquals(List.of(), limited.listTagsForResource(r -> r.resourceName(arn)).tagList());
            } finally {
                delete(root, "cluster", name);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cluster-pg", "pg"})
    void modifyingAClusterAuthorizesItsExplicitParameterGroups(String type) {
        String name = "iam-modify-" + UUID.randomUUID().toString().substring(0, 8);
        String user = "modify-groups-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.US_EAST_1)) {
            String arn = create(root, "cluster", name, "us-east-1", "team-a");
            try {
                String groupArn = create(root, type, name + "-parameters", "us-east-1", "team-a");
                try {
                    policy(user, """
                            [{"Effect":"Allow","Action":"rds:ModifyDBCluster","Resource":"%s"}]
                            """.formatted(arn));
                    Runnable change = () -> limited.modifyDBCluster(r -> {
                        r.dbClusterIdentifier(name);
                        if ("cluster-pg".equals(type)) {
                            r.dbClusterParameterGroupName(name + "-parameters");
                        } else {
                            r.dbInstanceParameterGroupName(name + "-parameters");
                        }
                    });
                    denied(change);
                    policy(user, """
                            [{"Effect":"Allow","Action":"rds:ModifyDBCluster","Resource":"*"},
                             {"Effect":"Deny","Action":"rds:ModifyDBCluster","Resource":"%s"}]
                            """.formatted(groupArn));
                    denied(change);
                } finally {
                    delete(root, type, name + "-parameters");
                }
            } finally {
                delete(root, "cluster", name);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "cn-north-1", "us-gov-west-1"})
    void generatedProxyIdsAndParentScopedTargetGroupsUseStoredArns(String regionName) {
        String name = "iam-proxy-" + UUID.randomUUID().toString().substring(0, 8);
        String other = name + "-other";
        String user = "proxy-user-" + UUID.randomUUID();
        String prefix = "arn:" + AwsRegions.partitionFor(regionName) + ":";
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.of(regionName));
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.of(regionName))) {
            for (String proxyName : List.of(name, other)) {
                root.createDBProxy(r -> r.dbProxyName(proxyName).engineFamily("POSTGRESQL")
                        .roleArn(prefix + "iam::" + ACCOUNT + ":role/proxy")
                        .vpcSubnetIds(Ec2Service.defaultSubnetId(regionName, "a", "000000000000"),
                                Ec2Service.defaultSubnetId(regionName, "b", "000000000000"))
                        .auth(a -> a.authScheme("SECRETS")
                                .secretArn(prefix + "secretsmanager:" + regionName + ":" + ACCOUNT + ":secret:db-AbCdEf"))
                        .tags(tag("Owner", "team-a")));
            }
            try {
                String proxyArn = root.describeDBProxies(r -> r.dbProxyName(name)).dbProxies().getFirst().dbProxyArn();
                String targetArn = root.describeDBProxyTargetGroups(r -> r.dbProxyName(name))
                        .targetGroups().getFirst().targetGroupArn();
                String endpointArn = root.createDBProxyEndpoint(r -> r.dbProxyName(name).dbProxyEndpointName(name)
                        .vpcSubnetIds(Ec2Service.defaultSubnetId(regionName, "a", "000000000000"),
                                Ec2Service.defaultSubnetId(regionName, "b", "000000000000"))).dbProxyEndpoint().dbProxyEndpointArn();
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:ModifyDBProxy","Resource":"%s",
                          "Condition":{"StringEquals":{"aws:ResourceTag/Owner":"team-a"}}},
                         {"Effect":"Allow","Action":["rds:ModifyDBProxyTargetGroup","rds:DeregisterDBProxyTargets"],
                          "Resource":["%s","%s"]},
                         {"Effect":"Allow","Action":"rds:DeleteDBProxyEndpoint","Resource":"%s"}]
                        """.formatted(proxyArn, proxyArn, targetArn, endpointArn));
                limited.modifyDBProxy(r -> r.dbProxyName(name).idleClientTimeout(1200));
                denied(() -> limited.modifyDBProxy(r -> r.dbProxyName(other).idleClientTimeout(1200)));
                limited.modifyDBProxyTargetGroup(r -> r.dbProxyName(name).targetGroupName("default")
                        .connectionPoolConfig(c -> c.maxConnectionsPercent(80)));
                denied(() -> limited.modifyDBProxyTargetGroup(r -> r.dbProxyName(other).targetGroupName("default")
                        .connectionPoolConfig(c -> c.maxConnectionsPercent(80))));
                // The exact proxy and group grants reach input validation; an unscoped group cannot.
                RdsException invalid = assertThrows(RdsException.class,
                        () -> limited.deregisterDBProxyTargets(r -> r.dbProxyName(name).targetGroupName("default")));
                assertEquals("InvalidParameterValue", invalid.awsErrorDetails().errorCode());
                denied(() -> limited.deregisterDBProxyTargets(r -> r.dbProxyName(other).targetGroupName("default")));
                RdsException defaultGroup = assertThrows(RdsException.class,
                        () -> limited.deregisterDBProxyTargets(r -> r.dbProxyName(name)));
                assertEquals("InvalidParameterValue", defaultGroup.awsErrorDetails().errorCode());
                denied(() -> limited.deregisterDBProxyTargets(r -> r.dbProxyName(other)));
                limited.deleteDBProxyEndpoint(r -> r.dbProxyEndpointName(name));
                root.removeTagsFromResource(r -> r.resourceName(proxyArn).tagKeys("Owner"));
                denied(() -> limited.modifyDBProxy(r -> r.dbProxyName(name).idleClientTimeout(1200)));
            } finally {
                root.deleteDBProxy(r -> r.dbProxyName(name));
                root.deleteDBProxy(r -> r.dbProxyName(other));
            }
        }
    }

    @Test
    void removingAGlobalMemberAuthorizesItsArnWithoutTreatingItAsAName() {
        String name = "iam-global-" + UUID.randomUUID().toString().substring(0, 8);
        String user = "global-user-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            String clusterArn = create(root, "cluster", name, "us-east-1", "team-a");
            String globalArn = root.createGlobalCluster(r -> r.globalClusterIdentifier(name)
                    .sourceDBClusterIdentifier(clusterArn)).globalCluster().globalClusterArn();
            try {
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:RemoveFromGlobalCluster","Resource":"%s"}]
                        """.formatted(globalArn));
                denied(() -> limited.removeFromGlobalCluster(r -> r.globalClusterIdentifier(name)
                        .dbClusterIdentifier(clusterArn)));
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:RemoveFromGlobalCluster","Resource":["%s","%s"]}]
                        """.formatted(globalArn, clusterArn));
                assertEquals(0, limited.removeFromGlobalCluster(r -> r.globalClusterIdentifier(name)
                        .dbClusterIdentifier(clusterArn)).globalCluster().globalClusterMembers().size());
            } finally {
                delete(root, "cluster", name);
                root.deleteGlobalCluster(r -> r.globalClusterIdentifier(name));
            }
        }
    }

    @Test
    void removingAGlobalMemberByItsNameAuthorizesTheClusterToo() {
        String name = "iam-detach-" + UUID.randomUUID().toString().substring(0, 8);
        String user = "detach-user-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            String clusterArn = create(root, "cluster", name, "us-east-1", "team-a");
            String globalArn = root.createGlobalCluster(r -> r.globalClusterIdentifier(name)
                    .sourceDBClusterIdentifier(clusterArn)).globalCluster().globalClusterArn();
            try {
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:RemoveFromGlobalCluster","Resource":"%s"}]
                        """.formatted(globalArn));
                denied(() -> limited.removeFromGlobalCluster(r -> r.globalClusterIdentifier(name)
                        .dbClusterIdentifier(name)));
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:RemoveFromGlobalCluster","Resource":["%s","%s"]}]
                        """.formatted(globalArn, clusterArn));
                assertEquals(0, limited.removeFromGlobalCluster(r -> r.globalClusterIdentifier(name)
                        .dbClusterIdentifier(name)).globalCluster().globalClusterMembers().size());
            } finally {
                delete(root, "cluster", name);
                root.deleteGlobalCluster(r -> r.globalClusterIdentifier(name));
            }
        }
    }

    @Test
    void makingAGlobalClusterOfAClusterAndPromotingAMemberAuthorizeBothOfThem() {
        String name = "iam-promote-" + UUID.randomUUID().toString().substring(0, 8);
        String globalArn = "arn:aws:rds::" + ACCOUNT + ":global-cluster:" + name;
        String user = "promote-user-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            String clusterArn = create(root, "cluster", name, "us-east-1", "team-a");
            List<Runnable> promotions = List.of(
                    () -> limited.failoverGlobalCluster(r -> r.globalClusterIdentifier(name)
                            .targetDbClusterIdentifier(clusterArn).allowDataLoss(true)),
                    () -> limited.switchoverGlobalCluster(r -> r.globalClusterIdentifier(name)
                            .targetDbClusterIdentifier(name)));
            Runnable create = () -> limited.createGlobalCluster(r -> r.globalClusterIdentifier(name)
                    .sourceDBClusterIdentifier(clusterArn));
            boolean created = false;
            try {
                for (String one : List.of(globalArn, clusterArn)) {
                    onGlobalClusters(user, "\"" + one + "\"");
                    denied(create);
                    promotions.forEach(RdsResourceIamIntegrationTest::denied);
                }
                onGlobalClusters(user, "\"" + globalArn + "\",\"" + clusterArn + "\"");
                create.run();
                created = true;
                // The grants reach the state check: the cluster is the only member, so none can take its place.
                for (Runnable promotion : promotions) {
                    assertEquals("InvalidGlobalClusterStateFault", assertThrows(RdsException.class, promotion::run)
                            .awsErrorDetails().errorCode());
                }
            } finally {
                delete(root, "cluster", name);
                if (created) {
                    root.deleteGlobalCluster(r -> r.globalClusterIdentifier(name));
                }
            }
        }
    }

    /** A retained automated backup is deleted by its ARN or by the resource ID of what it is the backup of. */
    @Test
    void aBackupNamedByTheResourceIdOfItsSourceIsCheckedOnTheBackup() {
        String name = "iam-backup-" + UUID.randomUUID().toString().substring(0, 8);
        String user = "backup-user-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            String instance = retainedInstanceBackup(root, name);
            String otherInstance = retainedInstanceBackup(root, name + "-other");
            String cluster = retainedClusterBackup(root, name);
            String otherCluster = retainedClusterBackup(root, name + "-other");
            try {
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:Delete*","Resource":"*"},
                         {"Effect":"Deny","Action":"rds:Delete*","Resource":["%s","%s"]}]
                        """.formatted(instanceBackupArn(root, otherInstance), clusterBackupArn(root, otherCluster)));
                denied(() -> limited.deleteDBInstanceAutomatedBackup(r -> r.dbiResourceId(otherInstance)));
                denied(() -> limited.deleteDBInstanceAutomatedBackup(r -> r.dbiResourceId(
                        otherInstance.toLowerCase(Locale.ROOT))));
                denied(() -> limited.deleteDBClusterAutomatedBackup(r -> r.dbClusterResourceId(otherCluster)));

                policy(user, """
                        [{"Effect":"Allow","Action":"rds:Delete*","Resource":["%s","%s"]}]
                        """.formatted(instanceBackupArn(root, instance), clusterBackupArn(root, cluster)));
                denied(() -> limited.deleteDBInstanceAutomatedBackup(r -> r.dbiResourceId(otherInstance)));
                denied(() -> limited.deleteDBClusterAutomatedBackup(r -> r.dbClusterResourceId(otherCluster)));
                limited.deleteDBInstanceAutomatedBackup(r -> r.dbiResourceId(instance));
                limited.deleteDBClusterAutomatedBackup(r -> r.dbClusterResourceId(cluster));
            } finally {
                root.deleteDBInstanceAutomatedBackup(r -> r.dbiResourceId(otherInstance));
                root.deleteDBClusterAutomatedBackup(r -> r.dbClusterResourceId(otherCluster));
            }
        }
    }

    private static String retainedInstanceBackup(RdsClient root, String name) {
        create(root, "db", name, "us-east-1", "team-a");
        return root.deleteDBInstance(r -> r.dbInstanceIdentifier(name).skipFinalSnapshot(true)
                .deleteAutomatedBackups(false)).dbInstance().dbiResourceId();
    }

    private static String retainedClusterBackup(RdsClient root, String name) {
        create(root, "cluster", name, "us-east-1", "team-a");
        return root.deleteDBCluster(r -> r.dbClusterIdentifier(name).skipFinalSnapshot(true)
                .deleteAutomatedBackups(false)).dbCluster().dbClusterResourceId();
    }

    private static String instanceBackupArn(RdsClient root, String dbiResourceId) {
        return root.describeDBInstanceAutomatedBackups(r -> r.dbiResourceId(dbiResourceId))
                .dbInstanceAutomatedBackups().getFirst().dbInstanceAutomatedBackupsArn();
    }

    private static String clusterBackupArn(RdsClient root, String clusterResourceId) {
        return root.describeDBClusterAutomatedBackups(r -> r.dbClusterResourceId(clusterResourceId))
                .dbClusterAutomatedBackups().getFirst().dbClusterAutomatedBackupsArn();
    }

    private void onGlobalClusters(String user, String resources) {
        policy(user, """
                [{"Effect":"Allow","Action":["rds:CreateGlobalCluster","rds:FailoverGlobalCluster",
                  "rds:SwitchoverGlobalCluster"],"Resource":[%s]}]
                """.formatted(resources));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clusterSnapshotRestoresAreCheckedOnTheClusterSnapshotTheyNameByNameOrArn(boolean useArn) {
        String name = "iam-restore-" + UUID.randomUUID().toString().substring(0, 8);
        String restored = name + "-restored";
        String user = "restore-user-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
                RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            create(root, "cluster", name, "us-east-1", "team-a");
            String snapshotArn = root.createDBClusterSnapshot(r -> r.dbClusterIdentifier(name)
                    .dbClusterSnapshotIdentifier(name)).dbClusterSnapshot().dbClusterSnapshotArn();
            String selector = useArn ? snapshotArn : name;
            String restoredArn = "arn:aws:rds:us-east-1:" + ACCOUNT + ":cluster:" + restored;
            boolean created = false;
            try {
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:RestoreDBClusterFromSnapshot","Resource":"%s"}]
                        """.formatted(restoredArn));
                denied(() -> limited.restoreDBClusterFromSnapshot(r -> r.dbClusterIdentifier(restored)
                        .snapshotIdentifier(selector).engine("aurora-postgresql")));
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:RestoreDBClusterFromSnapshot","Resource":["%s","%s"]}]
                        """.formatted(restoredArn, snapshotArn));
                assertEquals(restoredArn, limited.restoreDBClusterFromSnapshot(r -> r.dbClusterIdentifier(restored)
                        .snapshotIdentifier(selector).engine("aurora-postgresql")).dbCluster().dbClusterArn());
                created = true;
            } finally {
                if (created) {
                    delete(root, "cluster", restored);
                }
                root.deleteDBClusterSnapshot(r -> r.dbClusterSnapshotIdentifier(name));
                delete(root, "cluster", name);
            }
        }
    }

    /**
     * A DeleteDBCluster setting {@code DeleteDBInstances} needs rds:DeleteDBInstance on each DB instance in the
     * cluster, as the RDS user guide says ("In addition to rds:DeleteDBCluster on the DB cluster, you must have permission for
     * rds:DeleteDBInstance on every DB instance in the DB cluster"); one leaving it unset needs only its own action. A
     * caller the checks allow deletes both. The cluster is read by its whole name.
     */
    @ParameterizedTest
    @ValueSource(strings = {"iam-members-", "iam:members-"})
    void deletingAClusterWithItsInstancesNeedsDeleteDBInstanceOnEachOfThem(String prefix) {
        String name = prefix + UUID.randomUUID().toString().substring(0, 8);
        String member = name + "-1";
        String clusterArn = "arn:aws:rds:us-east-1:" + ACCOUNT + ":cluster:" + name;
        String user = "rds-members-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            create(root, "cluster", name, "us-east-1", "team-a");
            root.createDBInstance(r -> r.dbInstanceIdentifier(member).dbClusterIdentifier(name)
                    .engine("aurora-postgresql").dbInstanceClass("db.serverless"));
            try {
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:DeleteDBCluster","Resource":"%s"},
                         {"Effect":"Allow","Action":"rds:DeleteDBInstance","Resource":"%s-other"}]
                        """.formatted(clusterArn, clusterArn.replace(":cluster:", ":db:")));
                deleteCluster(credentials, name, "true").statusCode(403).body(containsString("AccessDenied"));
                deleteCluster(credentials, name, null).statusCode(400)
                        .body(containsString("InvalidDBClusterStateFault"));
                policy(user, """
                        [{"Effect":"Allow","Action":"rds:DeleteDBCluster","Resource":"%s"},
                         {"Effect":"Allow","Action":"rds:DeleteDBInstance","Resource":"%s"}]
                        """.formatted(clusterArn, "arn:aws:rds:us-east-1:" + ACCOUNT + ":db:" + member));
                deleteCluster(credentials, name, "true").statusCode(200);
                assertEquals(List.of(), root.describeDBClusters().dbClusters().stream()
                        .filter(cluster -> cluster.dbClusterIdentifier().equals(name)).toList());
            } finally {
                root.describeDBInstances().dbInstances().stream().filter(left ->
                        left.dbInstanceIdentifier().equals(member)).forEach(left -> delete(root, "db", member));
                root.describeDBClusters().dbClusters().stream().filter(left ->
                        left.dbClusterIdentifier().equals(name)).forEach(left -> delete(root, "cluster", name));
            }
        }
    }

    /**
     * Stopping an instance with a snapshot taken first is checked as {@code rds:CreateDBSnapshot} too, on the instance
     * and on the snapshot its {@code DBSnapshotIdentifier} names: the Instance Scheduler on AWS guide reports
     * StopDBInstance refused "due to not having rds:CreateDBSnapshot permission" when it asks for snapshots. A stop
     * without one is not checked as it.
     */
    @Test
    void stoppingAnInstanceWithASnapshotNeedsCreateDBSnapshotOnBoth() {
        String name = "iam-stop-" + UUID.randomUUID().toString().substring(0, 8);
        String plain = name + "-plain";
        String snapshot = name + "-before-stop";
        String instances = "arn:aws:rds:us-east-1:" + ACCOUNT + ":db:";
        // The Service Reference gives rds:StopDBInstance on the snapshot too, so the stop is allowed on both.
        String stops = "[\"" + instances + "*\",\"arn:aws:rds:us-east-1:" + ACCOUNT + ":snapshot:*\"]";
        String user = "rds-stop-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            // Each removal is registered as soon as there is something to remove, and runs after the test, the
            // snapshots first, whichever of them fails.
            create(root, "db", name, "us-east-1", "team-a");
            deleteAfterwards(client -> delete(client, "db", name));
            create(root, "db", plain, "us-east-1", "team-a");
            deleteAfterwards(client -> delete(client, "db", plain));
            deleteAfterwards(client -> client.describeDBSnapshots(r -> r.dbInstanceIdentifier(name)).dbSnapshots()
                    .forEach(taken -> client.deleteDBSnapshot(r -> r.dbSnapshotIdentifier(
                            taken.dbSnapshotIdentifier()))));
            policy(user, """
                    [{"Effect":"Allow","Action":"rds:StopDBInstance","Resource":%s},
                     {"Effect":"Allow","Action":"rds:CreateDBSnapshot","Resource":"%s%s"}]
                    """.formatted(stops, instances, name));
            stop(credentials, name, snapshot).statusCode(403).body(containsString("rds:CreateDBSnapshot"));
            stop(credentials, plain, null).statusCode(200);
            policy(user, """
                    [{"Effect":"Allow","Action":"rds:StopDBInstance","Resource":%s},
                     {"Effect":"Allow","Action":"rds:CreateDBSnapshot","Resource":["%s%s","%s"]}]
                    """.formatted(stops, instances, name,
                    "arn:aws:rds:us-east-1:" + ACCOUNT + ":snapshot:" + snapshot));
            stop(credentials, name, snapshot).statusCode(200);
            assertEquals(1, root.describeDBSnapshots(r -> r.dbSnapshotIdentifier(snapshot)).dbSnapshots().size());
        }
    }

    @Test
    void aTagCallNamesItsResourceByTheWholeArnOnly() {
        String name = "iam-forms-" + UUID.randomUUID().toString().substring(0, 8);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String instance = create(root, "db", name, "us-east-1", "team-a");
            deleteAfterwards(client -> delete(client, "db", name));
            String cluster = create(root, "cluster", name, "us-east-1", "team-a");
            deleteAfterwards(client -> delete(client, "cluster", name));
            String endpoint = root.createDBClusterEndpoint(r -> r.dbClusterIdentifier(name)
                    .dbClusterEndpointIdentifier(name).endpointType("READER").tags(tag("Owner", "team-a")))
                    .dbClusterEndpointArn();
            deleteAfterwards(client -> client.deleteDBClusterEndpoint(r -> r.dbClusterEndpointIdentifier(name)));
            String global = globalCluster(root, name);

            try (RdsClient limited = deniedOn(instance, cluster, endpoint, global)) {
                for (String own : List.of(instance, cluster, endpoint, global)) {
                    tagCalls(limited, own).forEach(RdsResourceIamIntegrationTest::denied);
                }
                for (String form : List.of(name, name.toUpperCase(Locale.ROOT), "db:" + name, "cluster:" + name,
                        "arn:aws:rds:us-east-1:" + ACCOUNT, instance.replaceFirst("^arn", "ARN"),
                        instance.replaceFirst("^arn:aws:", "arn::"))) {
                    tagCalls(limited, form).forEach(call -> refused("InvalidParameterValue", call));
                }
                tagCalls(limited, capitals(instance, name)).forEach(call -> refused("DBInstanceNotFound", call));
                tagCalls(limited, capitals(cluster, name)).forEach(call -> refused("DBClusterNotFoundFault", call));
                tagCalls(limited, capitals(endpoint, name))
                        .forEach(call -> refused("DBClusterEndpointNotFoundFault", call));
                tagCalls(limited, capitals(global, name)).forEach(call -> refused("GlobalClusterNotFoundFault", call));
                tagCalls(limited, "arn:aws:rds:us-east-1:" + ACCOUNT + ":subgrp:DEFAULT")
                        .forEach(call -> refused("DBSubnetGroupNotFoundFault", call));
            }
            for (String own : List.of(instance, cluster, endpoint, global)) {
                assertEquals(List.of(tag("Owner", "team-a")),
                        root.listTagsForResource(r -> r.resourceName(own)).tagList());
            }
        }
    }

    @Test
    void aGlobalClusterIsCheckedAsTheOneItsNameFindsInAnyCase() {
        String name = "iam-case-" + UUID.randomUUID().toString().substring(0, 8);
        String capitals = name.toUpperCase(Locale.ROOT);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String arn = globalCluster(root, name);
            for (String spelling : List.of(name, capitals)) {
                try (RdsClient limited = deniedOn(arn)) {
                    denied(() -> limited.describeGlobalClusters(r -> r.globalClusterIdentifier(spelling)));
                    denied(() -> limited.modifyGlobalCluster(r -> r.globalClusterIdentifier(spelling)
                            .deletionProtection(true)));
                    denied(() -> limited.deleteGlobalCluster(r -> r.globalClusterIdentifier(spelling)));
                }
            }
            String user = "global-case-" + UUID.randomUUID();
            EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                    RestAssured.port, auth(ACCOUNT, "iam"), user);
            policy(user, """
                    [{"Effect":"Allow","Action":"rds:DescribeGlobalClusters","Resource":"%s"}]
                    """.formatted(arn));
            try (RdsClient limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                    credentials.secretAccessKey(), Region.US_EAST_1)) {
                assertEquals(arn, limited.describeGlobalClusters(r -> r.globalClusterIdentifier(capitals))
                        .globalClusters().getFirst().globalClusterArn());
            }
        }
    }

    /** A client of a user who may do everything in RDS but on the resources {@code arns} name. */
    private RdsClient deniedOn(String... arns) {
        String user = "rds-denied-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup,
                RestAssured.port, auth(ACCOUNT, "iam"), user);
        policy(user, """
                [{"Effect":"Allow","Action":"rds:*","Resource":"*"},
                 {"Effect":"Deny","Action":"rds:*","Resource":["%s"]}]
                """.formatted(String.join("\",\"", arns)));
        return AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(), credentials.secretAccessKey(),
                Region.US_EAST_1);
    }

    private String globalCluster(RdsClient root, String name) {
        String arn = root.createGlobalCluster(r -> r.globalClusterIdentifier(name).engine("aurora-postgresql")
                .tags(tag("Owner", "team-a"))).globalCluster().globalClusterArn();
        deleteAfterwards(client -> client.deleteGlobalCluster(r -> r.globalClusterIdentifier(name)));
        return arn;
    }

    private static List<Runnable> tagCalls(RdsClient client, String resourceName) {
        return List.of(() -> client.listTagsForResource(r -> r.resourceName(resourceName)),
                () -> client.addTagsToResource(r -> r.resourceName(resourceName).tags(tag("Owner", "team-b"))),
                () -> client.removeTagsFromResource(r -> r.resourceName(resourceName).tagKeys("Owner")));
    }

    private static String capitals(String arn, String name) {
        return arn.replace(name, name.toUpperCase(Locale.ROOT));
    }

    private static void refused(String code, Runnable call) {
        assertEquals(code, assertThrows(RdsException.class, call::run).awsErrorDetails().errorCode());
    }

    /** Runs {@code removal} after the test, with a client of its own, the test's being closed by then. */
    private void deleteAfterwards(Consumer<RdsClient> removal) {
        cleanup.register(() -> {
            try (RdsClient client = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
                removal.accept(client);
            }
        });
    }

    private static ValidatableResponse stop(EnforcementFixtures.UserCredentials credentials, String name,
                                            String snapshot) {
        RequestSpecification request = given()
                .header("Authorization", auth(credentials.accessKeyId(), "rds"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "StopDBInstance")
                .formParam("Version", "2014-10-31")
                .formParam("DBInstanceIdentifier", name);
        if (snapshot != null) {
            request.formParam("DBSnapshotIdentifier", snapshot);
        }
        return request.when().post("/").then();
    }

    private static ValidatableResponse deleteCluster(EnforcementFixtures.UserCredentials credentials, String name,
                                                     String deleteInstances) {
        RequestSpecification request = given()
                .header("Authorization", auth(credentials.accessKeyId(), "rds"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteDBCluster")
                .formParam("Version", "2014-10-31")
                .formParam("DBClusterIdentifier", name)
                .formParam("SkipFinalSnapshot", "true");
        if (deleteInstances != null) {
            request.formParam("DeleteDBInstances", deleteInstances);
        }
        return request.when().post("/").then();
    }

    @ParameterizedTest
    @ValueSource(strings = {"db", "cluster", "docdb", "pg", "cluster-pg", "snapshot"})
    void aNameWithCapitalsIsCheckedAsTheResourceStoredUnderIt(String type) {
        String name = "Iam-Stored-" + UUID.randomUUID().toString().substring(0, 8);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            if ("snapshot".equals(type)) {
                olderBuild("db", name);
                deleteAfterwards(client -> delete(client, "db", name));
            }
            String arn = olderBuild(type, name);
            deleteAfterwards(client -> delete(client, type, name));
            // The same name in lower case is another resource, which the Deny does not cover.
            String other = name.toLowerCase(Locale.ROOT);
            if ("snapshot".equals(type)) {
                create(root, "db", other, "us-east-1", "team-a");
                deleteAfterwards(client -> delete(client, "db", other));
            }
            create(root, type, other, "us-east-1", "team-a");
            deleteAfterwards(client -> delete(client, type, other));
            try (RdsClient limited = deniedOn(arn)) {
                denied(() -> modify(limited, type, name, "us-east-1"));
                denied(() -> delete(limited, type, name));
                modify(limited, type, other, "us-east-1");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"aurora-postgresql", "docdb", "neptune"})
    void aDbSnapshotIsCheckedAsItselfBesideAClusterSnapshotOfItsName(String engine) {
        String name = "iam-snapshot-" + UUID.randomUUID().toString().substring(0, 8);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            create(root, "db", name, "us-east-1", "team-a");
            deleteAfterwards(client -> delete(client, "db", name));
            String snapshot = create(root, "snapshot", name, "us-east-1", "team-a");
            deleteAfterwards(client -> delete(client, "snapshot", name));
            String cluster = name + "-cluster";
            root.createDBCluster(r -> r.dbClusterIdentifier(cluster).engine(engine)
                    .masterUsername("neptune".equals(engine) ? null : "admin")
                    .masterUserPassword("neptune".equals(engine) ? null : "Password12345"));
            deleteAfterwards(client -> delete(client, "cluster", cluster));
            String clusterSnapshot = root.createDBClusterSnapshot(r -> r.dbClusterIdentifier(cluster)
                    .dbClusterSnapshotIdentifier(name)).dbClusterSnapshot().dbClusterSnapshotArn();
            deleteAfterwards(client -> client.deleteDBClusterSnapshot(r -> r.dbClusterSnapshotIdentifier(name)));
            try (RdsClient limited = deniedOn(snapshot)) {
                denied(() -> modify(limited, "snapshot", name, "us-east-1"));
                denied(() -> limited.copyDBSnapshot(r -> r.sourceDBSnapshotIdentifier(name)
                        .targetDBSnapshotIdentifier(name + "-copy")));
                denied(() -> limited.restoreDBInstanceFromDBSnapshot(r -> r.dbSnapshotIdentifier(name)
                        .dbInstanceIdentifier(name + "-restored")));
                denied(() -> delete(limited, "snapshot", name));
            }
            try (RdsClient limited = deniedOn(clusterSnapshot)) {
                modify(limited, "snapshot", name, "us-east-1");
            }
        }
    }

    @Test
    void aDescribeInAnotherLetterCaseIsCheckedAsTheResourceItFinds() {
        String name = "Iam-Describe-" + UUID.randomUUID().toString().substring(0, 8);
        String lowerCase = name.toLowerCase(Locale.ROOT);
        try (RdsClient root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String instance = olderBuild("db", name);
            deleteAfterwards(client -> delete(client, "db", name));
            String cluster = olderBuild("cluster", name);
            deleteAfterwards(client -> delete(client, "cluster", name));
            try (RdsClient limited = deniedOn(instance, cluster)) {
                for (String given : List.of(name, lowerCase, name.toUpperCase(Locale.ROOT))) {
                    assertEquals(instance, instanceFound(root, given));
                    assertEquals(cluster, clusterFound(root, given));
                    denied(() -> instanceFound(limited, given));
                    denied(() -> clusterFound(limited, given));
                }
            }
            // A create of the name in lower case makes another resource, and is checked as that one.
            try (RdsClient limited = deniedOn(instance.replace(name, lowerCase), cluster.replace(name, lowerCase))) {
                denied(() -> create(limited, "db", lowerCase, "us-east-1", "team-a"));
                denied(() -> create(limited, "cluster", lowerCase, "us-east-1", "team-a"));
            }
            String lowerInstance = create(root, "db", lowerCase, "us-east-1", "team-a");
            deleteAfterwards(client -> delete(client, "db", lowerCase));
            assertEquals(instance, instanceFound(root, name));
            assertEquals(lowerInstance, instanceFound(root, name.toUpperCase(Locale.ROOT)));
            try (RdsClient limited = deniedOn(lowerInstance)) {
                assertEquals(instance, instanceFound(limited, name));
                denied(() -> instanceFound(limited, name.toUpperCase(Locale.ROOT)));
            }
        }
    }

    /** Makes the resource as a build did that kept the letters of its name; gives its ARN. */
    private static String olderBuild(String type, String name) {
        String[] parameters = switch (type) {
            case "db" -> new String[]{"DBInstanceIdentifier", name, "Engine", "postgres", "DBInstanceClass",
                    "db.t3.micro", "AllocatedStorage", "20", "MasterUsername", "admin", "MasterUserPassword",
                    "Password12345"};
            case "cluster" -> new String[]{"DBClusterIdentifier", name, "Engine", "aurora-postgresql",
                    "MasterUsername", "admin", "MasterUserPassword", "Password12345"};
            case "docdb" -> new String[]{"DBClusterIdentifier", name, "Engine", "docdb", "MasterUsername", "admin",
                    "MasterUserPassword", "Password12345"};
            case "pg" -> new String[]{"DBParameterGroupName", name, "DBParameterGroupFamily", "postgres16",
                    "Description", "IAM regression"};
            case "cluster-pg" -> new String[]{"DBClusterParameterGroupName", name, "DBParameterGroupFamily",
                    "aurora-postgresql16", "Description", "IAM regression"};
            case "snapshot" -> new String[]{"DBSnapshotIdentifier", name, "DBInstanceIdentifier", name};
            default -> throw new IllegalArgumentException(type);
        };
        String action = switch (type) {
            case "db" -> "CreateDBInstance";
            case "pg" -> "CreateDBParameterGroup";
            case "cluster-pg" -> "CreateDBClusterParameterGroup";
            case "snapshot" -> "CreateDBSnapshot";
            default -> "CreateDBCluster";
        };
        OlderBuildRecords.create("docdb".equals(type) ? "docdb" : "rds", ACCOUNT, "us-east-1", action, parameters);
        return "arn:aws:rds:us-east-1:" + ACCOUNT + ":" + ("docdb".equals(type) ? "cluster" : type) + ":" + name;
    }

    private static String instanceFound(RdsClient client, String identifier) {
        return client.describeDBInstances(r -> r.dbInstanceIdentifier(identifier)).dbInstances().getFirst()
                .dbInstanceArn();
    }

    private static String clusterFound(RdsClient client, String identifier) {
        return client.describeDBClusters(r -> r.dbClusterIdentifier(identifier)).dbClusters().getFirst().dbClusterArn();
    }

    private static String create(RdsClient client, String type, String name, String region, String owner) {
        Tag tag = tag("Owner", owner);
        return switch (type) {
            case "pg" -> client.createDBParameterGroup(r -> r.dbParameterGroupName(name)
                    .dbParameterGroupFamily("postgres16").description("IAM regression").tags(tag))
                    .dbParameterGroup().dbParameterGroupArn();
            case "cluster-pg" -> client.createDBClusterParameterGroup(r -> r.dbClusterParameterGroupName(name)
                    .dbParameterGroupFamily("aurora-postgresql16").description("IAM regression").tags(tag))
                    .dbClusterParameterGroup().dbClusterParameterGroupArn();
            case "subgrp" -> client.createDBSubnetGroup(r -> r.dbSubnetGroupName(name)
                    .dbSubnetGroupDescription("IAM regression").tags(tag)
                    .subnetIds(Ec2Service.defaultSubnetId(region, "a", "000000000000"), Ec2Service.defaultSubnetId(region, "b", "000000000000")))
                    .dbSubnetGroup().dbSubnetGroupArn();
            case "db" -> client.createDBInstance(r -> r.dbInstanceIdentifier(name).engine("postgres")
                    .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("admin")
                    .masterUserPassword("Password12345").tags(tag)).dbInstance().dbInstanceArn();
            case "cluster" -> client.createDBCluster(r -> r.dbClusterIdentifier(name).engine("aurora-postgresql")
                    .masterUsername("admin").masterUserPassword("Password12345").tags(tag)).dbCluster().dbClusterArn();
            case "docdb" -> client.createDBCluster(r -> r.dbClusterIdentifier(name).engine("docdb")
                    .masterUsername("admin").masterUserPassword("Password12345").tags(tag)).dbCluster().dbClusterArn();
            case "snapshot" -> client.createDBSnapshot(r -> r.dbSnapshotIdentifier(name).dbInstanceIdentifier(name)
                    .tags(tag)).dbSnapshot().dbSnapshotArn();
            default -> throw new IllegalArgumentException(type);
        };
    }

    private static void modify(RdsClient client, String type, String name, String region) {
        switch (type) {
            case "pg" -> client.modifyDBParameterGroup(r -> r.dbParameterGroupName(name).parameters(parameter ->
                    parameter.parameterName("log_min_duration_statement").parameterValue("1000").applyMethod("immediate")));
            case "cluster-pg" -> client.modifyDBClusterParameterGroup(r -> r.dbClusterParameterGroupName(name)
                    .parameters(parameter -> parameter.parameterName("log_min_duration_statement")
                            .parameterValue("1000").applyMethod("immediate")));
            case "subgrp" -> client.modifyDBSubnetGroup(r -> r.dbSubnetGroupName(name).dbSubnetGroupDescription("updated")
                    .subnetIds(Ec2Service.defaultSubnetId(region, "a", "000000000000"), Ec2Service.defaultSubnetId(region, "b", "000000000000")));
            case "db" -> client.modifyDBInstance(r -> r.dbInstanceIdentifier(name).backupRetentionPeriod(2));
            case "snapshot" -> client.modifyDBSnapshotAttribute(r -> r.dbSnapshotIdentifier(name)
                    .attributeName("restore").valuesToAdd("111122223333"));
            case "cluster", "docdb" -> client.modifyDBCluster(r -> r.dbClusterIdentifier(name).backupRetentionPeriod(2));
            default -> throw new IllegalArgumentException(type);
        }
    }

    private static void delete(RdsClient client, String type, String name) {
        switch (type) {
            case "pg" -> client.deleteDBParameterGroup(r -> r.dbParameterGroupName(name));
            case "cluster-pg" -> client.deleteDBClusterParameterGroup(r -> r.dbClusterParameterGroupName(name));
            case "subgrp" -> client.deleteDBSubnetGroup(r -> r.dbSubnetGroupName(name));
            case "db" -> client.deleteDBInstance(r -> r.dbInstanceIdentifier(name).skipFinalSnapshot(true));
            case "snapshot" -> client.deleteDBSnapshot(r -> r.dbSnapshotIdentifier(name));
            case "cluster", "docdb" -> client.deleteDBCluster(r -> r.dbClusterIdentifier(name).skipFinalSnapshot(true));
            default -> throw new IllegalArgumentException(type);
        }
    }

    private static void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "scope",
                "{\"Version\":\"2012-10-17\",\"Statement\":" + statements + "}");
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static void denied(Runnable call) {
        RdsException exception = assertThrows(RdsException.class, call::run);
        assertEquals("AccessDenied", exception.awsErrorDetails().errorCode());
    }
}
