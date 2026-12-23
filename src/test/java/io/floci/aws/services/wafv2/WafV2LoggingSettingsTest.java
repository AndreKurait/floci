package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The {@code LoggingFilter} and {@code RedactedFields} of a logging configuration, as WAF accepts them. */
class WafV2LoggingSettingsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String CONDITION = "{\"ActionCondition\":{\"Action\":\"BLOCK\"}}";

    @Test
    void absentSettingsPass() {
        assertDoesNotThrow(() -> WafV2Service.requireLoggingSettings(
                MAPPER.missingNode(), MAPPER.nullNode()));
    }

    @Test
    void aFilterWithBothKindsOfConditionAndEveryRedactableFieldPass() {
        JsonNode filter = MAPPER.readTree(filter("KEEP", "DROP", "MEETS_ALL",
                CONDITION + ",{\"LabelNameCondition\":{\"LabelName\":\"awswaf:managed:aws:bot-control:x\"}}"));
        JsonNode redacted = MAPPER.readTree("[{\"UriPath\":{}},{\"QueryString\":{}},{\"Method\":{}},"
                + "{\"SingleHeader\":{\"Name\":\"cookie\"}}]");

        assertDoesNotThrow(() -> WafV2Service.requireLoggingSettings(filter, redacted));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"DefaultBehavior\":\"MAYBE\",\"Filters\":[{\"Behavior\":\"KEEP\",\"Requirement\":\"MEETS_ALL\","
                    + "\"Conditions\":[" + CONDITION + "]}]}",
            "{\"DefaultBehavior\":\"KEEP\",\"Filters\":[]}",
            "{\"DefaultBehavior\":\"KEEP\"}",
            "{\"DefaultBehavior\":\"KEEP\",\"Filters\":[{\"Behavior\":\"SKIP\",\"Requirement\":\"MEETS_ALL\","
                    + "\"Conditions\":[" + CONDITION + "]}]}",
            "{\"DefaultBehavior\":\"KEEP\",\"Filters\":[{\"Behavior\":\"KEEP\",\"Requirement\":\"EVERY\","
                    + "\"Conditions\":[" + CONDITION + "]}]}",
            "{\"DefaultBehavior\":\"KEEP\",\"Filters\":[{\"Behavior\":\"KEEP\",\"Requirement\":\"MEETS_ALL\","
                    + "\"Conditions\":[]}]}",
            "{\"DefaultBehavior\":\"KEEP\",\"Filters\":[{\"Behavior\":\"KEEP\",\"Requirement\":\"MEETS_ALL\","
                    + "\"Conditions\":[{\"ActionCondition\":{\"Action\":\"PERMIT\"}}]}]}",
            "{\"DefaultBehavior\":\"KEEP\",\"Filters\":[{\"Behavior\":\"KEEP\",\"Requirement\":\"MEETS_ALL\","
                    + "\"Conditions\":[{\"LabelNameCondition\":{\"LabelName\":\"has space\"}}]}]}",
            "{\"DefaultBehavior\":\"KEEP\",\"Filters\":[{\"Behavior\":\"KEEP\",\"Requirement\":\"MEETS_ALL\","
                    + "\"Conditions\":[{}]}]}",
            "{\"DefaultBehavior\":\"KEEP\",\"Filters\":[{\"Behavior\":\"KEEP\",\"Requirement\":\"MEETS_ALL\","
                    + "\"Conditions\":[{\"ActionCondition\":{\"Action\":\"BLOCK\"},"
                    + "\"LabelNameCondition\":{\"LabelName\":\"a\"}}]}]}",
            "\"KEEP\""})
    void anInvalidLoggingFilterIsRefused(String filterJson) {
        JsonNode filter = MAPPER.readTree(filterJson);

        AwsException failure = assertThrows(AwsException.class,
                () -> WafV2Service.requireLoggingSettings(filter, MAPPER.missingNode()));

        assertEquals("WAFInvalidParameterException", failure.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"UriPath\":{}}",
            "[{\"JsonBody\":{\"MatchPattern\":{\"All\":{}},\"MatchScope\":\"ALL\"}}]",
            "[{\"UriPath\":{},\"Method\":{}}]",
            "[{}]",
            "[{\"SingleHeader\":{}}]",
            "[{\"SingleHeader\":{\"Name\":\"a-header-name-that-is-longer-than-forty-characters\"}}]"})
    void anInvalidRedactedFieldListIsRefused(String redactedJson) {
        JsonNode redacted = MAPPER.readTree(redactedJson);

        AwsException failure = assertThrows(AwsException.class,
                () -> WafV2Service.requireLoggingSettings(MAPPER.missingNode(), redacted));

        assertEquals("WAFInvalidParameterException", failure.getErrorCode());
    }

    private static String filter(String defaultBehavior, String behavior, String requirement, String conditions) {
        return "{\"DefaultBehavior\":\"" + defaultBehavior + "\",\"Filters\":[{\"Behavior\":\"" + behavior
                + "\",\"Requirement\":\"" + requirement + "\",\"Conditions\":[" + conditions + "]}]}";
    }
}
