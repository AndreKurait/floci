package io.floci.aws.services.rds;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.MasterUserSecret;
import software.amazon.awssdk.services.rds.model.RdsException;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.InvalidRequestException;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsManagedPasswordRotationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "771661000006";

    @Inject
    RdsService service;

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,us-east-1,771661000001", "aurora-mysql,eu-west-2,771661000002",
            "aurora-postgresql,cn-north-1,771661000003", "aurora-mysql,us-gov-west-1,771661000004"})
    void sdkRotationPublishesMatchingCurrentAndPreviousCredentials(String engine, String region, String account)
            throws Exception {
        String id = "rotate-" + UUID.randomUUID().toString().substring(0, 8);
        try (RdsClient rds = rdsClient(region, account); SecretsManagerClient secrets = secrets(region, account)) {
            DBCluster created = rds.createDBCluster(request -> request.dbClusterIdentifier(id).engine(engine)
                    .masterUsername("clusteradmin").manageMasterUserPassword(true)).dbCluster();
            String arn = created.masterUserSecret().secretArn();
            try {
                GetSecretValueResponse before = secrets.getSecretValue(request -> request.secretId(arn));
                rds.modifyDBCluster(request -> request.dbClusterIdentifier(id).rotateMasterUserPassword(false));
                assertEquals(before.versionId(), secrets.getSecretValue(request -> request.secretId(arn)).versionId());

                rds.createDBInstance(request -> request.dbInstanceIdentifier(id + "-member").dbClusterIdentifier(id)
                        .engine(engine).dbInstanceClass("db.r5.large"));
                try {
                    DBCluster rotated = rds.modifyDBCluster(request -> request.dbClusterIdentifier(id)
                            .rotateMasterUserPassword(true).applyImmediately(true)).dbCluster();
                    assertEquals(arn, rotated.masterUserSecret().secretArn());
                    assertEquals("active", rotated.masterUserSecret().secretStatus());
                    GetSecretValueResponse after = secrets.getSecretValue(request -> request.secretId(arn));
                    assertNotEquals(before.versionId(), after.versionId());
                    JsonNode oldValue = JacksonConfig.jsonMapper().readTree(before.secretString());
                    JsonNode newValue = JacksonConfig.jsonMapper().readTree(after.secretString());
                    assertTrue(!oldValue.path("password").equals(newValue.path("password")), "password must change");
                    assertEquals("clusteradmin", newValue.path("username").asString());
                    assertEquals(before.versionId(), secrets.getSecretValue(request -> request.secretId(arn)
                            .versionStage("AWSPREVIOUS")).versionId());
                    String password = newValue.path("password").asString();
                    RequestScopes.runAs(account, region, () -> {
                        assertTrue(password.equals(service.getDbCluster(id, region).getMasterPassword()));
                        assertTrue(password.equals(service.getDbInstance(id + "-member", region).getMasterPassword()));
                    });
                    RdsException deferred = assertThrows(RdsException.class, () -> rds.modifyDBCluster(request -> request
                            .dbClusterIdentifier(id).rotateMasterUserPassword(true).applyImmediately(false)));
                    assertEquals(400, deferred.statusCode());
                    assertEquals(after.versionId(), secrets.getSecretValue(request -> request.secretId(arn)).versionId());
                } finally {
                    rds.deleteDBInstance(request -> request.dbInstanceIdentifier(id + "-member").skipFinalSnapshot(true));
                }
            } finally {
                rds.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void sdkRejectsRotationWithoutAnExistingManagedSecret(boolean enableManagement) {
        String id = "unmanaged-" + UUID.randomUUID().toString().substring(0, 8);
        try (RdsClient rds = rdsClient("us-east-1", "771661000005")) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(id).engine("aurora-postgresql")
                    .masterUsername("clusteradmin").masterUserPassword("SyntheticPassword!"));
            try {
                RdsException error = assertThrows(RdsException.class, () -> rds.modifyDBCluster(request -> request
                        .dbClusterIdentifier(id).rotateMasterUserPassword(true).applyImmediately(true)
                        .manageMasterUserPassword(enableManagement ? true : null)));
                assertEquals(400, error.statusCode());
            } finally {
                rds.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theManagedSecretOfAClusterOrInstanceRotatesEverySevenDays(boolean cluster) {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT); SecretsManagerClient secrets = secrets(REGION, ACCOUNT)) {
            ManagedDatabase database = ManagedDatabase.create(rds, cluster);
            try {
                DescribeSecretResponse secret = secrets.describeSecret(
                        request -> request.secretId(database.secretArn()));

                assertEquals("rds", secret.owningService());
                assertEquals(true, secret.rotationEnabled());
                assertEquals(7, secret.rotationRules().automaticallyAfterDays());
                assertNotNull(secret.lastRotatedDate(), "the first value counts as a rotation");
                assertTrue(secret.nextRotationDate().isAfter(secret.lastRotatedDate().plus(Duration.ofDays(6))));
                assertNull(secret.rotationLambdaARN());
                assertEquals(1, secret.versionIdsToStages().size());
            } finally {
                database.delete(rds);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rotateSecretGivesTheDatabaseTheNewPassword(boolean cluster) throws Exception {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT); SecretsManagerClient secrets = secrets(REGION, ACCOUNT)) {
            ManagedDatabase database = ManagedDatabase.create(rds, cluster);
            String arn = database.secretArn();
            try {
                GetSecretValueResponse before = secrets.getSecretValue(request -> request.secretId(arn));
                DescribeSecretResponse described = secrets.describeSecret(request -> request.secretId(arn));

                String rotated = secrets.rotateSecret(request -> request.secretId(arn)).versionId();

                assertNotEquals(before.versionId(), rotated);
                GetSecretValueResponse after = await().atMost(Duration.ofSeconds(20)).until(
                        () -> secrets.getSecretValue(request -> request.secretId(arn)),
                        value -> rotated.equals(value.versionId()));
                String password = password(after);
                assertNotEquals(password(before), password);
                assertEquals(before.versionId(), secrets.getSecretValue(request -> request.secretId(arn)
                        .versionStage("AWSPREVIOUS")).versionId());
                assertTrue(secrets.describeSecret(request -> request.secretId(arn)).lastRotatedDate()
                        .isAfter(described.lastRotatedDate()));
                assertEquals(password, storedPassword(database));
            } finally {
                database.delete(rds);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDatabaseWhosePasswordIsManagedFromNowOnGetsANewOne(boolean cluster) throws Exception {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT); SecretsManagerClient secrets = secrets(REGION, ACCOUNT)) {
            ManagedDatabase database = ManagedDatabase.withPassword(rds, cluster, "the-first-password");
            try {
                database.modify(rds, true, null);
                String arn = database.describedSecret(rds).secretArn();
                assertEquals("active", database.describedSecret(rds).secretStatus());
                String managed = password(secrets.getSecretValue(request -> request.secretId(arn)));
                assertNotEquals("the-first-password", managed);
                assertEquals(managed, storedPassword(database));
                assertEquals(true, secrets.describeSecret(request -> request.secretId(arn)).rotationEnabled());

                database.modify(rds, true, null);
                assertEquals(arn, database.describedSecret(rds).secretArn());
                assertEquals(managed, storedPassword(database));

                database.modify(rds, false, "the-second-password");
                assertNull(database.describedSecret(rds));
                assertEquals("the-second-password", storedPassword(database));
                assertThrows(ResourceNotFoundException.class,
                        () -> secrets.describeSecret(request -> request.secretId(arn)));
            } finally {
                database.delete(rds);
            }
        }
    }

    @Test
    void modifyingAnInstanceRotatesItsManagedPassword() throws Exception {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT); SecretsManagerClient secrets = secrets(REGION, ACCOUNT)) {
            ManagedDatabase database = ManagedDatabase.create(rds, false);
            String arn = database.secretArn();
            try {
                GetSecretValueResponse before = secrets.getSecretValue(request -> request.secretId(arn));
                assertEquals("InvalidParameterCombination", assertThrows(RdsException.class,
                        () -> rds.modifyDBInstance(request -> request.dbInstanceIdentifier(database.id())
                                .rotateMasterUserPassword(true))).awsErrorDetails().errorCode());
                assertEquals(before.versionId(), secrets.getSecretValue(request -> request.secretId(arn)).versionId());

                rds.modifyDBInstance(request -> request.dbInstanceIdentifier(database.id())
                        .rotateMasterUserPassword(true).applyImmediately(true));

                GetSecretValueResponse after = secrets.getSecretValue(request -> request.secretId(arn));
                assertNotEquals(before.versionId(), after.versionId());
                assertNotEquals(password(before), password(after));
                assertEquals(password(after), storedPassword(database));
                assertEquals(before.versionId(), secrets.getSecretValue(request -> request.secretId(arn)
                        .versionStage("AWSPREVIOUS")).versionId());
            } finally {
                database.delete(rds);
            }
        }
    }

    @Test
    void theSecretOfAStoppedDatabaseKeepsItsValue() {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT); SecretsManagerClient secrets = secrets(REGION, ACCOUNT)) {
            ManagedDatabase database = ManagedDatabase.create(rds, false);
            String arn = database.secretArn();
            try {
                String version = secrets.getSecretValue(request -> request.secretId(arn)).versionId();
                rds.stopDBInstance(request -> request.dbInstanceIdentifier(database.id()));

                assertThrows(InvalidRequestException.class,
                        () -> secrets.rotateSecret(request -> request.secretId(arn)));

                assertEquals(version, secrets.getSecretValue(request -> request.secretId(arn)).versionId());
                rds.startDBInstance(request -> request.dbInstanceIdentifier(database.id()));
                String rotated = secrets.rotateSecret(request -> request.secretId(arn)).versionId();
                await().atMost(Duration.ofSeconds(20)).until(() -> rotated.equals(
                        secrets.getSecretValue(request -> request.secretId(arn)).versionId()));
            } finally {
                database.delete(rds);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDatabaseDeletedDuringARotationTakesItsSecretWithIt(boolean cluster) {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT); SecretsManagerClient secrets = secrets(REGION, ACCOUNT)) {
            ManagedDatabase database = ManagedDatabase.create(rds, cluster);
            String arn = database.secretArn();
            service.reserve(arn, REGION);

            database.delete(rds);
            secrets.describeSecret(request -> request.secretId(arn));
            service.release(arn, REGION);

            assertThrows(ResourceNotFoundException.class,
                    () -> secrets.describeSecret(request -> request.secretId(arn)));
        }
    }

    @ParameterizedTest
    @EnumSource(Copy.class)
    void aDatabaseKeepsThePasswordThatACopyOfItHas(Copy copy) throws Exception {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT); RdsClient elsewhere = rdsClient("eu-west-1", ACCOUNT);
             SecretsManagerClient secrets = secrets(REGION, ACCOUNT)) {
            ManagedDatabase database = copy.source(rds, null);
            String arn = database.secretArn();
            try {
                GetSecretValueResponse before = secrets.getSecretValue(request -> request.secretId(arn));
                copy.create(rds, elsewhere, database.id());
                try {
                    assertThrows(InvalidRequestException.class,
                            () -> secrets.rotateSecret(request -> request.secretId(arn)));
                    if (!database.cluster()) {
                        assertEquals("InvalidDBInstanceState", assertThrows(RdsException.class,
                                () -> rds.modifyDBInstance(request -> request.dbInstanceIdentifier(database.id())
                                        .rotateMasterUserPassword(true).applyImmediately(true)))
                                .awsErrorDetails().errorCode());
                    }

                    assertEquals(1, secrets.describeSecret(request -> request.secretId(arn))
                            .versionIdsToStages().size());
                    assertEquals(before.secretString(), secrets.getSecretValue(
                            request -> request.secretId(arn)).secretString());
                    assertEquals(password(before), storedPassword(database));
                } finally {
                    copy.delete(rds, elsewhere, database.id());
                }
                String rotated = secrets.rotateSecret(request -> request.secretId(arn)).versionId();
                await().atMost(Duration.ofSeconds(20)).until(() -> rotated.equals(
                        secrets.getSecretValue(request -> request.secretId(arn)).versionId()));
            } finally {
                database.delete(rds);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Copy.class)
    void aDatabaseWithACopyKeepsItsPasswordWhereItIsManagedFromNowOn(Copy copy) throws Exception {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT); RdsClient elsewhere = rdsClient("eu-west-1", ACCOUNT);
             SecretsManagerClient secrets = secrets(REGION, ACCOUNT)) {
            ManagedDatabase database = copy.source(rds, "the-first-password");
            try {
                copy.create(rds, elsewhere, database.id());
                try {
                    database.modify(rds, true, null);

                    String arn = database.describedSecret(rds).secretArn();
                    assertEquals("the-first-password",
                            password(secrets.getSecretValue(request -> request.secretId(arn))));
                    assertEquals("the-first-password", storedPassword(database));
                    assertEquals(1, secrets.describeSecret(request -> request.secretId(arn))
                            .versionIdsToStages().size());
                } finally {
                    copy.delete(rds, elsewhere, database.id());
                }
            } finally {
                database.delete(rds);
            }
        }
    }

    /** The databases that start with the master user password of another, whose secret alone is rotated. */
    private enum Copy {
        INSTANCE_REPLICA, REPLICA_CLUSTER_OF_AN_INSTANCE, INSTANCE_REPLICA_OF_A_CLUSTER, REPLICA_CLUSTER,
        SECONDARY_CLUSTER, FORMER_PRIMARY_CLUSTER;

        /** The database to copy, with {@code password}, or for null one that RDS manages. */
        ManagedDatabase source(RdsClient rds, String password) {
            String id = "copied-" + UUID.randomUUID().toString().substring(0, 8);
            Boolean managed = password == null ? true : null;
            MasterUserSecret secret = switch (this) {
                case INSTANCE_REPLICA, REPLICA_CLUSTER_OF_AN_INSTANCE -> rds.createDBInstance(request -> request
                        .dbInstanceIdentifier(id).engine("postgres").engineVersion("16.3")
                        .dbInstanceClass("db.t3.micro").allocatedStorage(20).backupRetentionPeriod(1)
                        .masterUsername("copyadmin").masterUserPassword(password).manageMasterUserPassword(managed))
                        .dbInstance().masterUserSecret();
                case INSTANCE_REPLICA_OF_A_CLUSTER -> rds.createDBCluster(request -> request.dbClusterIdentifier(id)
                        .engine("postgres").engineVersion("16.3").dbClusterInstanceClass("db.m5d.large")
                        .allocatedStorage(100).masterUsername("copyadmin").masterUserPassword(password)
                        .manageMasterUserPassword(managed)).dbCluster().masterUserSecret();
                default -> rds.createDBCluster(request -> request.dbClusterIdentifier(id).engine("aurora-postgresql")
                        .engineVersion("16.3").masterUsername("copyadmin").masterUserPassword(password)
                        .manageMasterUserPassword(managed)).dbCluster().masterUserSecret();
            };
            return new ManagedDatabase(id, this != INSTANCE_REPLICA && this != REPLICA_CLUSTER_OF_AN_INSTANCE,
                    secret == null ? null : secret.secretArn());
        }

        void create(RdsClient rds, RdsClient elsewhere, String source) {
            String id = source + "-copy";
            switch (this) {
                case INSTANCE_REPLICA -> rds.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier(id)
                        .sourceDBInstanceIdentifier(source));
                case INSTANCE_REPLICA_OF_A_CLUSTER -> rds.createDBInstanceReadReplica(request -> request
                        .dbInstanceIdentifier(id).sourceDBClusterIdentifier(source).dbInstanceClass("db.r6g.large"));
                case REPLICA_CLUSTER_OF_AN_INSTANCE -> replicaCluster(rds, id, rds.describeDBInstances(request ->
                        request.dbInstanceIdentifier(source)).dbInstances().getFirst().dbInstanceArn());
                case REPLICA_CLUSTER -> replicaCluster(rds, id, clusterArn(rds, source));
                default -> {
                    rds.createGlobalCluster(request -> request.globalClusterIdentifier(source + "-global")
                            .sourceDBClusterIdentifier(clusterArn(rds, source)));
                    String copy = elsewhere.createDBCluster(request -> request.dbClusterIdentifier(id)
                            .globalClusterIdentifier(source + "-global").engine("aurora-postgresql"))
                            .dbCluster().dbClusterArn();
                    if (this == FORMER_PRIMARY_CLUSTER) {
                        rds.switchoverGlobalCluster(request -> request.globalClusterIdentifier(source + "-global")
                                .targetDbClusterIdentifier(copy));
                    }
                }
            }
        }

        void delete(RdsClient rds, RdsClient elsewhere, String source) {
            String id = source + "-copy";
            switch (this) {
                case INSTANCE_REPLICA, INSTANCE_REPLICA_OF_A_CLUSTER -> rds.deleteDBInstance(
                        request -> request.dbInstanceIdentifier(id).skipFinalSnapshot(true));
                case REPLICA_CLUSTER, REPLICA_CLUSTER_OF_AN_INSTANCE -> rds.deleteDBCluster(
                        request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
                default -> {
                    String secondary = this == FORMER_PRIMARY_CLUSTER ? clusterArn(rds, source)
                            : clusterArn(elsewhere, id);
                    String primary = this == FORMER_PRIMARY_CLUSTER ? clusterArn(elsewhere, id)
                            : clusterArn(rds, source);
                    for (String member : List.of(secondary, primary)) {
                        rds.removeFromGlobalCluster(request -> request.dbClusterIdentifier(member)
                                .globalClusterIdentifier(source + "-global"));
                    }
                    rds.deleteGlobalCluster(request -> request.globalClusterIdentifier(source + "-global"));
                    elsewhere.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
                }
            }
        }

        private static void replicaCluster(RdsClient rds, String id, String source) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(id).replicationSourceIdentifier(source)
                    .engine("aurora-postgresql").engineVersion("16.3"));
        }

        private static String clusterArn(RdsClient rds, String id) {
            return rds.describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst()
                    .dbClusterArn();
        }
    }

    private static String password(GetSecretValueResponse value) throws Exception {
        return JacksonConfig.jsonMapper().readTree(value.secretString()).path("password").asString();
    }

    private String storedPassword(ManagedDatabase database) {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> database.cluster()
                ? service.getDbCluster(database.id(), REGION).getMasterPassword()
                : service.getDbInstance(database.id(), REGION).getMasterPassword());
    }

    /** A DB cluster, or a DB instance outside of one, whose master user password RDS manages. */
    private record ManagedDatabase(String id, boolean cluster, String secretArn) {

        static ManagedDatabase create(RdsClient rds, boolean cluster) {
            String id = "managed-" + UUID.randomUUID().toString().substring(0, 8);
            String arn = cluster
                    ? rds.createDBCluster(request -> request.dbClusterIdentifier(id).engine("aurora-postgresql")
                            .masterUsername("clusteradmin").manageMasterUserPassword(true))
                            .dbCluster().masterUserSecret().secretArn()
                    : rds.createDBInstance(request -> request.dbInstanceIdentifier(id).engine("postgres")
                            .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("instanceadmin")
                            .manageMasterUserPassword(true)).dbInstance().masterUserSecret().secretArn();
            return new ManagedDatabase(id, cluster, arn);
        }

        /** One whose password the caller gives, so that RDS has no secret for it. */
        static ManagedDatabase withPassword(RdsClient rds, boolean cluster, String password) {
            String id = "managed-" + UUID.randomUUID().toString().substring(0, 8);
            if (cluster) {
                rds.createDBCluster(request -> request.dbClusterIdentifier(id).engine("aurora-postgresql")
                        .masterUsername("clusteradmin").masterUserPassword(password));
            } else {
                rds.createDBInstance(request -> request.dbInstanceIdentifier(id).engine("postgres")
                        .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("instanceadmin")
                        .masterUserPassword(password));
            }
            return new ManagedDatabase(id, cluster, null);
        }

        void modify(RdsClient rds, boolean manage, String password) {
            if (cluster) {
                rds.modifyDBCluster(request -> request.dbClusterIdentifier(id).manageMasterUserPassword(manage)
                        .masterUserPassword(password).applyImmediately(true));
            } else {
                rds.modifyDBInstance(request -> request.dbInstanceIdentifier(id).manageMasterUserPassword(manage)
                        .masterUserPassword(password).applyImmediately(true));
            }
        }

        MasterUserSecret describedSecret(RdsClient rds) {
            return cluster
                    ? rds.describeDBClusters(request -> request.dbClusterIdentifier(id))
                            .dbClusters().getFirst().masterUserSecret()
                    : rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                            .dbInstances().getFirst().masterUserSecret();
        }

        void delete(RdsClient rds) {
            if (cluster) {
                rds.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
            } else {
                rds.deleteDBInstance(request -> request.dbInstanceIdentifier(id).skipFinalSnapshot(true));
            }
        }
    }

    private static SecretsManagerClient secrets(String region, String account) {
        return SecretsManagerClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .build();
    }
}
