package io.floci.aws.services.glue;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.ConnectionType;
import software.amazon.awssdk.services.glue.model.TableOptimizerConfiguration;
import software.amazon.awssdk.services.glue.model.TableOptimizerType;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a caller and the role of a table optimizer need. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class GlueTableOptimizerIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final TableOptimizerType TYPE = TableOptimizerType.COMPACTION;
    private static final String GLUE_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"glue.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aRequestNeedsItsActionTheRoleAndTheConnectionAndTheRoleReadsTheTable() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String database = "optimized_" + suffix;
        String user = "optimizer-user-" + suffix;
        String own = "arn:aws:glue:us-east-1:" + ACCOUNT + ":";
        String catalog = own + "catalog";
        String databaseArn = own + "database/" + database;
        String tableArn = own + "table/" + database + "/events";
        String reads = policyOf(statement("Allow", "glue:GetTable", tableArn));
        String role = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", "optimizer-" + suffix,
                GLUE_TRUST, reads);
        String untrusting = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                "optimizer-other-" + suffix, reads);
        String unable = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                "optimizer-unable-" + suffix, GLUE_TRUST, policyOf(statement("Allow", "glue:GetTable", catalog)));
        String passes = statement("Allow", "iam:PassRole", "arn:aws:iam::" + ACCOUNT + ":role/optimizer-*");
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(ACCOUNT, "iam"), user);
        try (GlueClient root = AwsTestClients.create(GlueClient.builder(), ACCOUNT, Region.US_EAST_1);
                GlueClient caller = AwsTestClients.create(GlueClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1)) {
            root.createDatabase(request -> request.databaseInput(input -> input.name(database)));
            cleanup.register(() -> deleteDatabase(database));
            root.createTable(request -> request.databaseName(database).tableInput(input -> input.name("events")
                    .parameters(Map.of("table_type", "ICEBERG"))));
            root.createConnection(request -> request.connectionInput(input -> input.name("vpc-" + suffix)
                    .connectionType(ConnectionType.NETWORK).connectionProperties(Map.of())));
            cleanup.register(() -> deleteConnection("vpc-" + suffix));

            List<String> on = List.of(catalog, databaseArn, tableArn);
            String creates = allowed("glue:CreateTableOptimizer", on);
            allow(user, statement("Allow", "glue:GetTableOptimizer", "*"), passes);
            refused("glue:CreateTableOptimizer", () -> create(caller, database, plain(role)));
            allow(user, creates);
            refused("iam:PassRole", () -> create(caller, database, plain(role)));
            allow(user, creates, passes);
            TableOptimizerConfiguration connected = plain(role).toBuilder()
                    .vpcConfiguration(vpc -> vpc.glueConnectionName("vpc-" + suffix)).build();
            refused("glue:PassConnection", () -> create(caller, database, connected));
            refused("does not have the correct trust policies", () -> create(caller, database, plain(untrusting)));
            refused("does not have the proper IAM permissions", () -> create(caller, database, plain(unable)));
            create(caller, database, plain(role));

            String updates = allowed("glue:UpdateTableOptimizer", on);
            refused("glue:UpdateTableOptimizer", () -> update(caller, database, plain(role)));
            allow(user, updates, passes);
            refused("glue:PassConnection", () -> update(caller, database, connected));
            allow(user, updates, passes, statement("Allow", "glue:PassConnection", own + "connection/vpc-" + suffix));
            update(caller, database, connected);
            assertEquals(connected, root.getTableOptimizer(request -> request.catalogId(ACCOUNT)
                    .databaseName(database).tableName("events").type(TYPE)).tableOptimizer().configuration());

            refused("glue:GetTableOptimizer", () -> caller.getTableOptimizer(request -> request.catalogId(ACCOUNT)
                    .databaseName(database).tableName("events").type(TYPE)));
            refused("glue:ListTableOptimizerRuns", () -> caller.listTableOptimizerRuns(request -> request
                    .catalogId(ACCOUNT).databaseName(database).tableName("events").type(TYPE)));
            allow(user, statement("Allow", "glue:BatchGetTableOptimizer", "*"),
                    statement("Deny", "glue:BatchGetTableOptimizer", tableArn));
            refused("glue:BatchGetTableOptimizer", () -> batch(caller, database));
            allow(user, allowed("glue:BatchGetTableOptimizer", on));
            assertEquals(1, batch(caller, database));
            refused("glue:DeleteTableOptimizer", () -> delete(caller, database));
            allow(user, allowed("glue:DeleteTableOptimizer", on));
            delete(caller, database);
        }
    }

    private static TableOptimizerConfiguration plain(String role) {
        return TableOptimizerConfiguration.builder().roleArn(role).enabled(true).build();
    }

    private static void create(GlueClient glue, String database, TableOptimizerConfiguration configuration) {
        glue.createTableOptimizer(request -> request.catalogId(ACCOUNT).databaseName(database).tableName("events")
                .type(TYPE).tableOptimizerConfiguration(configuration));
    }

    private static void update(GlueClient glue, String database, TableOptimizerConfiguration configuration) {
        glue.updateTableOptimizer(request -> request.catalogId(ACCOUNT).databaseName(database).tableName("events")
                .type(TYPE).tableOptimizerConfiguration(configuration));
    }

    private static int batch(GlueClient glue, String database) {
        return glue.batchGetTableOptimizer(request -> request.entries(entry -> entry.databaseName(database)
                .tableName("events").type(TYPE))).tableOptimizers().size();
    }

    private static void delete(GlueClient glue, String database) {
        glue.deleteTableOptimizer(request -> request.catalogId(ACCOUNT).databaseName(database).tableName("events")
                .type(TYPE));
    }

    private static void deleteDatabase(String database) {
        try (GlueClient root = AwsTestClients.create(GlueClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            root.deleteDatabase(request -> request.name(database));
        }
    }

    private static void deleteConnection(String connection) {
        try (GlueClient root = AwsTestClients.create(GlueClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            root.deleteConnection(request -> request.connectionName(connection));
        }
    }

    private static String allowed(String action, List<String> resources) {
        return resources.stream().map(resource -> statement("Allow", action, resource))
                .collect(Collectors.joining(","));
    }

    private static void allow(String user, String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "p",
                policyOf(String.join(",", statements)));
    }

    private static void refused(String part, Runnable call) {
        AwsServiceException refused = assertAwsError("AccessDeniedException", 400, call::run);
        assertTrue(refused.awsErrorDetails().errorMessage().contains(part), refused::getMessage);
    }
}
