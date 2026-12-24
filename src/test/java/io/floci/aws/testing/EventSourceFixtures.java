package io.floci.aws.testing;

import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;

import static io.restassured.RestAssured.given;

/** Brokers and clusters for a test to map to a function, each deleted by its cleanup. */
public final class EventSourceFixtures {

    private EventSourceFixtures() {
    }

    /** An Amazon MQ broker of {@code account} in {@code region}; its ARN. */
    public static String createBroker(PartitionCleanup cleanup, String account, String region, String name) {
        String arn = request(account, region, "mq").body("""
                {"brokerName": "%s", "engineType": "RABBITMQ", "deploymentMode": "SINGLE_INSTANCE",
                 "hostInstanceType": "mq.t3.micro", "publiclyAccessible": false,
                 "users": [{"username": "admin", "password": "AdminPass123", "consoleAccess": true}]}
                """.formatted(name)).when().post("/v1/brokers").then().statusCode(200).extract().path("brokerArn");
        String id = arn.substring(arn.lastIndexOf(':') + 1);
        cleanup.register(() -> request(account, region, "mq").when().delete("/v1/brokers/" + id).then()
                .statusCode(200));
        return arn;
    }

    /** An Amazon MSK cluster of {@code account} in {@code region}; its ARN. */
    public static String createCluster(PartitionCleanup cleanup, String account, String region, String name) {
        String arn = request(account, region, "kafka")
                .body("{\"clusterName\": \"" + name + "\", \"kafkaVersion\": \"3.6.0\"}")
                .when().post("/v1/clusters").then().statusCode(200).extract().path("clusterArn");
        cleanup.register(() -> request(account, region, "kafka").when().delete("/v1/clusters/{arn}", arn).then()
                .statusCode(200));
        return arn;
    }

    private static RequestSpecification request(String account, String region, String service) {
        return given().header("Authorization", EnforcementFixtures.auth(account, region, service))
                .contentType(ContentType.JSON);
    }
}
