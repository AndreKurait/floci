package io.floci.aws.services.neptune;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OlderBuildRecords;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.neptune.NeptuneClient;
import software.amazon.awssdk.services.neptune.model.DBCluster;
import software.amazon.awssdk.services.neptune.model.DBClusterSnapshot;
import software.amazon.awssdk.services.neptune.model.DBInstance;
import software.amazon.awssdk.services.neptune.model.NeptuneException;
import software.amazon.awssdk.services.neptune.model.Tag;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Actual rds-signed Neptune SDK calls with a real IAM user's narrowly scoped grants. */
@QuarkusTest
@TestProfile(NeptuneClusterSnapshotAuthorizationTest.Profile.class)
class NeptuneClusterSnapshotAuthorizationTest {
    public static class Profile extends IamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.neptune.mock", "true");
            return overrides;
        }
    }

    @Inject
    NeptuneService service;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void scopedCreateReadRestoreAndDeleteCannotActOnAnotherClusterOrSnapshot() throws Exception {
        String prefix = "neptune-iam-" + UUID.randomUUID().toString().substring(0, 8);
        String source = prefix + "-source";
        String other = prefix + "-other";
        String snapshot = prefix + "-snapshot";
        String otherSnapshot = prefix + "-other-snapshot";
        String target = prefix + "-target";
        String user = prefix + "-user";
        String arn = "arn:aws:rds:us-east-1:000000000000:";
        StaticCredentialsProvider adminCredentials = credentials("000000000000", "test");
        try (NeptuneClient admin = client(adminCredentials);
             IamClient iam = IamClient.builder().endpointOverride(endpoint()).region(Region.US_EAST_1)
                     .credentialsProvider(adminCredentials).build()) {
            iam.createUser(request -> request.userName(user));
            AccessKey key = null;
            try {
                key = iam.createAccessKey(request -> request.userName(user)).accessKey();
                admin.createDBCluster(request -> request.dbClusterIdentifier(source).engine("neptune"));
                admin.createDBCluster(request -> request.dbClusterIdentifier(other).engine("neptune"));
                try (NeptuneClient scoped = client(credentials(key.accessKeyId(), key.secretAccessKey()))) {
                    policy(iam, user, "CreateDBClusterSnapshot", arn + "cluster:" + source);
                    denied(() -> scoped.createDBClusterSnapshot(request ->
                            request.dbClusterIdentifier(source).dbClusterSnapshotIdentifier(snapshot)));
                    assertFalse(service.hasClusterSnapshot(snapshot));
                    policy(iam, user, "CreateDBClusterSnapshot",
                            arn + "cluster:" + source, arn + "cluster-snapshot:" + snapshot);
                    denied(() -> scoped.createDBClusterSnapshot(request ->
                            request.dbClusterIdentifier(other).dbClusterSnapshotIdentifier(snapshot)));
                    assertFalse(service.hasClusterSnapshot(snapshot));
                    assertEquals(snapshot, scoped.createDBClusterSnapshot(request ->
                            request.dbClusterIdentifier(source).dbClusterSnapshotIdentifier(snapshot))
                            .dbClusterSnapshot().dbClusterSnapshotIdentifier());
                    admin.createDBClusterSnapshot(request ->
                            request.dbClusterIdentifier(other).dbClusterSnapshotIdentifier(otherSnapshot));

                    policy(iam, user, "DescribeDBClusterSnapshots", arn + "cluster-snapshot:" + snapshot);
                    assertEquals(source, scoped.describeDBClusterSnapshots(request ->
                            request.dbClusterSnapshotIdentifier(snapshot)).dbClusterSnapshots().getFirst()
                            .dbClusterIdentifier());
                    denied(() -> scoped.describeDBClusterSnapshots(request ->
                            request.dbClusterSnapshotIdentifier(otherSnapshot)));
                    denied(scoped::describeDBClusterSnapshots);

                    policy(iam, user, "RestoreDBClusterFromSnapshot",
                            arn + "cluster:" + target, arn + "cluster-snapshot:" + snapshot);
                    denied(() -> scoped.restoreDBClusterFromSnapshot(request ->
                            request.dbClusterIdentifier(target + "-other").snapshotIdentifier(snapshot).engine("neptune")));
                    denied(() -> scoped.restoreDBClusterFromSnapshot(request ->
                            request.dbClusterIdentifier(target).snapshotIdentifier(otherSnapshot).engine("neptune")));
                    assertFalse(service.hasCluster(target));
                    assertEquals(target, scoped.restoreDBClusterFromSnapshot(request ->
                            request.dbClusterIdentifier(target).snapshotIdentifier(snapshot).engine("neptune"))
                            .dbCluster().dbClusterIdentifier());

                    policy(iam, user, "DeleteDBClusterSnapshot", arn + "cluster-snapshot:" + snapshot);
                    denied(() -> scoped.deleteDBClusterSnapshot(request ->
                            request.dbClusterSnapshotIdentifier(otherSnapshot)));
                    assertTrue(service.hasClusterSnapshot(otherSnapshot));
                    assertEquals(snapshot, scoped.deleteDBClusterSnapshot(request ->
                            request.dbClusterSnapshotIdentifier(snapshot)).dbClusterSnapshot().dbClusterSnapshotIdentifier());
                    assertFalse(service.hasClusterSnapshot(snapshot));
                    assertTrue(service.hasCluster(source));
                    assertTrue(service.hasCluster(target));
                }
            } finally {
                for (String id : List.of(snapshot, otherSnapshot)) {
                    if (service.hasClusterSnapshot(id)) {
                        admin.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(id));
                    }
                }
                for (String id : List.of(target, source, other)) {
                    if (service.hasCluster(id)) {
                        admin.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
                    }
                }
                if (key != null) {
                    String accessKeyId = key.accessKeyId();
                    iam.deleteAccessKey(request -> request.userName(user).accessKeyId(accessKeyId));
                }
                for (String name : iam.listUserPolicies(request -> request.userName(user)).policyNames()) {
                    iam.deleteUserPolicy(request -> request.userName(user).policyName(name));
                }
                iam.deleteUser(request -> request.userName(user));
            }
        }
    }

    /** An ARN is compared letter by letter, as IAM compares it: one in another case names no cluster and no snapshot. */
    @Test
    void anArnInAnotherCaseReachesNeitherAClusterNorASnapshot() throws Exception {
        String prefix = "neptune-case-" + UUID.randomUUID().toString().substring(0, 8);
        String source = prefix + "-source";
        String snapshot = prefix + "-snapshot";
        String target = prefix + "-target";
        String user = prefix + "-user";
        StaticCredentialsProvider adminCredentials = credentials("000000000000", "test");
        try (NeptuneClient admin = client(adminCredentials);
             IamClient iam = IamClient.builder().endpointOverride(endpoint()).region(Region.US_EAST_1)
                     .credentialsProvider(adminCredentials).build()) {
            iam.createUser(request -> request.userName(user));
            AccessKey key = iam.createAccessKey(request -> request.userName(user)).accessKey();
            try {
                String clusterArn = admin.createDBCluster(request -> request.dbClusterIdentifier(source)
                        .engine("neptune")).dbCluster().dbClusterArn();
                String snapshotArn = admin.createDBClusterSnapshot(request -> request.dbClusterIdentifier(source)
                        .dbClusterSnapshotIdentifier(snapshot)).dbClusterSnapshot().dbClusterSnapshotArn();
                Map<String, Object> allow = Map.of("Effect", "Allow", "Action", "rds:*", "Resource", "*");
                Map<String, Object> deny = Map.of("Effect", "Deny", "Action", "rds:*",
                        "Resource", List.of(clusterArn, snapshotArn));
                String document = JacksonConfig.jsonMapper().writeValueAsString(
                        Map.of("Version", "2012-10-17", "Statement", List.of(allow, deny)));
                iam.putUserPolicy(request -> request.userName(user).policyName("snapshot").policyDocument(document));
                String clusterInCapitals = clusterArn.replace(source, source.toUpperCase(Locale.ROOT));
                String snapshotInCapitals = snapshotArn.replace(snapshot, snapshot.toUpperCase(Locale.ROOT));
                Tag tag = Tag.builder().key("team").value("blue").build();
                try (NeptuneClient scoped = client(credentials(key.accessKeyId(), key.secretAccessKey()))) {
                    denied(() -> scoped.deleteDBClusterSnapshot(request ->
                            request.dbClusterSnapshotIdentifier(snapshotArn)));
                    denied(() -> scoped.addTagsToResource(request -> request.resourceName(clusterArn).tags(tag)));
                    assertThrows(NeptuneException.class, () -> scoped.deleteDBClusterSnapshot(request ->
                            request.dbClusterSnapshotIdentifier(snapshotInCapitals)));
                    assertThrows(NeptuneException.class, () -> scoped.restoreDBClusterFromSnapshot(request ->
                            request.dbClusterIdentifier(target).snapshotIdentifier(snapshotInCapitals).engine("neptune")));
                    for (String arn : List.of(clusterInCapitals, snapshotInCapitals)) {
                        assertThrows(NeptuneException.class, () -> scoped.addTagsToResource(request ->
                                request.resourceName(arn).tags(tag)));
                        assertThrows(NeptuneException.class, () -> scoped.listTagsForResource(request ->
                                request.resourceName(arn)));
                    }
                }
                assertTrue(service.hasClusterSnapshot(snapshot));
                assertFalse(service.hasCluster(target));
                for (String arn : List.of(clusterArn, snapshotArn)) {
                    assertEquals(List.of(), admin.listTagsForResource(request -> request.resourceName(arn)).tagList());
                }
            } finally {
                if (service.hasClusterSnapshot(snapshot)) {
                    admin.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(snapshot));
                }
                for (String id : List.of(target, source)) {
                    if (service.hasCluster(id)) {
                        admin.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
                    }
                }
                iam.deleteAccessKey(request -> request.userName(user).accessKeyId(key.accessKeyId()));
                for (String name : iam.listUserPolicies(request -> request.userName(user)).policyNames()) {
                    iam.deleteUserPolicy(request -> request.userName(user).policyName(name));
                }
                iam.deleteUser(request -> request.userName(user));
            }
        }
    }

    /** A condition on {@code aws:ResourceTag} reads the tags Neptune keeps on a cluster, an instance and a snapshot. */
    @Test
    void aResourceIsCheckedWithItsTags() throws Exception {
        String prefix = "neptune-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String cluster = prefix + "-cluster";
        String instance = prefix + "-instance";
        String snapshot = prefix + "-snapshot";
        String user = prefix + "-user";
        StaticCredentialsProvider adminCredentials = credentials("000000000000", "test");
        Tag red = Tag.builder().key("team").value("red").build();
        try (NeptuneClient admin = client(adminCredentials);
             IamClient iam = IamClient.builder().endpointOverride(endpoint()).region(Region.US_EAST_1)
                     .credentialsProvider(adminCredentials).build()) {
            iam.createUser(request -> request.userName(user));
            AccessKey key = iam.createAccessKey(request -> request.userName(user)).accessKey();
            try {
                admin.createDBCluster(request -> request.dbClusterIdentifier(cluster).engine("neptune").tags(red));
                admin.createDBInstance(request -> request.dbInstanceIdentifier(instance).dbClusterIdentifier(cluster)
                        .engine("neptune").dbInstanceClass("db.r5.large").tags(red));
                admin.createDBClusterSnapshot(request -> request.dbClusterIdentifier(cluster)
                        .dbClusterSnapshotIdentifier(snapshot).tags(red));
                String document = JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17",
                        "Statement", List.of(Map.of("Effect", "Allow", "Action", "rds:*", "Resource", "*"),
                                Map.of("Effect", "Deny", "Action", "rds:*", "Resource", "*", "Condition",
                                        Map.of("StringEquals", Map.of("aws:ResourceTag/team", "red"))))));
                iam.putUserPolicy(request -> request.userName(user).policyName("snapshot").policyDocument(document));
                try (NeptuneClient scoped = client(credentials(key.accessKeyId(), key.secretAccessKey()))) {
                    denied(() -> scoped.deleteDBClusterSnapshot(request ->
                            request.dbClusterSnapshotIdentifier(snapshot)));
                    denied(() -> scoped.deleteDBInstance(request -> request.dbInstanceIdentifier(instance)));
                    denied(() -> scoped.deleteDBCluster(request ->
                            request.dbClusterIdentifier(cluster).skipFinalSnapshot(true)));
                    admin.removeTagsFromResource(request -> request.tagKeys("team").resourceName(
                            "arn:aws:rds:us-east-1:000000000000:db:" + instance));
                    scoped.deleteDBInstance(request -> request.dbInstanceIdentifier(instance));
                }
                assertTrue(service.hasClusterSnapshot(snapshot));
                assertTrue(service.hasCluster(cluster));
            } finally {
                if (service.hasClusterSnapshot(snapshot)) {
                    admin.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(snapshot));
                }
                if (service.hasInstance(instance)) {
                    admin.deleteDBInstance(request -> request.dbInstanceIdentifier(instance));
                }
                if (service.hasCluster(cluster)) {
                    admin.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true));
                }
                iam.deleteAccessKey(request -> request.userName(user).accessKeyId(key.accessKeyId()));
                for (String name : iam.listUserPolicies(request -> request.userName(user)).policyNames()) {
                    iam.deleteUserPolicy(request -> request.userName(user).policyName(name));
                }
                iam.deleteUser(request -> request.userName(user));
            }
        }
    }

    /** A name an older build kept with capitals is checked as the resource stored under it, which the name in lower case is not. */
    @Test
    void aNameWithCapitalsIsCheckedAsTheResourceStoredUnderIt() {
        String name = "Neptune-Stored-" + UUID.randomUUID().toString().substring(0, 8);
        String lowerCase = name.toLowerCase(Locale.ROOT);
        String snapshot = lowerCase + "-snapshot";
        int port = RestAssured.port;
        try (NeptuneClient admin = client(credentials("000000000000", "test"))) {
            String cluster = createAsAnOlderBuild(name);
            String iam = EnforcementFixtures.auth("000000000000", "us-east-1", "iam");
            EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(cleanup, port, iam, lowerCase);
            EnforcementFixtures.putUserPolicy(port, iam, lowerCase, "all-but-one", """
                    {"Version":"2012-10-17","Statement":[
                    {"Effect":"Allow","Action":"rds:*","Resource":"*"},
                    {"Effect":"Deny","Action":"rds:*","Resource":["%s","%s"]}]}
                    """.formatted(cluster, cluster.replace(":cluster:", ":db:")));
            try (NeptuneClient scoped = client(credentials(user.accessKeyId(), user.secretAccessKey()))) {
                denied(() -> scoped.describeDBClusters(request -> request.dbClusterIdentifier(name)));
                denied(() -> scoped.describeDBInstances(request -> request.dbInstanceIdentifier(name)));
                denied(() -> scoped.modifyDBCluster(request -> request.dbClusterIdentifier(name)
                        .backupRetentionPeriod(2)));
                denied(() -> scoped.deleteDBInstance(request -> request.dbInstanceIdentifier(name)));
                denied(() -> scoped.createDBClusterSnapshot(request -> request.dbClusterIdentifier(name)
                        .dbClusterSnapshotIdentifier(snapshot)));
                // In another letter case the name is the one in lower case, which no cluster has yet.
                for (String given : List.of(lowerCase, name.toUpperCase(Locale.ROOT))) {
                    assertEquals("DBClusterNotFoundFault", assertThrows(NeptuneException.class, () -> scoped
                            .createDBClusterSnapshot(request -> request.dbClusterIdentifier(given)
                                    .dbClusterSnapshotIdentifier(snapshot))).awsErrorDetails().errorCode());
                }
                assertFalse(service.hasClusterSnapshot(snapshot));

                String other = create(admin, lowerCase);
                assertEquals(List.of(other), scoped.describeDBClusters(request -> request
                        .dbClusterIdentifier(lowerCase)).dbClusters().stream().map(DBCluster::dbClusterArn).toList());
                assertEquals(List.of(lowerCase), scoped.describeDBInstances(request -> request
                        .dbInstanceIdentifier(lowerCase)).dbInstances().stream()
                        .map(DBInstance::dbInstanceIdentifier).toList());
                cleanup.register(() -> service.deleteDbClusterSnapshot(snapshot));
                assertEquals(lowerCase, scoped.createDBClusterSnapshot(request -> request
                        .dbClusterIdentifier(name.toUpperCase(Locale.ROOT)).dbClusterSnapshotIdentifier(snapshot))
                        .dbClusterSnapshot().dbClusterIdentifier());

                String denied = snapshot + "-denied";
                cleanup.register(() -> service.deleteDbClusterSnapshot(denied));
                admin.createDBClusterSnapshot(request -> request.dbClusterIdentifier(name)
                        .dbClusterSnapshotIdentifier(denied));
                assertEquals(List.of(snapshot), scoped.describeDBClusterSnapshots(request -> request
                        .dbClusterIdentifier(lowerCase)).dbClusterSnapshots().stream()
                        .map(DBClusterSnapshot::dbClusterSnapshotIdentifier).toList());
            }
        }
    }

    /** A cluster and an instance under the letters of the name; gives the cluster's ARN. */
    private String createAsAnOlderBuild(String name) {
        OlderBuildRecords.create("neptune", "000000000000", "us-east-1", "CreateDBCluster",
                "DBClusterIdentifier", name, "Engine", "neptune");
        cleanup.register(() -> service.deleteDbCluster(name));
        OlderBuildRecords.create("neptune", "000000000000", "us-east-1", "CreateDBInstance", "DBInstanceIdentifier",
                name, "DBClusterIdentifier", name, "Engine", "neptune", "DBInstanceClass", "db.r5.large");
        cleanup.register(() -> service.deleteDbInstance(name));
        return "arn:aws:rds:us-east-1:000000000000:cluster:" + name;
    }

    /** A cluster and an instance of the name; gives the cluster's ARN. */
    private String create(NeptuneClient admin, String name) {
        String arn = admin.createDBCluster(request -> request.dbClusterIdentifier(name).engine("neptune")).dbCluster()
                .dbClusterArn();
        cleanup.register(() -> service.deleteDbCluster(name));
        admin.createDBInstance(request -> request.dbInstanceIdentifier(name).dbClusterIdentifier(name)
                .engine("neptune").dbInstanceClass("db.r5.large"));
        cleanup.register(() -> service.deleteDbInstance(name));
        return arn;
    }

    private static void denied(Runnable request) {
        NeptuneException error = assertThrows(NeptuneException.class, request::run);
        assertEquals(403, error.statusCode());
        assertEquals("AccessDenied", error.awsErrorDetails().errorCode());
    }

    private static void policy(IamClient iam, String user, String action, String... resources) throws Exception {
        String document = JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17",
                "Statement", List.of(Map.of("Effect", "Allow", "Action", "rds:" + action, "Resource", resources))));
        iam.putUserPolicy(request -> request.userName(user).policyName("snapshot").policyDocument(document));
    }

    private static URI endpoint() {
        return URI.create("http://localhost:" + RestAssured.port);
    }

    private static StaticCredentialsProvider credentials(String accessKey, String secret) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secret));
    }

    private static NeptuneClient client(StaticCredentialsProvider credentials) {
        return NeptuneClient.builder().endpointOverride(endpoint()).region(Region.US_EAST_1)
                .credentialsProvider(credentials).build();
    }
}
