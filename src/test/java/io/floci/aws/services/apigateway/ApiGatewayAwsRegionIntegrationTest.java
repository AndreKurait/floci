package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ApiGatewayAwsRegionIntegrationTest {

    private static final String API_REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @TestHTTPResource
    URI endpoint;

    private String apiId;
    private String queueName;
    private String backendRegion;

    @AfterEach
    void removeResources() {
        if (apiId != null) {
            given().when().delete("/restapis/" + apiId).then().statusCode(202);
        }
        if (queueName != null) {
            for (String region : List.of(API_REGION, backendRegion)) {
                try (SqsClient queues = queues(region)) {
                    for (String url : queues.listQueues(request -> request.queueNamePrefix(queueName)).queueUrls()) {
                        queues.deleteQueue(request -> request.queueUrl(url));
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"eu-west-1,true", "us-west-2,true", "eu-west-1,false", "us-west-2,false"})
    void serviceRequestsUseTheIntegrationUrisRegion(String targetRegion, boolean queryProtocol) {
        backendRegion = targetRegion;
        queueName = "integration-region-" + UUID.randomUUID().toString().substring(0, 8);
        apiId = given().contentType(ContentType.JSON).body(Map.of("name", queueName))
                .when().post("/restapis").then().statusCode(201).extract().path("id");
        String root = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String method = "/restapis/" + apiId + "/resources/" + root + "/methods/POST";
        given().contentType(ContentType.JSON).body(Map.of("authorizationType", "NONE"))
                .when().put(method).then().statusCode(201);
        String uri = "arn:aws:apigateway:" + backendRegion + ":sqs:"
                + (queryProtocol ? "path//" : "action/CreateQueue");
        String template = queryProtocol ? "Action=CreateQueue&QueueName=" + queueName
                : MAPPER.writeValueAsString(Map.of("QueueName", queueName));
        given().contentType(ContentType.JSON).body(Map.of("type", "AWS", "httpMethod", "POST", "uri", uri,
                        "requestTemplates", Map.of("application/json", template)))
                .when().put(method + "/integration").then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of())
                .when().put(method + "/responses/200").then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("selectionPattern", ""))
                .when().put(method + "/integration/responses/200").then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("stageName", "test"))
                .when().post("/restapis/" + apiId + "/deployments").then().statusCode(201);

        given().contentType(ContentType.JSON).body("{}")
                .when().post("/execute-api/" + apiId + "/test").then().statusCode(200);

        try (SqsClient target = queues(backendRegion); SqsClient api = queues(API_REGION)) {
            assertEquals(1, target.listQueues(request -> request.queueNamePrefix(queueName)).queueUrls().size());
            assertTrue(api.listQueues(request -> request.queueNamePrefix(queueName)).queueUrls().isEmpty(),
                    "the API's Region must not receive the integration's queue");
        }
    }

    private SqsClient queues(String region) {
        return SqsClient.builder().endpointOverride(endpoint).region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }
}
