package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.TableOptimizerType;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Who may make, change and delete a table's optimizer by a stack. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationGlueTableOptimizerIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "glue:CreateTableOptimizer";
    private static final String UPDATE = "glue:UpdateTableOptimizer";
    private static final String DELETE = "glue:DeleteTableOptimizer";
    private static final String PASS_CONNECTION = "glue:PassConnection";
    private static final String TRUST_GLUE = TRUST_EC2.replace("ec2.", "glue.");

    @Test
    void aStackNeedsWhatTheRequestsNeed() {
        String table = "arn:aws:glue:us-east-1:" + account + ":table/lake/events";
        String role = EnforcementFixtures.createRole(cleanup, port(), account, "/", "optimizer-" + suffix, TRUST_GLUE,
                policyOf(statement("Allow", "glue:GetTable", table)));
        String passes = statement("Allow", "iam:PassRole", role);
        String connects = statement("Allow", PASS_CONNECTION,
                "arn:aws:glue:us-east-1:" + account + ":connection/lake-vpc");
        try (GlueClient glue = AwsTestClients.create(GlueClient.builder(), account, Region.US_EAST_1)) {
            glue.createDatabase(request -> request.databaseInput(input -> input.name("lake")));
            cleanup.register(this::deleteDatabase);
            glue.createTable(request -> request.databaseName("lake").tableInput(input -> input.name("events")
                    .parameters(Map.of("table_type", "ICEBERG"))));
            glue.createConnection(request -> request.connectionInput(input -> input.name("lake-vpc")
                    .connectionType("NETWORK").connectionProperties(Map.of())));

            refused(caller(STACKS_ONLY, allow(UPDATE, DELETE), passes, connects), role, CREATE);
            refused(caller(STACKS_ONLY, allow(CREATE, DELETE), connects), role, "iam:PassRole");
            refused(caller(STACKS_ONLY, allow(CREATE, DELETE), passes), role, PASS_CONNECTION);
            deploy("CreateStack", caller(STACKS_ONLY, allow(CREATE), passes, connects), optimizer(role, true),
                    "CREATE_COMPLETE");

            deploy("UpdateStack", caller(STACKS_ONLY, allow(CREATE, DELETE), passes, connects),
                    optimizer(role, false), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(stackEvents(), containsString("is not authorized to perform: " + UPDATE));
            assertEquals(true, enabled(glue));
            deploy("UpdateStack", caller(STACKS_ONLY, allow(UPDATE), passes, connects), optimizer(role, false),
                    "UPDATE_COMPLETE");
            assertEquals(false, enabled(glue));
            deleteStack(caller(STACKS_ONLY, allow(DELETE)));
        }
    }

    private void refused(Map<String, String> caller, String role, String action) {
        assertCreateRefused(caller, optimizer(role, true), action, "on resource: ");
        deleteStack(root);
    }

    private Boolean enabled(GlueClient glue) {
        return glue.getTableOptimizer(request -> request.catalogId(account).databaseName("lake").tableName("events")
                .type(TableOptimizerType.COMPACTION)).tableOptimizer().configuration().enabled();
    }

    private void deleteDatabase() {
        try (GlueClient glue = AwsTestClients.create(GlueClient.builder(), account, Region.US_EAST_1)) {
            glue.deleteDatabase(request -> request.name("lake"));
        }
    }

    private String optimizer(String role, boolean enabled) {
        return resource("AWS::Glue::TableOptimizer", """
                "CatalogId":"%s","DatabaseName":"lake","TableName":"events","Type":"compaction",
                "TableOptimizerConfiguration":{"RoleArn":"%s","Enabled":%s,
                  "VpcConfiguration":{"GlueConnectionName":"lake-vpc"}}""".formatted(account, role, enabled));
    }
}
