package io.floci.aws.services.ssm;

import io.restassured.response.Response;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;

/**
 * The requests of a node's agent, which the public SDK for Java has no operations for. Their shapes follow the SDK
 * inside the agent.
 */
final class SsmAgentRequests {

    private SsmAgentRequests() {
    }

    /** The ID of a new managed node of {@code account}. */
    static String register(String account, String region) {
        String instance = "i-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        register(account, region, instance);
        return instance;
    }

    static void register(String account, String region, String instance) {
        call(account, region, "UpdateInstanceInformation", Map.of("InstanceId", instance,
                "AgentName", "amazon-ssm-agent", "PlatformType", "Linux", "PlatformName", "Example Linux",
                "AgentVersion", "3.3.5700.0")).then().statusCode(200);
    }

    static Response call(String account, String region, String operation, Object body) {
        return given().header("X-Amz-Target", "AmazonSSM." + operation)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account + "/20260102/" + region
                        + "/ssm/aws4_request, SignedHeaders=host, Signature=example")
                .contentType("application/x-amz-json-1.1").body(body).post("/");
    }
}
