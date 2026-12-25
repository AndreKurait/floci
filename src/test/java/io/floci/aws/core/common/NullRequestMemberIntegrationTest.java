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

    /** An update that gives a number or a flag null, the requests that make and show what it updates, and what stays. */
    enum Setting {
        DESIRED_COUNT("ecs", "1.1", "AmazonEC2ContainerServiceV20141113.",
                "{\"cluster\":\"%1$s\",\"serviceName\":\"%1$s\",\"taskDefinition\":\"%1$s\",\"desiredCount\":2}",
                "CreateService", "UpdateService", "{\"cluster\":\"%1$s\",\"service\":\"%1$s\",\"desiredCount\":null}",
                "DescribeServices", "{\"cluster\":\"%1$s\",\"services\":[\"%1$s\"]}", "services[0].desiredCount", 2,
                "DeleteService", "{\"cluster\":\"%1$s\",\"service\":\"%1$s\",\"force\":true}"),
        BUILD_TIMEOUT("codebuild", "1.1", "CodeBuild_20161006.",
                "{\"name\":\"%1$s\",\"source\":{\"type\":\"NO_SOURCE\"},\"artifacts\":{\"type\":\"NO_ARTIFACTS\"},"
                        + "\"environment\":{\"type\":\"LINUX_CONTAINER\",\"image\":\"aws/codebuild/standard:7.0\","
                        + "\"computeType\":\"BUILD_GENERAL1_SMALL\"},\"timeoutInMinutes\":25,"
                        + "\"serviceRole\":\"arn:aws:iam::000000000000:role/codebuild-role\"}",
                "CreateProject", "UpdateProject", "{\"name\":\"%1$s\",\"timeoutInMinutes\":null}",
                "BatchGetProjects", "{\"names\":[\"%1$s\"]}", "projects[0].timeoutInMinutes", 25,
                "DeleteProject", "{\"name\":\"%1$s\"}"),
        ON_DEMAND_LIMIT("dynamodb", "1.0", "DynamoDB_20120810.",
                "{\"TableName\":\"%1$s\",\"BillingMode\":\"PAY_PER_REQUEST\","
                        + "\"OnDemandThroughput\":{\"MaxReadRequestUnits\":5,\"MaxWriteRequestUnits\":6},"
                        + "\"AttributeDefinitions\":[{\"AttributeName\":\"id\",\"AttributeType\":\"S\"}],"
                        + "\"KeySchema\":[{\"AttributeName\":\"id\",\"KeyType\":\"HASH\"}]}",
                "CreateTable", "UpdateTable", "{\"TableName\":\"%1$s\",\"OnDemandThroughput\":{"
                        + "\"MaxReadRequestUnits\":null,\"MaxWriteRequestUnits\":7}}",
                "DescribeTable", "{\"TableName\":\"%1$s\"}", "Table.OnDemandThroughput.MaxReadRequestUnits", 5,
                "DeleteTable", "{\"TableName\":\"%1$s\"}");

        private final String service;
        private final String version;
        private final String target;
        private final String createBody;
        private final String create;
        private final String update;
        private final String updateBody;
        private final String show;
        private final String showBody;
        private final String shown;
        private final Object kept;
        private final String delete;
        private final String deleteBody;

        Setting(String service, String version, String target, String createBody, String create, String update,
                String updateBody, String show, String showBody, String shown, Object kept, String delete,
                String deleteBody) {
            this.service = service;
            this.version = version;
            this.target = target;
            this.createBody = createBody;
            this.create = create;
            this.update = update;
            this.updateBody = updateBody;
            this.show = show;
            this.showBody = showBody;
            this.shown = shown;
            this.kept = kept;
            this.delete = delete;
            this.deleteBody = deleteBody;
        }

        ValidatableResponse send(String operation, String body, String name) {
            return NullRequestMemberIntegrationTest.send(service, version, target + operation, body.formatted(name));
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

    /** A number or a flag that is null is one left out: it is neither 0 nor false. */
    @ParameterizedTest
    @EnumSource
    void aNullNumberOrFlagOfAnUpdateLeavesTheSettingAsItIs(Setting setting) {
        String name = EnforcementFixtures.uniqueName("null-number");
        if (setting == Setting.DESIRED_COUNT) {
            setting.send("CreateCluster", "{\"clusterName\":\"%s\"}", name).statusCode(200);
            cleanup.register(() -> setting.send("DeleteCluster", "{\"cluster\":\"%s\"}", name).statusCode(200));
            setting.send("RegisterTaskDefinition", "{\"family\":\"%s\",\"containerDefinitions\":[{\"name\":\"web\","
                    + "\"image\":\"nginx\",\"memory\":128}]}", name).statusCode(200);
        }
        setting.send(setting.create, setting.createBody, name).statusCode(200);
        cleanup.register(() -> setting.send(setting.delete, setting.deleteBody, name).statusCode(200));
        setting.send(setting.update, setting.updateBody, name).statusCode(200);
        setting.send(setting.show, setting.showBody, name).statusCode(200).body(setting.shown, equalTo(setting.kept));
    }

    /** A condition whose Exists is null compares its value, as one without Exists does. */
    @Test
    void aNullExistsOfAConditionIsNone() {
        String named = "{\"TableName\":\"" + EnforcementFixtures.uniqueName("null-exists") + "\"";
        send("dynamodb", "1.0", "DynamoDB_20120810.CreateTable", named + ",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"id\",\"AttributeType\":\"S\"}],"
                + "\"KeySchema\":[{\"AttributeName\":\"id\",\"KeyType\":\"HASH\"}]}").statusCode(200);
        cleanup.register(() -> send("dynamodb", "1.0", "DynamoDB_20120810.DeleteTable", named + "}").statusCode(200));
        String item = named + ",\"Item\":{\"id\":{\"S\":\"one\"},\"state\":{\"S\":\"new\"}}";
        send("dynamodb", "1.0", "DynamoDB_20120810.PutItem", item + "}").statusCode(200);
        String conditional = item + ",\"Expected\":{\"state\":{\"Exists\":null,\"Value\":{\"S\":\"%s\"}}}}";
        send("dynamodb", "1.0", "DynamoDB_20120810.PutItem", conditional.formatted("old")).statusCode(400)
                .body(containsString("ConditionalCheckFailedException"));
        send("dynamodb", "1.0", "DynamoDB_20120810.PutItem", conditional.formatted("new")).statusCode(200);
    }

    /** A null end of a time range is no end: every event is read, not those up to 1970. */
    @Test
    void aNullTimeOfALogReadIsNone() {
        String named = "{\"logGroupName\":\"" + EnforcementFixtures.uniqueName("null-time") + "\"";
        send("logs", "1.1", "Logs_20140328.CreateLogGroup", named + "}").statusCode(200);
        cleanup.register(() -> send("logs", "1.1", "Logs_20140328.DeleteLogGroup", named + "}").statusCode(200));
        send("logs", "1.1", "Logs_20140328.CreateLogStream", named + ",\"logStreamName\":\"s\"}").statusCode(200);
        send("logs", "1.1", "Logs_20140328.PutLogEvents", named + ",\"logStreamName\":\"s\",\"logEvents\":["
                + "{\"timestamp\":" + System.currentTimeMillis() + ",\"message\":\"written\"}]}").statusCode(200);
        for (String read : List.of("GetLogEvents", "FilterLogEvents")) {
            send("logs", "1.1", "Logs_20140328." + read, named + ("GetLogEvents".equals(read)
                    ? ",\"logStreamName\":\"s\"" : "") + ",\"startTime\":null,\"endTime\":null}").statusCode(200)
                    .body("events.message", equalTo(List.of("written")));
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
