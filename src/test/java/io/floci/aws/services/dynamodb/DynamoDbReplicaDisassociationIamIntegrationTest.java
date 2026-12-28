package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import static io.floci.aws.testing.DynamoDbTableFixtures.createKeyedTable;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

/**
 * An UpdateTable that disassociates a replica needs {@code dynamodb:DisassociateTableReplica} beside its own action, as
 * the developer guide says ("you need both dynamodb:UpdateTable and dynamodb:DisassociateTableReplica on the replica's
 * table ARN"); one changing the protection from it needs its own alone.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbReplicaDisassociationIamIntegrationTest {

    private static final String ACCOUNT = "731000000226";
    private static final String UPDATE = "dynamodb:UpdateTable";
    private static final String DISASSOCIATE = "dynamodb:DisassociateTableReplica";
    private static final String PROTECTION_OFF = "\"DisassociationProtectionEnabled\":false";
    private static final String APART = "\"ReplicaUpdates\":[{\"Disassociate\":{\"RegionName\":\"us-east-1\","
            + "\"DisassociationMode\":\"WAIT_FOR_REPLICATION\"}}]";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDisassociationNeedsItsActionOnTheTableBesideUpdateTable() {
        String table = uniqueName("apart");
        String arn = globalTable(table);
        String user = uniqueName("apart-user");
        String accessKey = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user)
                .accessKeyId();

        policy(user, statement("Allow", UPDATE, arn));
        update(accessKey, table, PROTECTION_OFF).statusCode(200);
        refused(accessKey, table, arn);
        policy(user, statement("Allow", UPDATE, arn), statement("Allow", DISASSOCIATE, arn + "-other"));
        refused(accessKey, table, arn);
        policy(user, statement("Allow", "dynamodb:*", "*"), statement("Deny", DISASSOCIATE, arn));
        refused(accessKey, table, arn);
        // Its action alone does not stand in for UpdateTable.
        policy(user, statement("Allow", DISASSOCIATE, arn));
        update(accessKey, table, APART).statusCode(400)
                .body(containsString("is not authorized to perform: " + UPDATE + " on resource: "));
        // A Disassociate that names no Region is none the check could be missed by.
        policy(user, statement("Allow", UPDATE, arn));
        update(accessKey, table, "\"ReplicaUpdates\":[{\"Disassociate\":\"us-east-1\"}]").statusCode(400);
        call(ACCOUNT, "DescribeTable", table, "").body("Table.Replicas.RegionName", hasItem("us-east-2"));

        policy(user, statement("Allow", UPDATE, arn), statement("Allow", DISASSOCIATE, arn));
        update(accessKey, table, APART).statusCode(200);
        call(ACCOUNT, "DescribeTable", table, "").statusCode(200).body(not(containsString("us-east-2")));
    }

    private String globalTable(String table) {
        try (DynamoDbClient root = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String arn = createKeyedTable(root, table);
            cleanup.register(() -> call(ACCOUNT, "DeleteTable", table, ""));
            update(ACCOUNT, table, "\"ReplicaUpdates\":[{\"Create\":{\"RegionName\":\"us-east-2\"}}]").statusCode(200);
            return arn;
        }
    }

    private static void refused(String accessKey, String table, String arn) {
        update(accessKey, table, APART).statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString("is not authorized to perform: " + DISASSOCIATE + " on resource: "))
                .body(containsString(arn));
    }

    private static void policy(String user, String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "update",
                policyOf(String.join(",", statements)));
    }

    private static ValidatableResponse update(String accessKey, String table, String members) {
        return call(accessKey, "UpdateTable", table, "," + members);
    }

    private static ValidatableResponse call(String accessKey, String operation, String table, String members) {
        return given().contentType("application/x-amz-json-1.0")
                .header("Authorization", auth(accessKey, "dynamodb"))
                .header("X-Amz-Target", "DynamoDB_20120810." + operation)
                .body("{\"TableName\":\"" + table + "\"" + members + "}")
                .when().post("/").then();
    }
}
