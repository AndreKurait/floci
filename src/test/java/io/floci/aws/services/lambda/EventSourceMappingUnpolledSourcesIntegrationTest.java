package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EventSourceFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.io.IOException;
import java.net.URI;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

/** Event source mappings to the sources Floci takes, keeps and returns without polling them. */
@QuarkusTest
class EventSourceMappingUnpolledSourcesIntegrationTest {

    private static final String ACCOUNT = "741681430001";
    private static final String REGION = "eu-west-2";
    private static final String MAPPINGS = "/2015-03-31/event-source-mappings";
    private static final String MSK = "arn:aws:kafka:" + REGION + ":" + ACCOUNT + ":cluster/orders/abcd1234-5678-2";
    private static final String SELF_MANAGED = """
            "SelfManagedEventSource": {"Endpoints": {"KAFKA_BOOTSTRAP_SERVERS": ["broker-1.example.com:9092"]}},
            "Topics": ["orders"]""";
    private static final String REGISTRY = """
            {"SchemaRegistryURI": "https://registry.example.com:8081", "EventRecordFormat": "JSON",
             "SchemaValidationConfigs": [{"Attribute": "VALUE"}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private String functionName;

    @BeforeEach
    void createFunction() throws IOException {
        LambdaClient client = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.of(REGION), endpoint);
        cleanup.register(client::close);
        functionName = "esm-unpolled-" + suffix();
        LambdaFunctionUrlFixtures.createFunction(client, functionName, ACCOUNT, Region.of(REGION), endpoint, cleanup);
    }

    // ─────────── Amazon MSK ───────────

    @Test
    void anMskClusterIsMappedWithItsConsumerGroupAndSchemaRegistry() {
        String cluster = cluster();
        String uuid = create("""
                "EventSourceArn": "%s", "Topics": ["orders"], "StartingPosition": "AT_TIMESTAMP",
                "StartingPositionTimestamp": 1787036486,
                "SourceAccessConfigurations": [{"Type": "SASL_SCRAM_512_AUTH",
                  "URI": "arn:aws:secretsmanager:eu-west-2:%s:secret:s"}],
                "ProvisionedPollerConfig": {"MinimumPollers": 1},
                "AmazonManagedKafkaEventSourceConfig": {"ConsumerGroupId": "orders-group", "SchemaRegistryConfig": %s}
                """.formatted(cluster, ACCOUNT, REGISTRY))
            .statusCode(202)
            .body("EventSourceArn", equalTo(cluster))
            .body("BatchSize", equalTo(100))
            .body("Topics", contains("orders"))
            .body("StartingPosition", equalTo("AT_TIMESTAMP"))
            .body("SourceAccessConfigurations[0].Type", equalTo("SASL_SCRAM_512_AUTH"))
            .body("AmazonManagedKafkaEventSourceConfig.ConsumerGroupId", equalTo("orders-group"))
            .body("AmazonManagedKafkaEventSourceConfig.SchemaRegistryConfig.EventRecordFormat", equalTo("JSON"))
            .body("$", not(hasKey("SelfManagedEventSource")))
            .extract().path("UUID");

        update(uuid, "{\"ProvisionedPollerConfig\": {}}")
            .statusCode(400)
            .body("message", startsWith("SchemaRegistryConfig is only available for Provisioned Mode."));
        update(uuid, """
                {"ProvisionedPollerConfig": {}, "AmazonManagedKafkaEventSourceConfig": {"SchemaRegistryConfig": {}}}""")
            .statusCode(202);
        update(uuid, "{\"AmazonManagedKafkaEventSourceConfig\": {\"ConsumerGroupId\": \"another\"}}")
            .statusCode(400);
        read(uuid)
            .body("$", not(hasKey("ProvisionedPollerConfig")))
            .body("AmazonManagedKafkaEventSourceConfig.ConsumerGroupId", equalTo("orders-group"))
            .body("AmazonManagedKafkaEventSourceConfig", not(hasKey("SchemaRegistryConfig")));

        request().when().delete(MAPPINGS + "/" + uuid).then().statusCode(202);
        request().when().get(MAPPINGS + "/" + uuid).then().statusCode(404);
    }

    @Test
    void anMskMappingWithoutAConsumerGroupIsGivenItsOwn() {
        ValidatableResponse created = create("\"EventSourceArn\": \"" + cluster() + "\", \"Topics\": [\"orders\"]")
            .statusCode(202);

        String uuid = created.extract().path("UUID");
        created.body("AmazonManagedKafkaEventSourceConfig.ConsumerGroupId", equalTo(uuid));
        read(uuid).body("AmazonManagedKafkaEventSourceConfig.ConsumerGroupId", equalTo(uuid));
    }

    @Test
    void anMskClusterNeedsATopicAndNothingElseTakesOne() {
        create("\"EventSourceArn\": \"" + MSK + "\"")
            .statusCode(400)
            .body("message", equalTo("Topics is required for Amazon MSK event sources"));
        create("\"EventSourceArn\": \"arn:aws:sqs:eu-west-2:" + ACCOUNT + ":q\", \"Topics\": [\"orders\"]")
            .statusCode(400)
            .body("message", equalTo("Cannot specify both EventSourceArn and SelfManagedEventSource/Topics"));
        create("\"EventSourceArn\": \"" + MSK.replace(":cluster/", ":topic/") + "\", \"Topics\": [\"orders\"]")
            .statusCode(400)
            .body("message", startsWith("Unrecognized event source."));
    }

    @Test
    void anMskClusterThatDoesNotExistIsNotMapped() {
        create("\"EventSourceArn\": \"" + MSK + "\", \"Topics\": [\"orders\"]")
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo("The cluster resource: " + MSK + " you requested does not exist."));
        assertNothingMapped();
    }

    // ─────────── Self-managed Apache Kafka ───────────

    @Test
    void aSelfManagedClusterIsMappedInQueueMode() {
        String uuid = create(SELF_MANAGED + """
                , "SelfManagedKafkaEventSourceConfig": {"ConsumptionMode": "Queue"}""")
            .statusCode(202)
            .body("SelfManagedKafkaEventSourceConfig.ConsumptionMode", equalTo("Queue"))
            .body("MaximumRetryAttempts", equalTo(0))
            .extract().path("UUID");

        update(uuid, "{\"MaximumBatchingWindowInSeconds\": 5}")
            .statusCode(400)
            .body("message", equalTo("MaximumBatchingWindowInSeconds is not supported when ConsumptionMode is Queue"));
        update(uuid, "{\"SelfManagedKafkaEventSourceConfig\": {\"ConsumptionMode\": \"Stream\"}}")
            .statusCode(400);
        update(uuid, "{\"MaximumRetryAttempts\": 3}").statusCode(202);
        read(uuid)
            .body("SelfManagedKafkaEventSourceConfig.ConsumptionMode", equalTo("Queue"))
            .body("SelfManagedKafkaEventSourceConfig.ConsumerGroupId", equalTo(uuid))
            .body("MaximumRetryAttempts", equalTo(3));

        create(SELF_MANAGED + """
                , "StartingPosition": "LATEST", "SelfManagedKafkaEventSourceConfig": {"ConsumptionMode": "Queue"}""")
            .statusCode(400)
            .body("message", equalTo("StartingPosition is not supported when ConsumptionMode is Queue"));
    }

    @Test
    void aSelfManagedClusterIsMappedWithItsConsumerGroupAndSchemaRegistry() {
        create(SELF_MANAGED + """
                , "StartingPosition": "LATEST", "ProvisionedPollerConfig": {"MinimumPollers": 1},
                "SelfManagedKafkaEventSourceConfig": {"ConsumerGroupId": "orders-group", "SchemaRegistryConfig": %s}
                """.formatted(REGISTRY))
            .statusCode(202)
            .body("SelfManagedKafkaEventSourceConfig.ConsumerGroupId", equalTo("orders-group"))
            .body("SelfManagedKafkaEventSourceConfig.SchemaRegistryConfig.SchemaValidationConfigs.Attribute",
                    contains("VALUE"))
            .body("SelfManagedKafkaEventSourceConfig", not(hasKey("ConsumptionMode")))
            .body("$", not(hasKey("AmazonManagedKafkaEventSourceConfig")));
        create(SELF_MANAGED + ", \"AmazonManagedKafkaEventSourceConfig\": {}").statusCode(400);
    }

    @Test
    void aSecondMappingOfASelfManagedTopicIsRefusedUntilTheFirstIsDeleted() {
        String first = create(SELF_MANAGED).statusCode(202).extract().path("UUID");

        create(SELF_MANAGED + ", \"BatchSize\": 5")
            .statusCode(409)
            .body("__type", equalTo("ResourceConflictException"))
            .body("message", equalTo("An event source mapping with event source (\"broker-1.example.com:9092\"), "
                    + "function (\"arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:" + functionName
                    + "\"), topics (\"orders\") already exists. Please update or delete the existing mapping with "
                    + "UUID " + first));

        request().when().delete(MAPPINGS + "/" + first).then().statusCode(202);
        create(SELF_MANAGED).statusCode(202);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            """
            "Topics": ["returns"],
            "SelfManagedEventSource": {"Endpoints": {"KAFKA_BOOTSTRAP_SERVERS": ["broker-1.example.com:9092"]}}""",
            """
            "Topics": ["orders"],
            "SelfManagedEventSource": {"Endpoints": {"KAFKA_BOOTSTRAP_SERVERS": ["broker-2.example.com:9092"]}}""",
            SELF_MANAGED + """
            , "SelfManagedKafkaEventSourceConfig": {"ConsumerGroupId": "orders-group"}"""})
    void anotherTopicClusterOrConsumerGroupIsMappedBesideIt(String members) {
        create(SELF_MANAGED).statusCode(202);

        create(members).statusCode(202);
        create(SELF_MANAGED).statusCode(409);
    }

    // ─────────── Amazon DocumentDB ───────────

    @Test
    void aDocumentDbClusterIsMappedWithItsDatabaseAndCollection() {
        String cluster = "arn:aws:rds:" + REGION + ":" + ACCOUNT + ":cluster:docs";
        SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, Region.of(REGION),
                endpoint);
        cleanup.register(secrets::close);
        String secret = secrets.createSecret(r -> r.name(functionName).secretString("{}")).arn();
        cleanup.register(() -> secrets.deleteSecret(r -> r.secretId(secret).forceDeleteWithoutRecovery(true)));
        String uuid = create("""
                "EventSourceArn": "%s", "BatchSize": 500,
                "StartingPosition": "AT_TIMESTAMP", "StartingPositionTimestamp": 1541139109,
                "SourceAccessConfigurations": [{"Type": "BASIC_AUTH", "URI": "%s"}],
                "DocumentDBEventSourceConfig": {"DatabaseName": "shop", "CollectionName": "orders"}
                """.formatted(cluster, secret))
            .statusCode(202)
            .body("EventSourceArn", equalTo(cluster))
            .body("SourceAccessConfigurations[0].Type", equalTo("BASIC_AUTH"))
            .body("DocumentDBEventSourceConfig", equalTo(Map.of("DatabaseName", "shop", "CollectionName", "orders",
                    "FullDocument", "Default")))
            .extract().path("UUID");

        update(uuid, "{\"BatchSize\": 5}")
            .statusCode(202)
            .body("DocumentDBEventSourceConfig.CollectionName", equalTo("orders"));
        update(uuid, """
                {"DocumentDBEventSourceConfig": {"DatabaseName": "shop", "FullDocument": "UpdateLookup"}}""")
            .statusCode(202);
        read(uuid)
            .body("BatchSize", equalTo(5))
            .body("DocumentDBEventSourceConfig",
                    equalTo(Map.of("DatabaseName", "shop", "FullDocument", "UpdateLookup")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ", \"DocumentDBEventSourceConfig\": {}",
            ", \"DocumentDBEventSourceConfig\": {\"CollectionName\": \"orders\"}"})
    void aDocumentDbClusterIsMappedOnlyWithADatabase(String config) {
        create("\"EventSourceArn\": \"arn:aws:rds:" + REGION + ":" + ACCOUNT + ":cluster:docs\", "
                + "\"StartingPosition\": \"LATEST\"" + config)
            .statusCode(400)
            .header("x-amzn-errortype", startsWith("InvalidParameterValueException"))
            .body("message", equalTo("Invalid parameters: documentDBEventSourceConfig, databaseName"));
        assertNothingMapped();
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "arn:aws:secretsmanager:" + REGION + ":" + ACCOUNT + ":secret:absent-AbCdEf"})
    void aDocumentDbClusterIsNotMappedWithASecretThatDoesNotExist(String secret) {
        create("""
                "EventSourceArn": "arn:aws:rds:%s:%s:cluster:docs", "StartingPosition": "LATEST",
                "SourceAccessConfigurations": [{"Type": "BASIC_AUTH", "URI": "%s"}],
                "DocumentDBEventSourceConfig": {"DatabaseName": "shop"}
                """.formatted(REGION, ACCOUNT, secret))
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterValueException"))
            .body("message", equalTo("Lambda received ResourceNotFoundException from Secrets Manager."));
        assertNothingMapped();
    }

    // ─────────── Amazon MQ ───────────

    @Test
    void anAmazonMqBrokerIsMappedWithItsQueue() {
        String broker = EventSourceFixtures.createBroker(cleanup, ACCOUNT, REGION, functionName);
        String uuid = create("""
                "EventSourceArn": "%s", "Queues": ["orders"],
                "SourceAccessConfigurations": [
                  {"Type": "BASIC_AUTH", "URI": "arn:aws:secretsmanager:eu-west-2:%s:secret:s"},
                  {"Type": "VIRTUAL_HOST", "URI": "/"}]
                """.formatted(broker, ACCOUNT))
            .statusCode(202)
            .extract().path("UUID");

        update(uuid, "{\"BatchSize\": 5}").statusCode(202);
        read(uuid)
            .body("EventSourceArn", equalTo(broker))
            .body("Queues", contains("orders"))
            .body("BatchSize", equalTo(5))
            .body("SourceAccessConfigurations.Type", contains("BASIC_AUTH", "VIRTUAL_HOST"));
        create("\"EventSourceArn\": \"" + broker + "\", \"Queues\": [\"orders\", \"returns\"]").statusCode(400);
    }

    @Test
    void anAmazonMqBrokerThatDoesNotExistIsNotMapped() {
        create("\"EventSourceArn\": \"arn:aws:mq:" + REGION + ":" + ACCOUNT + ":broker:shop:b-1234\", "
                + "\"Queues\": [\"orders\"]")
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo("The broker resource: eventSourceArn you requested does not exist."));
        assertNothingMapped();
    }

    // ─────────── Helpers ───────────

    private String cluster() {
        return EventSourceFixtures.createCluster(cleanup, ACCOUNT, REGION, functionName);
    }

    private void assertNothingMapped() {
        request().when().get(MAPPINGS + "?FunctionName=" + functionName).then()
            .statusCode(200)
            .body("EventSourceMappings", empty());
    }

    private ValidatableResponse create(String members) {
        ValidatableResponse response = request()
                .body("{\"FunctionName\": \"" + functionName + "\", " + members + "}")
                .when().post(MAPPINGS).then();
        if (response.extract().statusCode() == 202) {
            String uuid = response.extract().path("UUID");
            cleanup.register(() -> request().when().delete(MAPPINGS + "/" + uuid));
        }
        return response;
    }

    private static ValidatableResponse update(String uuid, String body) {
        return request().body(body).when().put(MAPPINGS + "/" + uuid).then();
    }

    private static ValidatableResponse read(String uuid) {
        return request().when().get(MAPPINGS + "/" + uuid).then().statusCode(200);
    }

    private static RequestSpecification request() {
        return given().header("Authorization", auth(ACCOUNT, REGION, "lambda")).contentType(ContentType.JSON);
    }
}
