package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EventSourceFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code AWS::Lambda::EventSourceMapping} to the sources Floci takes, keeps and returns without polling them. */
@QuarkusTest
class CloudFormationUnpolledEventSourceMappingIntegrationTest {

    private static final String ACCOUNT = "741681430002";
    private static final Region REGION = Region.US_EAST_1;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private CloudFormationClient client;
    private String stack;

    @BeforeEach
    void prepare() {
        client = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION, endpoint);
        cleanup.register(client::close);
        stack = "cfn-unpolled-" + suffix();
        cleanup.register(() -> CfnStackWaits.deleteStack(client, stack));
    }

    @Test
    void aStackMapsAnMskClusterAndTakesItsSchemaRegistryAway() {
        String source = """
                "EventSourceArn": "%s", "Topics": ["orders"], "StartingPosition": "LATEST"
                """.formatted(EventSourceFixtures.createCluster(cleanup, ACCOUNT, REGION.id(), stack));
        create(source + """
                , "ProvisionedPollerConfig": {"MinimumPollers": 1},
                "AmazonManagedKafkaEventSourceConfig": {"ConsumerGroupId": "orders-group", "SchemaRegistryConfig": {
                  "SchemaRegistryURI": "arn:aws:glue:us-east-1:%s:registry/r", "EventRecordFormat": "JSON",
                  "SchemaValidationConfigs": [{"Attribute": "KEY"}]}}
                """.formatted(ACCOUNT));
        JsonPath mapping = mapping();
        assertEquals("orders-group", mapping.getString("AmazonManagedKafkaEventSourceConfig.ConsumerGroupId"));
        assertEquals("JSON",
                mapping.getString("AmazonManagedKafkaEventSourceConfig.SchemaRegistryConfig.EventRecordFormat"));

        update(source + ", \"AmazonManagedKafkaEventSourceConfig\": {\"ConsumerGroupId\": \"another\"}",
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString("ConsumerGroupId cannot be updated"));

        update(source, "UPDATE_COMPLETE");
        assertEquals(Map.of("ConsumerGroupId", "orders-group"),
                mapping().getMap("AmazonManagedKafkaEventSourceConfig"));
        assertNull(mapping().get("ProvisionedPollerConfig"));
    }

    @Test
    void aStackMapsASelfManagedKafkaClusterByTheTemplatesNameForItsBrokers() {
        String source = """
                "SelfManagedEventSource": {"Endpoints": {"KafkaBootstrapServers": ["broker-1.example.com:9092"]}},
                "Topics": ["orders"], "SelfManagedKafkaEventSourceConfig": {"ConsumptionMode": "Queue"}
                """;
        create(source);
        assertEquals(List.of("broker-1.example.com:9092"),
                mapping().getList("SelfManagedEventSource.Endpoints.KAFKA_BOOTSTRAP_SERVERS"));

        update(source + ", \"BatchSize\": 50", "UPDATE_COMPLETE");
        assertEquals(50, mapping().getInt("BatchSize"));
        assertEquals("Queue", mapping().getString("SelfManagedKafkaEventSourceConfig.ConsumptionMode"));
        assertEquals(0, mapping().getInt("MaximumRetryAttempts"));
    }

    @Test
    void aStackMapsADocumentDbClusterAndGoesBackToAllItsCollections() {
        String source = """
                "EventSourceArn": "arn:aws:rds:us-east-1:%s:cluster:docs", "StartingPosition": "LATEST"
                """.formatted(ACCOUNT);
        create(source + """
                , "DocumentDBEventSourceConfig": {"DatabaseName": "shop", "CollectionName": "orders",
                  "FullDocument": "UpdateLookup"}""");
        assertEquals(Map.of("DatabaseName", "shop", "CollectionName", "orders", "FullDocument", "UpdateLookup"),
                mapping().getMap("DocumentDBEventSourceConfig"));

        update(source + ", \"DocumentDBEventSourceConfig\": {\"DatabaseName\": \"shop\"}", "UPDATE_COMPLETE");
        assertEquals(Map.of("DatabaseName", "shop", "FullDocument", "Default"),
                mapping().getMap("DocumentDBEventSourceConfig"));
    }

    @Test
    void aStackMapsAnAmazonMqBrokerAndChangesItsQueueInPlace() {
        String source = "\"EventSourceArn\": \""
                + EventSourceFixtures.createBroker(cleanup, ACCOUNT, REGION.id(), stack) + "\"";
        create(source + ", \"Queues\": [\"orders\"]");
        String uuid = mapping().getString("UUID");
        assertEquals(List.of("orders"), mapping().getList("Queues"));

        update(source + ", \"Queues\": [\"returns\"]", "UPDATE_COMPLETE");
        assertEquals(List.of("returns"), mapping().getList("Queues"));
        assertEquals(uuid, mapping().getString("UUID"));
    }

    @Test
    void aStackThatMapsABrokerThatDoesNotExistIsRolledBack() {
        String source = "\"EventSourceArn\": \"arn:aws:mq:us-east-1:" + ACCOUNT + ":broker:shop:b-1234\"";

        CfnStackWaits.createStack(client, stack, template(source + ", \"Queues\": [\"orders\"]"),
                "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString("The broker resource: eventSourceArn you requested does not exist."));
    }

    private void create(String properties) {
        CfnStackWaits.createStack(client, stack, template(properties), "CREATE_COMPLETE");
    }

    private void update(String properties, String status) {
        CfnStackWaits.updateStack(client, stack, template(properties), status);
    }

    private String template(String properties) {
        return """
                {"Resources": {
                  "Fn": {"Type": "AWS::Lambda::Function", "Properties": {
                    "FunctionName": "%1$s", "Runtime": "nodejs22.x", "Handler": "index.handler",
                    "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                    "Code": {"ZipFile": "exports.handler = async () => 'ok';"}}},
                  "Role": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s",
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                      "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}}},
                  "Mapping": {"Type": "AWS::Lambda::EventSourceMapping", "Properties": {
                    "FunctionName": {"Ref": "Fn"}, %2$s}}}}
                """.formatted(stack, properties);
    }

    private JsonPath mapping() {
        return given()
                .header("Authorization", auth(ACCOUNT, REGION.id(), "lambda"))
                .queryParam("FunctionName", stack)
            .when()
                .get("/2015-03-31/event-source-mappings")
            .then()
                .statusCode(200)
            .extract().jsonPath().setRootPath("EventSourceMappings[0]");
    }
}
