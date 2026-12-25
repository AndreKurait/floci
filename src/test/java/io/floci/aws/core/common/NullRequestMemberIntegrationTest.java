package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * A request's null member is a member left out, as AWS's protocols have a server read it (Smithy's protocol tests,
 * "Null structure values are dropped"), for the check of the request and for the service alike: it does not name the
 * resource that is called "null".
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class NullRequestMemberIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    /** An operation that deletes by name, the requests that make and show what it deletes, and that one's ARN. */
    enum Deletion {
        PARAMETER("ssm", "1.1", "AmazonSSM.", "parameter/null", "ssm:DeleteParameter",
                "PutParameter", "{\"Name\":\"null\",\"Type\":\"String\",\"Value\":\"kept\"}",
                "DeleteParameter", "{\"Name\":%s}", "GetParameter", "{\"Name\":\"null\"}", "kept"),
        SECRET("secretsmanager", "1.1", "secretsmanager.", "secret:null-*", "secretsmanager:DeleteSecret",
                "CreateSecret", "{\"Name\":\"null\",\"SecretString\":\"kept\"}",
                "DeleteSecret", "{\"SecretId\":%s,\"ForceDeleteWithoutRecovery\":true}",
                "GetSecretValue", "{\"SecretId\":\"null\"}", "kept"),
        LOG_GROUP("logs", "1.1", "Logs_20140328.", "log-group:null*", "logs:DeleteLogGroup",
                "CreateLogGroup", "{\"logGroupName\":\"null\"}",
                "DeleteLogGroup", "{\"logGroupName\":%s}",
                "DescribeLogGroups", "{\"logGroupNamePrefix\":\"null\"}", "log-group:null"),
        TABLE("dynamodb", "1.0", "DynamoDB_20120810.", "table/null", "dynamodb:DeleteTable",
                "CreateTable", "{\"TableName\":\"null\",\"BillingMode\":\"PAY_PER_REQUEST\",\"AttributeDefinitions\":"
                        + "[{\"AttributeName\":\"id\",\"AttributeType\":\"S\"}],\"KeySchema\":"
                        + "[{\"AttributeName\":\"id\",\"KeyType\":\"HASH\"}]}",
                "DeleteTable", "{\"TableName\":%s}", "DescribeTable", "{\"TableName\":\"null\"}", "table/null");

        private final String service;
        private final String version;
        private final String target;
        private final String resource;
        private final String action;
        private final String create;
        private final String createBody;
        private final String delete;
        private final String deleteBody;
        private final String show;
        private final String showBody;
        private final String shown;

        Deletion(String service, String version, String target, String resource, String action, String create,
                String createBody, String delete, String deleteBody, String show, String showBody, String shown) {
            this.service = service;
            this.version = version;
            this.target = target;
            this.resource = resource;
            this.action = action;
            this.create = create;
            this.createBody = createBody;
            this.delete = delete;
            this.deleteBody = deleteBody;
            this.show = show;
            this.showBody = showBody;
            this.shown = shown;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @EnumSource
    void aNullNameDoesNotNameTheResourceCalledNull(Deletion deletion) {
        int port = RestAssured.port;
        String user = EnforcementFixtures.uniqueName("null-member");
        String limited = EnforcementFixtures.createUser(cleanup, port, auth(ACCOUNT, "iam"), user).accessKeyId();
        EnforcementFixtures.putUserPolicy(port, auth(ACCOUNT, "iam"), user, "AllButTheOneNamedNull",
                policyOf(statement("Allow", "*", "*") + "," + statement("Deny", deletion.action,
                        "arn:aws:" + deletion.service + ":us-east-1:" + ACCOUNT + ":" + deletion.resource)));
        send(deletion, ACCOUNT, deletion.create, deletion.createBody).statusCode(200);
        try {
            send(deletion, limited, deletion.delete, deletion.deleteBody.formatted("\"null\""))
                    .statusCode(400).body(containsString("AccessDenied"));
            send(deletion, limited, deletion.delete, deletion.deleteBody.formatted("null")).statusCode(400);
            send(deletion, ACCOUNT, deletion.delete, deletion.deleteBody.formatted("null")).statusCode(400);
            send(deletion, ACCOUNT, deletion.show, deletion.showBody).statusCode(200)
                    .body(containsString(deletion.shown));
        } finally {
            send(deletion, ACCOUNT, deletion.delete, deletion.deleteBody.formatted("\"null\"")).statusCode(200);
        }
    }

    /** A null leaves a setting as it is, as leaving it out does: it is no empty value, and no return to a default. */
    @Test
    void aNullSettingOfAnUpdateLeavesTheSettingAsItIs() {
        String key = send("kms", "1.1", "TrentService.CreateKey", "{}").statusCode(200)
                .extract().path("KeyMetadata.Arn");
        String secret = EnforcementFixtures.uniqueName("null-setting");
        String named = "{\"SecretId\":\"" + secret + "\"";
        send("secretsmanager", "1.1", "secretsmanager.CreateSecret", "{\"Name\":\"" + secret + "\",\"KmsKeyId\":\"" + key
                + "\",\"Description\":\"described\",\"SecretString\":\"kept\"}").statusCode(200);
        try {
            String version = send("secretsmanager", "1.1", "secretsmanager.GetSecretValue", named + "}").statusCode(200)
                    .extract().path("VersionId");
            send("secretsmanager", "1.1", "secretsmanager.UpdateSecret", named + ",\"KmsKeyId\":null,"
                    + "\"Description\":null,\"SecretString\":null,\"SecretBinary\":null}").statusCode(200);
            send("secretsmanager", "1.1", "secretsmanager.DescribeSecret", named + "}").statusCode(200)
                    .body("KmsKeyId", equalTo(key)).body("Description", equalTo("described"));
            send("secretsmanager", "1.1", "secretsmanager.GetSecretValue", named + "}").statusCode(200)
                    .body("SecretString", equalTo("kept")).body("VersionId", equalTo(version));
        } finally {
            send("secretsmanager", "1.1", "secretsmanager.DeleteSecret",
                    named + ",\"ForceDeleteWithoutRecovery\":true}").statusCode(200);
        }
    }

    /** An expression that is null is none: the write has no condition, and the scan no filter. */
    @Test
    void aNullExpressionIsNone() {
        String table = EnforcementFixtures.uniqueName("null-expression");
        String named = "{\"TableName\":\"" + table + "\"";
        send("dynamodb", "1.0", "DynamoDB_20120810.CreateTable", named + ",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"id\",\"AttributeType\":\"S\"}],"
                + "\"KeySchema\":[{\"AttributeName\":\"id\",\"KeyType\":\"HASH\"}]}").statusCode(200);
        try {
            send("dynamodb", "1.0", "DynamoDB_20120810.PutItem", named + ",\"Item\":{\"id\":{\"S\":\"one\"}},"
                    + "\"ConditionExpression\":null}").statusCode(200);
            send("dynamodb", "1.0", "DynamoDB_20120810.Scan", named + ",\"FilterExpression\":null,\"IndexName\":null,"
                    + "\"ProjectionExpression\":null,\"Select\":null}").statusCode(200)
                    .body("Items.id.S", equalTo(List.of("one")));
        } finally {
            send("dynamodb", "1.0", "DynamoDB_20120810.DeleteTable", named + "}").statusCode(200);
        }
    }

    private static ValidatableResponse send(Deletion deletion, String accessKeyId, String operation, String body) {
        return send(accessKeyId, deletion.service, deletion.version, deletion.target + operation, body);
    }

    private static ValidatableResponse send(String service, String version, String target, String body) {
        return send(ACCOUNT, service, version, target, body);
    }

    private static ValidatableResponse send(String accessKeyId, String service, String version, String target,
                                            String body) {
        return given().header("Authorization", auth(accessKeyId, service))
                .header("X-Amz-Target", target)
                .contentType("application/x-amz-json-" + version)
                .body(body)
                .when().post("/")
                .then();
    }
}
