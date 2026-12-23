package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.Kind;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.SqsCfnProvisioner;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * A property whose template text does not change can still carry another value after an update: it
 * names a resource the update replaced, or an export. The provisioner is told it changed, so the
 * value that decides access (a key, a role) is written again instead of staying as it was.
 */
@QuarkusTest
class CloudFormationMovedValueIntegrationTest {

    private static final String KEY_ARN_PREFIX = "arn:aws:kms:us-east-1:000000000000:key/";

    @InjectSpy
    SqsCfnProvisioner sqsProvisioner;

    private CloudFormationClient cfn;
    private DynamoDbClient dynamoDb;
    private SqsClient sqs;
    private String templateBucket;
    private String suffix;
    private final List<String> stacks = new ArrayList<>();

    /** What one SQS provision call saw: the resource and the engine's statement of its changes. */
    private record Seen(String logicalId, boolean isUpdate, PropertyChanges changes) {
    }

    private final List<Seen> seen = new ArrayList<>();

    @BeforeEach
    void setUp() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1);
        suffix = Long.toString(System.nanoTime(), 36);
    }

    @AfterEach
    void cleanUp() {
        try {
            for (String stack : stacks.reversed()) {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        } finally {
            try {
                if (templateBucket != null) {
                    given().when().delete("/" + templateBucket + "/child.json");
                    given().when().delete("/" + templateBucket);
                }
            } finally {
                cfn.close();
                dynamoDb.close();
                sqs.close();
            }
        }
    }

    private String stack(String name) {
        String stack = name + "-" + suffix;
        stacks.add(stack);
        return stack;
    }

    private void record() {
        doAnswer(invocation -> {
            StackResource resource = invocation.getArgument(0);
            ProvisionContext ctx = invocation.getArgument(2);
            seen.add(new Seen(resource.getLogicalId() + "@" + ctx.stackName(), ctx.isUpdate(), ctx.changes()));
            return invocation.callRealMethod();
        }).when(sqsProvisioner).provision(any(StackResource.class), any(JsonNode.class), any(ProvisionContext.class));
    }

    private PropertyChanges lastUpdate(String logicalId, String stack) {
        return seen.reversed().stream()
                .filter(call -> call.isUpdate() && call.logicalId().equals(logicalId + "@" + stack))
                .findFirst().orElseThrow().changes();
    }

    private String redriveTemplate(String deadLetterQueueName) {
        return """
                {
                  "Resources": {
                    "Dlq": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%s"}},
                    "Main": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "QueueName": "main-%s",
                        "VisibilityTimeout": "30",
                        "RedrivePolicy": {
                          "deadLetterTargetArn": {"Fn::GetAtt": ["Dlq", "Arn"]},
                          "maxReceiveCount": 3
                        }
                      }
                    }
                  }
                }
                """.formatted(deadLetterQueueName, suffix);
    }

    @Test
    void aDependentOfAReplacedResourceReadsItsMovedPropertyAsChanged() {
        record();
        String stack = stack("moved-getatt");
        String queue = "dlq-" + suffix;
        CfnStackWaits.createStack(cfn, stack, redriveTemplate(queue + "-v1"), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(cfn, stack, redriveTemplate(queue + "-v2"), "UPDATE_COMPLETE");

        PropertyChanges main = lastUpdate("Main", stack);
        assertEquals(Kind.CHANGED, main.kindOf("RedrivePolicy"),
                "the same text, but the Arn it reads is the replacement's");
        assertEquals(Kind.UNCHANGED, main.kindOf("VisibilityTimeout"));
        assertEquals(Kind.UNCHANGED, main.kindOf("QueueName"));
    }

    private static final String EXPORTER_TEMPLATE = """
            {
              "Resources": {"Dlq": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "exp-%s"}}},
              "Outputs": {"DlqArn": {"Value": {"Fn::GetAtt": ["Dlq", "Arn"]}, "Export": {"Name": "%s"}}}
            }
            """;

    private static final String IMPORTER_TEMPLATE = """
            {
              "Resources": {
                "Main": {
                  "Type": "AWS::SQS::Queue",
                  "Properties": {
                    "QueueName": "imp-%s",
                    "DelaySeconds": "%s",
                    "RedrivePolicy": {
                      "deadLetterTargetArn": {"Fn::ImportValue": "%s"},
                      "maxReceiveCount": 3
                    }
                  }
                }
              }
            }
            """;

    @Test
    void anImportedValueThatStayedReadsAsUnchangedWhenTheResourceIsUpdatedForAnotherReason() {
        record();
        String exporter = stack("stayed-export");
        String importer = stack("stayed-import");
        String export = "dlq-arn-" + suffix;
        CfnStackWaits.createStack(cfn, exporter, EXPORTER_TEMPLATE.formatted(suffix, export), "CREATE_COMPLETE");
        CfnStackWaits.createStack(cfn, importer, IMPORTER_TEMPLATE.formatted(suffix, "0", export), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(cfn, importer, IMPORTER_TEMPLATE.formatted(suffix, "5", export), "UPDATE_COMPLETE");

        PropertyChanges main = lastUpdate("Main", importer);
        assertEquals(Kind.CHANGED, main.kindOf("DelaySeconds"));
        assertEquals(Kind.UNCHANGED, main.kindOf("RedrivePolicy"),
                "the export is the one the resource was last given, so nothing is asked of the service again");
        assertEquals(Kind.UNCHANGED, main.kindOf("QueueName"));
    }

    /**
     * The export an importer reads cannot move while it imports it (an update of the exporting stack that changes it
     * is refused), so a value that reads as another one is another export: the name is built from a parameter,
     * and the update gives the parameter another value.
     */
    private static final String SWITCHING_IMPORTER_TEMPLATE = """
            {
              "Parameters": {"Source": {"Type": "String", "Default": "%s"}},
              "Resources": {
                "Main": {
                  "Type": "AWS::SQS::Queue",
                  "Properties": {
                    "QueueName": "imp-%s",
                    "DelaySeconds": "%s",
                    "RedrivePolicy": {
                      "deadLetterTargetArn": {"Fn::ImportValue": {"Fn::Sub": "dlq-arn-%s-${Source}"}},
                      "maxReceiveCount": 3
                    }
                  }
                }
              }
            }
            """;

    @Test
    void anImportedValueThatNamesAnotherExportReadsAsChangedWhenTheResourceIsUpdatedForAnotherReason() {
        record();
        String first = stack("moved-export-a");
        String second = stack("moved-export-b");
        String importer = stack("moved-import");
        CfnStackWaits.createStack(cfn, first,
                EXPORTER_TEMPLATE.formatted(suffix + "-a", "dlq-arn-" + suffix + "-a"), "CREATE_COMPLETE");
        CfnStackWaits.createStack(cfn, second,
                EXPORTER_TEMPLATE.formatted(suffix + "-b", "dlq-arn-" + suffix + "-b"), "CREATE_COMPLETE");
        CfnStackWaits.createStack(cfn, importer,
                SWITCHING_IMPORTER_TEMPLATE.formatted("a", suffix, "0", suffix), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(cfn, importer,
                SWITCHING_IMPORTER_TEMPLATE.formatted("b", suffix, "5", suffix), "UPDATE_COMPLETE");

        PropertyChanges main = lastUpdate("Main", importer);
        assertEquals(Kind.CHANGED, main.kindOf("DelaySeconds"));
        assertEquals(Kind.CHANGED, main.kindOf("RedrivePolicy"),
                "the export it reads now names another queue than the one the resource was last given");
        assertEquals(Kind.UNCHANGED, main.kindOf("QueueName"));
    }

    private static String nestedDlqTemplate(String queueName) {
        return """
                {
                  "Resources": {"Dlq": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%s"}}},
                  "Outputs": {"DlqArn": {"Value": {"Fn::GetAtt": ["Dlq", "Arn"]}}}
                }
                """.formatted(queueName);
    }

    private String nestedParentTemplate() {
        return """
                {
                  "Resources": {
                    "Child": {
                      "Type": "AWS::CloudFormation::Stack",
                      "Properties": {"TemplateURL": "http://localhost/%s/child.json"}
                    },
                    "Main": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "QueueName": "main-%s",
                        "VisibilityTimeout": "30",
                        "RedrivePolicy": {
                          "deadLetterTargetArn": {"Fn::GetAtt": ["Child", "Outputs.DlqArn"]},
                          "maxReceiveCount": 3
                        }
                      }
                    }
                  }
                }
                """.formatted(templateBucket, suffix);
    }

    private void uploadChildTemplate(String queueName) {
        given().contentType("application/json").body(nestedDlqTemplate(queueName))
                .when().put("/" + templateBucket + "/child.json").then().statusCode(200);
    }

    @Test
    void aDependentOfANestedStackOutputReadsItAsChangedWhenTheOutputMoved() {
        record();
        String stack = stack("moved-nested");
        String queue = "nested-dlq-" + suffix;
        templateBucket = "moved-nested-templates-" + suffix;
        given().when().put("/" + templateBucket).then().statusCode(200);
        uploadChildTemplate(queue + "-v1");
        CfnStackWaits.createStack(cfn, stack, nestedParentTemplate(), "CREATE_COMPLETE");

        uploadChildTemplate(queue + "-v2");
        CfnStackWaits.updateStack(cfn, stack, nestedParentTemplate(), "UPDATE_COMPLETE");

        PropertyChanges main = lastUpdate("Main", stack);
        assertEquals(Kind.CHANGED, main.kindOf("RedrivePolicy"),
                "the same text, but the nested stack's output is the replacement's");
        assertEquals(Kind.UNCHANGED, main.kindOf("VisibilityTimeout"));
        assertEquals(Kind.UNCHANGED, main.kindOf("QueueName"));
        String url = sqs.getQueueUrl(r -> r.queueName("main-" + suffix)).queueUrl();
        String redrive = sqs.getQueueAttributes(r -> r.queueUrl(url).attributeNames(QueueAttributeName.REDRIVE_POLICY))
                .attributes().get(QueueAttributeName.REDRIVE_POLICY);
        assertTrue(redrive.contains(queue + "-v2"), "the queue still redrives to " + redrive);
    }

    private static String tableTemplate(String keyParameterName) {
        return """
                {
                  "Resources": {
                    "KeyName": {
                      "Type": "AWS::SSM::Parameter",
                      "Properties": {"Name": "%s", "Type": "String", "Value": "x"}
                    },
                    "Orders": {
                      "Type": "AWS::DynamoDB::Table",
                      "Properties": {
                        "BillingMode": "PAY_PER_REQUEST",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "SSESpecification": {
                          "SSEEnabled": true,
                          "SSEType": "KMS",
                          "KMSMasterKeyId": {"Fn::Sub": "%s${KeyName}"}
                        }
                      }
                    }
                  }
                }
                """.formatted(keyParameterName, KEY_ARN_PREFIX);
    }

    @Test
    void aTableEncryptionKeyFollowsAReplacedResourceItsIdComesFrom() {
        String stack = stack("moved-key");
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        CfnStackWaits.createStack(cfn, stack, tableTemplate(first), "CREATE_COMPLETE");
        String table = CfnStackTestSupport.physicalId(cfn, stack, "Orders");
        assertEquals(KEY_ARN_PREFIX + first,
                dynamoDb.describeTable(r -> r.tableName(table)).table().sseDescription().kmsMasterKeyArn());

        CfnStackWaits.updateStack(cfn, stack, tableTemplate(second), "UPDATE_COMPLETE");

        String key = dynamoDb.describeTable(r -> r.tableName(table)).table().sseDescription().kmsMasterKeyArn();
        assertNotEquals(KEY_ARN_PREFIX + first, key, "the table still encrypts with the key it was created with");
        assertEquals(KEY_ARN_PREFIX + second, key);
    }
}
