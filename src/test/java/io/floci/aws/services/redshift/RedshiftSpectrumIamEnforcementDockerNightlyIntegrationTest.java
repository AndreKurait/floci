package io.floci.aws.services.redshift;

import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.spectrum.SpectrumCatalog;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.SidecarIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.redshift.RedshiftConnections.waitForConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redshift Spectrum reads an external table as the cluster's IAM role under IAM enforcement, with S3's own
 * {@code enforce-auth} off: floci-duck's S3 requests sign as the role's session, so the role's policies decide each
 * of them, including the {@code kms:Decrypt} an SSE-KMS object needs, which S3 checks as it reads the object.
 */
@QuarkusTest
@TestProfile(SidecarIamEnforcementProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftSpectrumIamEnforcementDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    /** What the statements of these tests need of Glue as the role, so that only its other permissions decide them. */
    private static final String GLUE_STATEMENT = """
            {"Effect":"Allow","Action":["glue:GetDatabase","glue:CreateTable","glue:GetTable"],"Resource":"*"}""";

    @Inject
    RedshiftService redshiftService;

    @Inject
    IamService iamService;

    @Inject
    GlueService glueService;

    @Inject
    SpectrumCatalog spectrumCatalog;

    private final List<String> roles = new ArrayList<>();
    private final List<String[]> objects = new ArrayList<>();
    private String clusterId;
    private String bucket;
    private String glueDatabase;
    private S3Client s3;

    @BeforeAll
    static void requireDocker() throws ClassNotFoundException {
        SidecarContainersProfile.requireDocker();
        Class.forName("org.postgresql.Driver");
    }

    @AfterEach
    void cleanUp() {
        if (clusterId != null) {
            redshiftService.deleteCluster(clusterId);
        }
        if (s3 != null) {
            for (String[] object : objects) {
                s3.deleteObject(request -> request.bucket(object[0]).key(object[1]));
            }
            if (bucket != null) {
                s3.deleteBucket(request -> request.bucket(bucket));
            }
            s3.close();
        }
        if (glueDatabase != null) {
            glueService.deleteDatabase(glueDatabase);
        }
        for (String role : roles) {
            iamService.deleteRolePolicy(role, "Access");
            iamService.deleteRole(role);
        }
        spectrumCatalog.clear();
    }

    @Test
    @Timeout(120)
    void aRoleReadsAnSseKmsExternalTableOnlyWithItsOwnKmsDecrypt() throws SQLException {
        String keyArn;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", "test", Region.US_EAST_1)) {
            keyArn = kms.createKey(request -> { }).keyMetadata().arn();
        }
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", "test", Region.US_EAST_1);
        bucket = "spectrum-iam-kms-" + System.nanoTime();
        s3.createBucket(request -> request.bucket(bucket));
        putObject("events/part-1.csv", "id,name\n1,Alice\n2,Bob\n", keyArn);
        String role = createRole("SpectrumKmsRole" + System.nanoTime(), """
                {"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket"],"Resource":"*"}""");
        Cluster cluster = createCluster(role);

        try (Connection connection = waitForConnection(cluster, "admin", "Secret123");
             Statement statement = connection.createStatement()) {
            createEventsTable(statement, role);
            SQLException refused = assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT id, name FROM analytics.events"));
            assertEquals("42501", refused.getSQLState());

            putPolicy(roleName(role), """
                    {"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket"],"Resource":"*"},
                    {"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s"}""".formatted(keyArn));
            assertAliceAndBob(statement);
        }
    }

    @Test
    @Timeout(120)
    void aRoleWithoutGetObjectIsRefusedAndOneWithItReads() throws SQLException {
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", "test", Region.US_EAST_1);
        bucket = "spectrum-iam-get-" + System.nanoTime();
        s3.createBucket(request -> request.bucket(bucket));
        putObject("events/part-1.csv", "id,name\n1,Alice\n2,Bob\n", null);
        String role = createRole("SpectrumListOnlyRole" + System.nanoTime(), """
                {"Effect":"Allow","Action":"s3:ListBucket","Resource":"*"}""");
        Cluster cluster = createCluster(role);

        try (Connection connection = waitForConnection(cluster, "admin", "Secret123");
             Statement statement = connection.createStatement()) {
            createEventsTable(statement, role);
            SQLException refused = assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT id, name FROM analytics.events"));
            assertEquals("42501", refused.getSQLState());

            putPolicy(roleName(role), """
                    {"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket"],"Resource":"*"}""");
            assertAliceAndBob(statement);
        }
    }

    private void putObject(String key, String body, String keyArn) {
        s3.putObject(request -> {
            request.bucket(bucket).key(key).contentType("text/csv");
            if (keyArn != null) {
                request.serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(keyArn);
            }
        }, RequestBody.fromString(body));
        objects.add(new String[]{bucket, key});
    }

    private String createRole(String name, String statements) {
        iamService.createRole(name, "/", TRUST_POLICY, null, 0, null);
        roles.add(name);
        putPolicy(name, statements);
        return "arn:aws:iam::" + ACCOUNT + ":role/" + name;
    }

    private void putPolicy(String name, String statements) {
        iamService.putRolePolicy(name, "Access",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + GLUE_STATEMENT + "," + statements + "]}");
    }

    private static String roleName(String roleArn) {
        return roleArn.substring(roleArn.lastIndexOf('/') + 1);
    }

    private Cluster createCluster(String roleArn) {
        clusterId = "it-spectrum-iam-" + System.nanoTime();
        return redshiftService.createCluster(clusterId, "dc2.large", "admin", "Secret123",
                null, List.of(), List.of(roleArn));
    }

    private void createEventsTable(Statement statement, String roleArn) throws SQLException {
        glueDatabase = "spectrum_iam_" + System.nanoTime();
        Database database = new Database();
        database.setName(glueDatabase);
        glueService.createDatabase(database);
        statement.execute("CREATE EXTERNAL SCHEMA analytics FROM DATA CATALOG DATABASE '" + glueDatabase
                + "' IAM_ROLE '" + roleArn + "'");
        statement.execute("CREATE EXTERNAL TABLE analytics.events (id INTEGER, name VARCHAR) "
                + "STORED AS TEXTFILE LOCATION 's3://" + bucket + "/events/' "
                + "TBLPROPERTIES ('skip.header.line.count'='1')");
    }

    private static void assertAliceAndBob(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT id, name FROM analytics.events ORDER BY id")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt("id"));
            assertEquals("Alice", rows.getString("name"));
            assertTrue(rows.next());
            assertEquals(2, rows.getInt("id"));
            assertEquals("Bob", rows.getString("name"));
            assertFalse(rows.next());
        }
    }
}
