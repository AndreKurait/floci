package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * Provisions an {@code AWS::RedshiftServerless::Namespace} and its
 * {@code AWS::RedshiftServerless::Workgroup} through a stack. An unmapped type is stubbed as
 * CREATE_COMPLETE with a fake ARN, so the assertions that matter are the exact {@code Fn::GetAtt}
 * keys and that what they return is what the Redshift Serverless API serves.
 */
@QuarkusTest
class RedshiftServerlessCfnIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261003/us-east-1/cloudformation/aws4_request";
    private static final String RS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261003/us-east-1/redshift-serverless/aws4_request";
    private static final String STACK = "redshift-serverless-cfn-it";
    private static final String NAMESPACE = "rs-cfn-it-ns";
    private static final String WORKGROUP = "rs-cfn-it-wg";

    private static final String TEMPLATE = """
        {
          "Parameters": {"Capacity": {"Type": "Number"}},
          "Resources": {
            "Ns": {
              "Type": "AWS::RedshiftServerless::Namespace",
              "Properties": {
                "NamespaceName": "%s",
                "AdminUsername": "admin",
                "ManageAdminPassword": true,
                "DbName": "analytics",
                "LogExports": ["userlog"],
                "Tags": [{"Key": "env", "Value": "dev"}]
              }
            },
            "Wg": {
              "Type": "AWS::RedshiftServerless::Workgroup",
              "Properties": {
                "WorkgroupName": "%s",
                "NamespaceName": {"Ref": "Ns"},
                "BaseCapacity": {"Ref": "Capacity"},
                "PubliclyAccessible": true
              }
            }
          },
          "Outputs": {
            "NsRef": {"Value": {"Ref": "Ns"}},
            "NsArn": {"Value": {"Fn::GetAtt": ["Ns", "Namespace.NamespaceArn"]}},
            "NsId": {"Value": {"Fn::GetAtt": ["Ns", "Namespace.NamespaceId"]}},
            "NsDb": {"Value": {"Fn::GetAtt": ["Ns", "Namespace.DbName"]}},
            "NsStatus": {"Value": {"Fn::GetAtt": ["Ns", "Namespace.Status"]}},
            "WgRef": {"Value": {"Ref": "Wg"}},
            "WgArn": {"Value": {"Fn::GetAtt": ["Wg", "Workgroup.WorkgroupArn"]}},
            "WgId": {"Value": {"Fn::GetAtt": ["Wg", "Workgroup.WorkgroupId"]}},
            "WgNamespace": {"Value": {"Fn::GetAtt": ["Wg", "Workgroup.NamespaceName"]}},
            "WgAddress": {"Value": {"Fn::GetAtt": ["Wg", "Workgroup.Endpoint.Address"]}},
            "WgPort": {"Value": {"Fn::GetAtt": ["Wg", "Workgroup.Endpoint.Port"]}},
            "WgBase": {"Value": {"Fn::GetAtt": ["Wg", "Workgroup.BaseCapacity"]}},
            "WgStatus": {"Value": {"Fn::GetAtt": ["Wg", "Workgroup.Status"]}}
          }
        }
        """.formatted(NAMESPACE, WORKGROUP);

    private static final String SETTINGS_TEMPLATE = """
        {
          "Resources": {
            "Ns": {
              "Type": "AWS::RedshiftServerless::Namespace",
              "Properties": {
                "NamespaceName": "%s",
                "AdminUsername": "admin",
                "AdminUserPassword": "Secret123",
                "SnapshotCopyConfigurations": [
                  {"DestinationRegion": "%s", "SnapshotRetentionPeriod": %d}
                ],
                "NamespaceResourcePolicy": {
                  "Version": "2012-10-17",
                  "Statement": [{
                    "Effect": "Allow",
                    "Principal": {"AWS": "arn:aws:iam::123456789012:root"},
                    "Action": "redshift:CreateInboundIntegration"
                  }]
                },
                "FinalSnapshotName": "%s",
                "FinalSnapshotRetentionPeriod": 5
              }
            }
          }
        }
        """;

    private static final String WORKGROUP_TEMPLATE = """
        {
          "Resources": {
            "Wg": {
              "Type": "AWS::RedshiftServerless::Workgroup",
              "Properties": {"WorkgroupName": "%s", "NamespaceName": "%s"}
            }
          }
        }
        """;

    private static final String RESTORE_TEMPLATE = """
        {
          "Resources": {
            "Wg": {
              "Type": "AWS::RedshiftServerless::Workgroup",
              "Properties": {
                "WorkgroupName": "%s",
                "NamespaceName": "%s",
                "BaseCapacity": %d,
                "SnapshotName": "%s"
              }
            }
          }
        }
        """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /**
     * The metadata behaviour under test needs no PostgreSQL container, so the runtime is replaced:
     * these tests then run without Docker, and the real container and proxy are exercised by
     * {@code RedshiftServerlessRuntimeDockerNightlyIntegrationTest}.
     */
    @InjectMock
    RedshiftServerlessRuntime runtime;

    @Inject
    RedshiftServerlessService serverless;

    @Inject
    SecretsManagerService secrets;

    @BeforeEach
    void stubRuntime() {
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class, mock -> {
            when(mock.generatePassword()).thenReturn("Generated123");
            when(mock.start(any(String.class), any(String.class), any(String.class), any(String.class),
                    any(String.class), any(String.class), any(Endpoint.class), anyBoolean(), any(), any()))
                    .thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 55432));
        });
    }

    @Test
    void failedStackUpdateRestoresManagedCredentialsAndOriginalSecret() {
        cloudFormation("CreateStack", "32");
        describeStacks("CREATE_COMPLETE");
        Namespace original = serverless.getNamespace(NAMESPACE, "us-east-1");
        String arn = original.getAdminPasswordSecretArn();
        Secret originalSecret = secrets.describeSecret(arn, "us-east-1");
        String originalVersion = originalSecret.getCurrentVersionId();
        String originalValue = secrets.getSecretValue(arn, null, null, "us-east-1").getSecretString();
        try {
            String update = TEMPLATE.replace("\"ManageAdminPassword\": true",
                    "\"ManageAdminPassword\": false, \"AdminUserPassword\": \"Changed123!\"");
            given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                    .formParam("Action", "UpdateStack").formParam("StackName", STACK)
                    .formParam("TemplateBody", update)
                    .formParam("Parameters.member.1.ParameterKey", "Capacity")
                    .formParam("Parameters.member.1.ParameterValue", "0")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(STACK, "UPDATE_ROLLBACK_COMPLETE");

            Namespace restored = serverless.getNamespace(NAMESPACE, "us-east-1");
            assertEquals(arn, restored.getAdminPasswordSecretArn());
            assertEquals(original.getAdminUserPassword(), restored.getAdminUserPassword());
            assertEquals(originalVersion, secrets.describeSecret(arn, "us-east-1").getCurrentVersionId());
            assertEquals(originalValue, secrets.getSecretValue(arn, null, null, "us-east-1").getSecretString());
        } finally {
            cloudFormation("DeleteStack", null);
            CfnStackWaits.awaitStackDeleted(STACK);
        }
    }

    /** The password and the secret that manages it are written by one request, so they go back together. */
    @Test
    void theRollbackOfAPasswordEndsTheSecretThatManagesItSince() {
        String stack = "redshift-serverless-cfn-managed-since-it";
        String namespace = "rs-cfn-managed-since-ns";
        String template = """
                {"Resources": {
                  "Ns": {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {"NamespaceName": "%s",
                    "AdminUsername": "admin", "AdminUserPassword": "%s"}},
                  "Later": {"Type": "AWS::SQS::Queue", "DependsOn": "Ns", "Properties": {"VisibilityTimeout": %d}}}}""";
        submit(stack, "CreateStack", template.formatted(namespace, "Secret123", 30));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");
        try {
            given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                    .formParam("Action", "UpdateStack").formParam("StackName", stack)
                    .formParam("TemplateBody", template.formatted(namespace, "Changed123", 99999))
                    .formParam("DisableRollback", "true")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stack, "UPDATE_FAILED");
            assertEquals("Changed123", serverless.getNamespace(namespace, "us-east-1").getAdminUserPassword());
            call("UpdateNamespace", "{\"namespaceName\":\"" + namespace + "\",\"manageAdminPassword\":true}")
                    .statusCode(200);
            String secret = serverless.getNamespace(namespace, "us-east-1").getAdminPasswordSecretArn();
            assertEquals(secret, secrets.describeSecret(secret, "us-east-1").getArn());

            submit(stack, "RollbackStack", null);
            CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE");

            Namespace restored = serverless.getNamespace(namespace, "us-east-1");
            assertEquals("Secret123", restored.getAdminUserPassword());
            assertNull(restored.getAdminPasswordSecretArn());
            assertThrows(AwsException.class, () -> secrets.describeSecret(secret, "us-east-1"));
        } finally {
            submit(stack, "DeleteStack", null);
            CfnStackWaits.awaitStackDeleted(stack);
        }
    }

    @Test
    void createUpdateAndDeleteANamespaceAndWorkgroup() {
        cloudFormation("CreateStack", "32");
        String created = describeStacks("CREATE_COMPLETE");

        assertEquals(NAMESPACE, outputValue(created, "NsRef"));
        assertEquals(WORKGROUP, outputValue(created, "WgRef"));
        assertEquals("analytics", outputValue(created, "NsDb"));
        assertEquals("AVAILABLE", outputValue(created, "NsStatus"));
        String secretArn = serverless.getNamespace(NAMESPACE, "us-east-1").getAdminPasswordSecretArn();
        assertTrue(secretArn.startsWith("arn:aws:secretsmanager:"));
        assertEquals("AVAILABLE", outputValue(created, "WgStatus"));
        assertEquals(NAMESPACE, outputValue(created, "WgNamespace"));
        assertEquals("32", outputValue(created, "WgBase"));
        assertTrue(outputValue(created, "WgArn").contains(":workgroup/" + outputValue(created, "WgId")),
                "GetAtt must be the ARN of the workgroup, not the 'Workgroup.WorkgroupArn' literal");
        assertNotEquals("Wg.Workgroup.Endpoint.Address", outputValue(created, "WgAddress"));
        assertTrue(Integer.parseInt(outputValue(created, "WgPort")) > 0);

        call("GetNamespace", "{\"namespaceName\":\"" + NAMESPACE + "\"}")
                .statusCode(200)
                .body("namespace.namespaceArn", equalTo(outputValue(created, "NsArn")))
                .body("namespace.namespaceId", equalTo(outputValue(created, "NsId")))
                .body("namespace.adminPasswordSecretArn", equalTo(secretArn))
                .body("namespace.logExports", hasItem("userlog"));
        call("GetWorkgroup", "{\"workgroupName\":\"" + WORKGROUP + "\"}")
                .statusCode(200)
                .body("workgroup.workgroupArn", equalTo(outputValue(created, "WgArn")))
                .body("workgroup.baseCapacity", equalTo(32))
                .body("workgroup.publiclyAccessible", equalTo(true))
                .body("workgroup.endpoint.address", equalTo(outputValue(created, "WgAddress")));

        cloudFormation("UpdateStack", "64");
        String updated = describeStacks("UPDATE_COMPLETE");

        // The capacity changes on the same workgroup; nothing is replaced.
        assertEquals(outputValue(created, "WgId"), outputValue(updated, "WgId"));
        assertEquals("64", outputValue(updated, "WgBase"));
        call("GetWorkgroup", "{\"workgroupName\":\"" + WORKGROUP + "\"}")
                .statusCode(200)
                .body("workgroup.baseCapacity", equalTo(64));

        cloudFormation("DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(STACK);

        // The workgroup is deleted before the namespace, which would otherwise be refused.
        call("GetWorkgroup", "{\"workgroupName\":\"" + WORKGROUP + "\"}").statusCode(400);
        call("GetNamespace", "{\"namespaceName\":\"" + NAMESPACE + "\"}").statusCode(400);
    }

    @Test
    void aNamespaceStackAppliesItsCopyConfigurationPolicyAndFinalSnapshot() {
        // Catches: SnapshotCopyConfigurations, NamespaceResourcePolicy and FinalSnapshotName accepted by the stack
        // and never reaching the namespace.
        String stack = "redshift-serverless-cfn-settings-it";
        String namespace = "rs-cfn-settings-ns";
        String finalSnapshot = "rs-cfn-settings-final";
        String template = SETTINGS_TEMPLATE.formatted(namespace, "us-west-2", 7, finalSnapshot);
        submit(stack, "CreateStack", template);
        CfnStackWaits.StackState created = CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
        assertEquals("CREATE_COMPLETE", created.status(), created.reason());

        call("ListSnapshotCopyConfigurations", "{\"namespaceName\":\"" + namespace + "\"}")
                .statusCode(200)
                .body("snapshotCopyConfigurations.size()", equalTo(1))
                .body("snapshotCopyConfigurations[0].destinationRegion", equalTo("us-west-2"))
                .body("snapshotCopyConfigurations[0].snapshotRetentionPeriod", equalTo(7));
        assertTrue(serverless.getNamespace(namespace, "us-east-1").getResourcePolicy()
                .contains("redshift:CreateInboundIntegration"));

        submit(stack, "UpdateStack", SETTINGS_TEMPLATE.formatted(namespace, "eu-west-1", 3, finalSnapshot));
        CfnStackWaits.StackState updated = CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
        assertEquals("UPDATE_COMPLETE", updated.status(), updated.reason());
        call("ListSnapshotCopyConfigurations", "{\"namespaceName\":\"" + namespace + "\"}")
                .statusCode(200)
                .body("snapshotCopyConfigurations.size()", equalTo(1))
                .body("snapshotCopyConfigurations[0].destinationRegion", equalTo("eu-west-1"))
                .body("snapshotCopyConfigurations[0].snapshotRetentionPeriod", equalTo(3));

        submit(stack, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(stack);
        call("GetNamespace", "{\"namespaceName\":\"" + namespace + "\"}").statusCode(400);
        call("GetSnapshot", "{\"snapshotName\":\"" + finalSnapshot + "\"}")
                .statusCode(200)
                .body("snapshot.namespaceName", equalTo(namespace));
        call("DeleteSnapshot", "{\"snapshotName\":\"" + finalSnapshot + "\"}").statusCode(200);
    }

    @Test
    void theStacksOfANamespaceAndItsWorkgroupEndInEitherOrderAndTheFinalSnapshotHasTheData() throws IOException {
        String namespace = "rs-cfn-data-ns";
        String finalSnapshot = "rs-cfn-data-final";
        List<Path> saved = new ArrayList<>();
        doAnswer(call -> {
            Path data = call.getArgument(5);
            saved.add(data);
            Files.createDirectories(data.getParent());
            return Files.writeString(data, "CREATE TABLE people (id int);");
        }).when(runtime).saveDatabase(any(), any(), any(), any(), any(), any());
        submit("rs-cfn-data-ns-it", "CreateStack", SETTINGS_TEMPLATE.formatted(namespace, "us-west-2", 7,
                finalSnapshot));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal("rs-cfn-data-ns-it", CFN_AUTH).status());
        submit("rs-cfn-data-wg-it", "CreateStack", WORKGROUP_TEMPLATE.formatted("rs-cfn-data-wg", namespace));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal("rs-cfn-data-wg-it", CFN_AUTH).status());

        submit("rs-cfn-data-ns-it", "DeleteStack", null);
        assertEquals("DELETE_FAILED", CfnStackWaits.awaitTerminal("rs-cfn-data-ns-it", CFN_AUTH).status());
        submit("rs-cfn-data-wg-it", "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted("rs-cfn-data-wg-it");
        assertTrue(Files.exists(saved.getFirst()));
        submit("rs-cfn-data-ns-it", "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted("rs-cfn-data-ns-it");
        assertFalse(Files.exists(saved.getFirst()));

        Path dump = Path.of(serverless.getSnapshot(finalSnapshot, "us-east-1").getSqlDump());
        assertEquals("CREATE TABLE people (id int);", Files.readString(dump));
        call("DeleteSnapshot", "{\"snapshotName\":\"" + finalSnapshot + "\"}").statusCode(200);
        assertFalse(Files.exists(dump));
    }

    @Test
    void aWorkgroupStackRestoresItsNamespaceFromItsSnapshotOnlyWhenTheSnapshotChanges() {
        // Catches: SnapshotName accepted by the stack and never restored, or restored again by every update.
        String stack = "redshift-serverless-cfn-restore-it";
        String namespace = "rs-cfn-restore-ns";
        String workgroup = "rs-cfn-restore-wg";
        String first = "rs-cfn-restore-first";
        String second = "rs-cfn-restore-second";
        call("CreateNamespace", "{\"namespaceName\":\"" + namespace
                + "\",\"adminUsername\":\"original-admin\",\"adminUserPassword\":\"Secret123\"}").statusCode(200);
        try {
            call("CreateSnapshot", "{\"namespaceName\":\"" + namespace + "\",\"snapshotName\":\"" + first + "\"}")
                    .statusCode(200);
            renameAdmin(namespace, "second-admin");
            call("CreateSnapshot", "{\"namespaceName\":\"" + namespace + "\",\"snapshotName\":\"" + second + "\"}")
                    .statusCode(200);
            renameAdmin(namespace, "changed-admin");

            submit(stack, "CreateStack", RESTORE_TEMPLATE.formatted(workgroup, namespace, 32, first));
            CfnStackWaits.StackState created = CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
            assertEquals("CREATE_COMPLETE", created.status(), created.reason());
            assertEquals("original-admin", serverless.getNamespace(namespace, "us-east-1").getAdminUsername());

            renameAdmin(namespace, "changed-again");
            submit(stack, "UpdateStack", RESTORE_TEMPLATE.formatted(workgroup, namespace, 64, first));
            CfnStackWaits.StackState unchanged = CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
            assertEquals("UPDATE_COMPLETE", unchanged.status(), unchanged.reason());
            assertEquals("changed-again", serverless.getNamespace(namespace, "us-east-1").getAdminUsername());

            submit(stack, "UpdateStack", RESTORE_TEMPLATE.formatted(workgroup, namespace, 64, second));
            CfnStackWaits.StackState changed = CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
            assertEquals("UPDATE_COMPLETE", changed.status(), changed.reason());
            assertEquals("second-admin", serverless.getNamespace(namespace, "us-east-1").getAdminUsername());
        } finally {
            submit(stack, "DeleteStack", null);
            CfnStackWaits.awaitStackDeleted(stack);
            call("DeleteSnapshot", "{\"snapshotName\":\"" + first + "\"}");
            call("DeleteSnapshot", "{\"snapshotName\":\"" + second + "\"}");
            call("DeleteNamespace", "{\"namespaceName\":\"" + namespace + "\"}");
        }
        call("GetWorkgroup", "{\"workgroupName\":\"" + workgroup + "\"}").statusCode(400);
    }

    private static void renameAdmin(String namespace, String adminUsername) {
        call("UpdateNamespace", "{\"namespaceName\":\"" + namespace + "\",\"adminUsername\":\""
                + adminUsername + "\",\"adminUserPassword\":\"Changed123\"}").statusCode(200);
    }

    private static void submit(String stack, String action, String template) {
        RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stack);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        request.when().post("/").then().statusCode(200);
    }

    private static void cloudFormation(String action, String capacity) {
        RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", STACK);
        if (!"DeleteStack".equals(action)) {
            request.formParam("TemplateBody", TEMPLATE);
            request.formParam("Parameters.member.1.ParameterKey", "Capacity");
            request.formParam("Parameters.member.1.ParameterValue", capacity);
        }
        request.when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String expectedStatus) {
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(STACK, CFN_AUTH);
        assertEquals(expectedStatus, state.status(), state.reason());
        return given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", STACK)
                .when().post("/").then().statusCode(200)
                .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
                .extract().asString();
    }

    private static String outputValue(String xml, String key) {
        Map<String, String> outputs = XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
        return outputs.get(key);
    }

    private static ValidatableResponse call(String action, String body) {
        return given()
                .header("X-Amz-Target", "RedshiftServerless." + action)
                .header("Authorization", RS_AUTH)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when()
                .post("/")
                .then();
    }
}
