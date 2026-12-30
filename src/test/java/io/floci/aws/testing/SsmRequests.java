package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;

import java.util.HashMap;
import java.util.Map;

/** SSM JSON 1.1 requests. Callers configure {@link RestAssuredJsonUtils#configureAwsContentTypes()}. */
public final class SsmRequests {

    private SsmRequests() {}

    /**
     * Sends the heartbeat of the SSM Agent on {@code node}, UpdateInstanceInformation, which registers the node. No AWS
     * SDK has the operation. {@code request} says who sends it and where to, {@code members} what differs from an agent
     * on Linux.
     */
    public static ValidatableResponse heartbeat(RequestSpecification request, String node, Map<String, String> members) {
        Map<String, String> body = new HashMap<>(Map.of("InstanceId", node, "AgentName", "amazon-ssm-agent",
                "AgentVersion", "3.3.5700.0", "PlatformType", "Linux"));
        body.putAll(members);
        return request
                .header("X-Amz-Target", "AmazonSSM.UpdateInstanceInformation")
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/")
                .then();
    }
}
