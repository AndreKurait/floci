package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DBInstanceAutomatedBackup;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, a request that makes a database, a snapshot or a backup under a customer managed key, one
 * it names or that of its source, needs the permissions on the key the RDS user guide gives, for a DocumentDB cluster
 * too, and one refused for them makes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class RdsStorageKeyIamIntegrationTest {

    private static final String DESCRIBE = "kms:DescribeKey";
    private static final String GRANT = "kms:CreateGrant";

    /** The requests that take such a key, each with the words AWS refuses the key in and what then has it. */
    enum Request {
        CREATE_CLUSTER("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.createDBCluster(request -> request.dbClusterIdentifier("made").engine("aurora-postgresql")
                        .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(true)
                        .kmsKeyId(key)).dbCluster().kmsKeyId();
            }
        },
        CREATE_INSTANCE("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.createDBInstance(request -> request.dbInstanceIdentifier("made").engine("postgres")
                        .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                        .masterUserPassword("password123").storageEncrypted(true).kmsKeyId(key))
                        .dbInstance().kmsKeyId();
            }
        },
        REPLICATE_TO_CLUSTER("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                String source = rds.describeDBInstances(request -> request.dbInstanceIdentifier("source")).dbInstances()
                        .getFirst().dbInstanceArn();
                return rds.createDBCluster(request -> request.dbClusterIdentifier("made").engine("aurora-postgresql")
                        .engineVersion("16.3").replicationSourceIdentifier(source).storageEncrypted(true)
                        .kmsKeyId(key)).dbCluster().kmsKeyId();
            }
        },
        REPLICATE_INSTANCE("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier("made")
                        .sourceDBInstanceIdentifier("source").kmsKeyId(key)).dbInstance().kmsKeyId();
            }
        },
        RESTORE_INSTANCE_SNAPSHOT("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.restoreDBInstanceFromDBSnapshot(request -> request.dbInstanceIdentifier("made")
                        .dbSnapshotIdentifier("source").overrideConfiguration(kmsKeyId(key))).dbInstance().kmsKeyId();
            }
        },
        RESTORE_INSTANCE_TIME("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.restoreDBInstanceToPointInTime(request -> request.targetDBInstanceIdentifier("made")
                        .sourceDBInstanceIdentifier("source").useLatestRestorableTime(true)
                        .overrideConfiguration(kmsKeyId(key))).dbInstance().kmsKeyId();
            }
        },
        RESTORE_SNAPSHOT("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("made")
                        .snapshotIdentifier("source").engine("aurora-postgresql").kmsKeyId(key)).dbCluster().kmsKeyId();
            }
        },
        RESTORE_TIME("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.restoreDBClusterToPointInTime(request -> request.dbClusterIdentifier("made")
                        .sourceDBClusterIdentifier("source").useLatestRestorableTime(true).kmsKeyId(key))
                        .dbCluster().kmsKeyId();
            }
        },
        COPY_CLUSTER_SNAPSHOT("Specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.copyDBClusterSnapshot(request -> request.sourceDBClusterSnapshotIdentifier("source")
                        .targetDBClusterSnapshotIdentifier("made").kmsKeyId(key)).dbClusterSnapshot().kmsKeyId();
            }
        },
        COPY_SNAPSHOT("The target") {
            @Override
            String send(RdsClient rds, String key) {
                String source = key == null ? "source" : inWest(rds, "snapshot");
                return rds.copyDBSnapshot(request -> request.sourceDBSnapshotIdentifier(source)
                        .targetDBSnapshotIdentifier("made").kmsKeyId(key)).dbSnapshot().kmsKeyId();
            }
        },
        CREATE_DOCUMENT_CLUSTER("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.createDBCluster(request -> request.dbClusterIdentifier("made").engine("docdb")
                        .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(true)
                        .kmsKeyId(key)).dbCluster().kmsKeyId();
            }
        },
        RESTORE_DOCUMENT_SNAPSHOT("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("made")
                        .snapshotIdentifier("documents").engine("docdb").kmsKeyId(key)).dbCluster().kmsKeyId();
            }
        },
        RESTORE_DOCUMENTS_TO_TIME("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.restoreDBClusterToPointInTime(request -> request.dbClusterIdentifier("made")
                        .sourceDBClusterIdentifier("documents").useLatestRestorableTime(true).kmsKeyId(key))
                        .dbCluster().kmsKeyId();
            }
        },
        REPLICATE_BACKUPS("The specified") {
            @Override
            String send(RdsClient rds, String key) {
                return rds.startDBInstanceAutomatedBackupsReplication(request -> request
                        .sourceDBInstanceArn(inWest(rds, "db")).kmsKeyId(key)).dbInstanceAutomatedBackup().kmsKeyId();
            }
        };

        private final String words;

        Request(String words) {
            this.words = words;
        }

        /**
         * Has {@code rds} make the resource {@code made} under {@code key}, null to name none, and gives the key it
         * then has.
         */
        abstract String send(RdsClient rds, String key);

        /** The {@code KmsKeyId} of a request whose SDK class has no such member yet, none for null. */
        static Consumer<AwsRequestOverrideConfiguration.Builder> kmsKeyId(String key) {
            return request -> Optional.ofNullable(key)
                    .ifPresent(named -> request.putRawQueryParameter("KmsKeyId", named));
        }

        /** The ARN of the {@code source} of the account {@code rds} calls as, in the other Region. */
        private static String inWest(RdsClient rds, String type) {
            String own = rds.describeDBClusters(request -> request.dbClusterIdentifier("source")).dbClusters()
                    .getFirst().dbClusterArn();
            return "arn:aws:rds:us-west-2:" + own.split(":")[4] + ":" + type + ":source";
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L));
    private final String elsewhere = Long.toString(Long.parseLong(account) + 10_000_000_000L);
    private final String user = uniqueName("rds-");
    private RdsClient root;
    private RdsClient west;
    private RdsClient caller;
    private KmsClient kms;
    private String key;
    private String sourcesKey;

    @BeforeEach
    void open() {
        root = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1);
        west = AwsTestClients.create(RdsClient.builder(), account, Region.US_WEST_2);
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        caller = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        key = kms.createKey().keyMetadata().arn();
        sourcesKey = kms.createKey().keyMetadata().arn();
        root.createDBCluster(request -> request.dbClusterIdentifier("source").engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(true)
                .kmsKeyId(sourcesKey));
        root.createDBClusterSnapshot(request -> request.dbClusterIdentifier("source")
                .dbClusterSnapshotIdentifier("source"));
        root.createDBCluster(request -> request.dbClusterIdentifier("documents").engine("docdb")
                .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(true)
                .kmsKeyId(sourcesKey));
        root.createDBClusterSnapshot(request -> request.dbClusterIdentifier("documents")
                .dbClusterSnapshotIdentifier("documents"));
        root.createDBInstance(request -> request.dbInstanceIdentifier("source").engine("postgres")
                .engineVersion("16.3").dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("password123").backupRetentionPeriod(7).storageEncrypted(true)
                .kmsKeyId(sourcesKey));
        root.createDBSnapshot(request -> request.dbInstanceIdentifier("source").dbSnapshotIdentifier("source"));
        west.createDBInstance(request -> request.dbInstanceIdentifier("source").engine("postgres")
                .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("password123").backupRetentionPeriod(7));
        west.createDBSnapshot(request -> request.dbInstanceIdentifier("source").dbSnapshotIdentifier("source"));
    }

    @AfterEach
    void close() {
        root.describeDBInstances().dbInstances().forEach(instance -> root.deleteDBInstance(request -> request
                .dbInstanceIdentifier(instance.dbInstanceIdentifier()).skipFinalSnapshot(true)));
        root.describeDBClusters().dbClusters().forEach(cluster -> root.deleteDBCluster(request -> request
                .dbClusterIdentifier(cluster.dbClusterIdentifier()).skipFinalSnapshot(true)));
        west.deleteDBInstance(request -> request.dbInstanceIdentifier("source").skipFinalSnapshot(true));
        root.close();
        west.close();
        caller.close();
        kms.close();
    }

    // Catches: a request that names the key of what it makes and does not ask for the permissions on it.
    @ParameterizedTest
    @EnumSource
    void aRequestThatNamesAKeyNeedsBothPermissionsOnTheKey(Request request) {
        allow();
        refused(request, key);
        allow(statement("Allow", DESCRIBE, key));
        refused(request, key);
        allow(statement("Allow", GRANT, key));
        refused(request, key);

        allow(statement("Allow", DESCRIBE, key), statement("Allow", GRANT, key));
        assertEquals(key, request.send(caller, key));
    }

    // Catches: a copy, a restore or a replica that keeps the key of its source, as it names none, and does not ask for
    // the permissions on that one.
    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = {"CREATE_CLUSTER", "CREATE_INSTANCE",
            "CREATE_DOCUMENT_CLUSTER", "REPLICATE_BACKUPS"})
    void whatKeepsTheKeyOfItsSourceNeedsBothOnThatKey(Request request) {
        allow(statement("Allow", "kms:*", key));
        refusedUnderTheSourcesKey(request);
        allow(statement("Allow", DESCRIBE, sourcesKey));
        refusedUnderTheSourcesKey(request);
        allow(statement("Allow", GRANT, sourcesKey));
        refusedUnderTheSourcesKey(request);

        allow(statement("Allow", DESCRIBE, sourcesKey), statement("Allow", GRANT, sourcesKey));
        assertEquals(sourcesKey, request.send(caller, null));
    }

    // Catches: a restore from a replicated backup asked for the key of the backup's source in the other Region, which
    // it does not use, or for none.
    @Test
    void aRestoreFromAReplicatedBackupNeedsBothOnTheKeyOfTheBackup() {
        String backup = root.startDBInstanceAutomatedBackupsReplication(request -> request
                .sourceDBInstanceArn(Request.inWest(root, "db")).kmsKeyId(key)).dbInstanceAutomatedBackup()
                .dbInstanceAutomatedBackupsArn();
        Supplier<String> restore = () -> caller.restoreDBInstanceToPointInTime(request -> request
                .targetDBInstanceIdentifier("made").sourceDBInstanceAutomatedBackupsArn(backup)
                .useLatestRestorableTime(true)).dbInstance().kmsKeyId();
        for (String half : List.of(DESCRIBE, GRANT)) {
            allow(statement("Allow", half, key));
            assertEquals("KMSKeyNotAccessibleFault", assertThrows(RdsException.class, restore::get).awsErrorDetails()
                    .errorCode());
        }
        allow(statement("Allow", DESCRIBE, key), statement("Allow", GRANT, key));
        assertEquals(key, restore.get());
    }

    // Catches: a permission read without the service it is used through, or a condition on what no page says of RDS's
    // grants taken as met.
    @Test
    void aPermissionOnTheKeyIsReadWithTheServiceItIsUsedThrough() {
        String viaEcr = "\"StringEquals\":{\"kms:ViaService\":\"ecr.us-east-1.amazonaws.com\"}";
        allow(onKey(DESCRIBE, viaEcr), onKey(GRANT, viaEcr));
        refused(Request.CREATE_CLUSTER, key);
        allow(statement("Allow", "kms:*", key), """
                {"Effect":"Deny","Action":"%s","Resource":"*","Condition":{"StringNotLike":
                 {"kms:GranteePrincipal":"rds*"}}}""".formatted(GRANT));
        refused(Request.CREATE_CLUSTER, key);

        String viaRds = "\"StringEquals\":{\"kms:ViaService\":\"rds.us-east-1.amazonaws.com\"}";
        allow(onKey(DESCRIBE, viaRds),
                onKey(GRANT, viaRds + ",\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"}"));
        assertEquals(key, Request.CREATE_CLUSTER.send(caller, key));
    }

    // Catches: a key policy that is not asked, of the account's own key or of another account's, and a database under
    // another account's key that is looked up in its own account when it is restored or replicated.
    @Test
    void theKeysOwnPolicyIsHeard() {
        allow(statement("Allow", "kms:*", "*"));
        policy(kms, key, "\"Deny\"", account);
        refused(Request.CREATE_CLUSTER, key);

        try (KmsClient other = AwsTestClients.create(KmsClient.builder(), elsewhere, Region.US_EAST_1)) {
            String foreign = other.createKey().keyMetadata().arn();
            refused(Request.CREATE_CLUSTER, foreign);
            policy(other, foreign, "\"Allow\"", elsewhere);
            assertEquals(foreign, Request.CREATE_CLUSTER.send(caller, foreign));

            assertEquals(foreign, Request.CREATE_INSTANCE.send(caller, foreign));
            root.createDBSnapshot(request -> request.dbInstanceIdentifier("made").dbSnapshotIdentifier("made"));
            assertEquals(foreign, caller.restoreDBInstanceFromDBSnapshot(request -> request
                    .dbInstanceIdentifier("restored").dbSnapshotIdentifier("made")).dbInstance().kmsKeyId());
            assertEquals(foreign, caller.createDBInstanceReadReplica(request -> request
                    .dbInstanceIdentifier("replica").sourceDBInstanceIdentifier("made")).dbInstance().kmsKeyId());
            // the key's policy names the user alone
            assertEquals("KMSKeyNotAccessibleFault", assertThrows(RdsException.class, () ->
                    root.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier("another")
                            .sourceDBInstanceIdentifier("made"))).awsErrorDetails().errorCode());
        }
    }

    // Catches: the AWS managed key of RDS in any account taken for the one of the resource's account.
    @ParameterizedTest
    @EnumSource
    void anotherAccountsAwsManagedKeyIsRefused(Request request) {
        allow(statement("Allow", "kms:*", "*"));
        String alias = "arn:aws:kms:us-east-1:" + elsewhere + ":alias/aws/rds";
        try (KmsClient other = AwsTestClients.create(KmsClient.builder(), elsewhere, Region.US_EAST_1)) {
            refused(request, other.describeKey(described -> described.keyId("alias/aws/rds")).keyMetadata().arn());
        }
        refused(request, alias);
    }

    // Catches: a permission asked for that the guide does not ask for, on the key of RDS itself.
    @Test
    void theAwsManagedKeyNeedsNoPermission() {
        allow();
        String managed = kms.describeKey(request -> request.keyId("alias/aws/rds")).keyMetadata().arn();
        assertEquals(managed, Request.CREATE_CLUSTER.send(caller, "alias/aws/rds"));
        root.deleteDBCluster(request -> request.dbClusterIdentifier("made").skipFinalSnapshot(true));
        assertEquals(managed, Request.CREATE_DOCUMENT_CLUSTER.send(caller, "alias/aws/rds"));
        assertEquals(managed, caller.createDBInstance(request -> request.dbInstanceIdentifier("made").engine("postgres")
                .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("password123").storageEncrypted(true)).dbInstance().kmsKeyId());
        assertEquals(managed, caller.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier("replica")
                .sourceDBInstanceIdentifier("made")).dbInstance().kmsKeyId());
    }

    private void refusedUnderTheSourcesKey(Request request) {
        refused(request, null, sourcesKey);
    }

    private void refused(Request request, String named) {
        refused(request, named, named);
    }

    private void refused(Request request, String named, String key) {
        RdsException refused = assertThrows(RdsException.class, () -> request.send(caller, named));
        assertEquals(List.of("KMSKeyNotAccessibleFault", 400, request.words + " KMS key [" + key + "] does not exist"
                        + ", is not enabled or you do not have permissions to access it."),
                List.of(refused.awsErrorDetails().errorCode(), refused.statusCode(),
                        refused.awsErrorDetails().errorMessage()));
        assertEquals(List.of("documents", "source"), root.describeDBClusters().dbClusters().stream()
                .map(DBCluster::dbClusterIdentifier).sorted().toList());
        assertEquals(List.of("source"), root.describeDBInstances().dbInstances().stream()
                .map(DBInstance::dbInstanceIdentifier).toList());
        assertEquals(2, root.describeDBClusterSnapshots(all -> all.snapshotType("manual")).dbClusterSnapshots().size());
        assertEquals(1, root.describeDBSnapshots(all -> all.snapshotType("manual")).dbSnapshots().size());
        assertEquals(List.of("us-east-1"), root.describeDBInstanceAutomatedBackups().dbInstanceAutomatedBackups()
                .stream().map(DBInstanceAutomatedBackup::region).toList());
    }

    /** Gives the calling user RDS's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "rds:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "rds",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }

    private String onKey(String action, String condition) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"%s","Condition":{%s}}""".formatted(action, key, condition);
    }

    /** Has the key's policy leave the key to its account, and say {@code effect} to who asks RDS to be granted it. */
    private void policy(KmsClient owner, String named, String effect, String ownerAccount) {
        owner.putKeyPolicy(request -> request.keyId(named).policy("""
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                 {"Effect":%s,"Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":["%s","%s"],"Resource":"*"}]}"""
                .formatted(ownerAccount, effect, account, user, DESCRIBE, GRANT)));
    }
}
