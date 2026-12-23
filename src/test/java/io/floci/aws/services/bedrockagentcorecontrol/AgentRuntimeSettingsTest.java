package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentRuntimeSettingsTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }

    private static final String PROVIDER_ARN =
            "arn:aws:bedrock-agentcore:us-east-1:123456789012:capacity-provider/pool-a1B2c3D4e5";

    private String rejected(JsonNode lifecycle, JsonNode headers, JsonNode filesystems) {
        return rejected(lifecycle, headers, filesystems, null, null);
    }

    private String rejected(JsonNode lifecycle, JsonNode headers, JsonNode filesystems, String platformVersion,
                            JsonNode capacityProvider) {
        AwsException e = assertThrows(AwsException.class, () -> new AgentRuntimeSettings(lifecycle, headers,
                filesystems, platformVersion, capacityProvider).validate());
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        return e.getMessage();
    }

    @Test
    void noSettingsAndTheDocumentedLimitsAreAccepted() {
        assertDoesNotThrow(AgentRuntimeSettings.NONE::validate);
        assertDoesNotThrow(() -> new AgentRuntimeSettings(
                json("{\"idleRuntimeSessionTimeout\":60,\"maxLifetime\":1209600}"),
                json("{\"requestHeaderAllowlist\":[\"X-Custom_Header-1\"]}"),
                json("[{\"sessionStorage\":{\"mountPath\":\"/mnt/a.b_c-d/\"}},"
                        + "{\"efsAccessPoint\":{\"accessPointArn\":\"arn\",\"mountPath\":\"/mnt/efs\"}}]"),
                "V2", json("{\"capacityProviderArn\":\"" + PROVIDER_ARN + "\"}")).validate());
    }

    @Test
    void aPlatformVersionIsOneToOneHundredTwentyEightCharactersWithoutWhitespace() {
        assertDoesNotThrow(() -> new AgentRuntimeSettings(null, null, null, "x".repeat(128), null).validate());
        assertTrue(rejected(null, null, null, "", null).contains("'platformVersion'"));
        assertTrue(rejected(null, null, null, "x".repeat(129), null).contains("less than or equal to 128"));
        assertTrue(rejected(null, null, null, "V 2", null).contains("failed to satisfy constraint"));
    }

    @Test
    void aCapacityProviderNeedsAnArnOfTheDocumentedShape() {
        assertTrue(rejected(null, null, null, null, json("{}")).contains("Member must not be null"));
        assertTrue(rejected(null, null, null, null, json("{\"capacityProviderArn\":7}"))
                .contains("must be a string"));
        assertTrue(rejected(null, null, null, null, json("{\"capacityProviderArn\":\"not-an-arn\"}"))
                .contains("'capacityProviderConfiguration.capacityProviderArn'"));
        assertTrue(rejected(null, null, null, null, json("[]")).contains("must be a structure"));
        assertDoesNotThrow(() -> new AgentRuntimeSettings(null, null, null, null, json(
                "{\"capacityProviderArn\":\"arn:aws-us-gov:bedrock-agentcore:us-gov-west-1:123456789012:"
                        + "capacity-provider/pool-a1B2c3D4e5\"}")).validate());
    }

    @Test
    void aLifecycleTimeoutOutsideSixtySecondsToFourteenDaysIsRejected() {
        assertTrue(rejected(json("{\"maxLifetime\":59}"), null, null)
                .contains("'lifecycleConfiguration.maxLifetime'"));
        assertTrue(rejected(json("{\"idleRuntimeSessionTimeout\":1209601}"), null, null)
                .contains("'lifecycleConfiguration.idleRuntimeSessionTimeout'"));
        assertTrue(rejected(json("{\"maxLifetime\":\"soon\"}"), null, null).contains("must be an integer"));
    }

    @Test
    void aHeaderAllowlistMustHoldOneToTwentyValidHeaderNames() {
        assertTrue(rejected(null, json("{\"requestHeaderAllowlist\":[]}"), null)
                .contains("'requestHeaderConfiguration.requestHeaderAllowlist'"));
        StringBuilder many = new StringBuilder("{\"requestHeaderAllowlist\":[");
        for (int i = 0; i < 21; i++) {
            many.append(i == 0 ? "" : ",").append("\"X-H").append(i).append('"');
        }
        assertTrue(rejected(null, json(many.append("]}").toString()), null)
                .contains("less than or equal to 20"));
        assertTrue(rejected(null, json("{\"requestHeaderAllowlist\":[\"9bad\"]}"), null)
                .contains("requestHeaderAllowlist[0]"));
        assertTrue(rejected(null, json("{\"requestHeaderAllowlist\":[\"has space\"]}"), null)
                .contains("failed to satisfy constraint"));
    }

    @Test
    void filesystemsAreLimitedToFiveAndNeedAMountPathUnderMnt() {
        assertTrue(rejected(null, null, json("[{\"sessionStorage\":{\"mountPath\":\"/data/x\"}}]"))
                .contains("filesystemConfigurations[0].sessionStorage.mountPath"));
        assertTrue(rejected(null, null, json("[{\"sessionStorage\":{\"mountPath\":\"/mnt/\"}}]"))
                .contains("greater than or equal to 6"));
        assertTrue(rejected(null, null, json("[{\"efsAccessPoint\":{\"accessPointArn\":\"arn\"}}]"))
                .contains("Member must not be null"));
        StringBuilder six = new StringBuilder("[");
        for (int i = 0; i < 6; i++) {
            six.append(i == 0 ? "" : ",").append("{\"sessionStorage\":{\"mountPath\":\"/mnt/v").append(i)
                    .append("\"}}");
        }
        assertTrue(rejected(null, null, json(six.append("]").toString())).contains("less than or equal to 5"));
    }

    @Test
    void everyBrokenSettingIsReportedInOneException() {
        String message = rejected(json("{\"maxLifetime\":1}"), json("{\"requestHeaderAllowlist\":[\"1\"]}"),
                json("[{\"sessionStorage\":{\"mountPath\":\"x\"}}]"));
        assertTrue(message.startsWith("4 validation errors detected: "), message);
    }
}
