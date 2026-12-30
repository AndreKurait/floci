package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PredictiveScalingConfigurationParserTest {

    private static final String SPECIFICATIONS = """
            "MetricSpecifications": [{
              "TargetValue": %s,
              "PredefinedMetricPairSpecification": {"PredefinedMetricType": "ECSServiceCPUUtilization"}
            }]""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private Map<String, Object> parse(String body) {
        JsonNode node = mapper.readTree(body);
        PredictiveScalingConfiguration parsed = ScalingConfigurationParser.parsePredictiveScaling(node, mapper);
        if (parsed == null) {
            return null;
        }
        PredictiveScalingValidator.validate(true, parsed, PredictiveScalingValidator.Api.APPLICATION_AUTO_SCALING);
        return mapper.convertValue(parsed, new TypeReference<Map<String, Object>>() {
        });
    }

    private String config(String targetValue, String rest) {
        return "{" + SPECIFICATIONS.formatted(targetValue) + rest + "}";
    }

    private void assertRefused(String body) {
        AwsException e = assertThrows(AwsException.class, () -> parse(body));
        assertEquals("ValidationException", e.getErrorCode());
    }

    private void assertUnreadable(String body) {
        AwsException e = assertThrows(AwsException.class, () -> parse(body));
        assertEquals("SerializationException", e.getErrorCode());
    }

    @Test
    void aConfigurationKeepsItsMembersAsTheRequestSpelledThem() {
        Map<String, Object> parsed = parse(config("50", """
                , "Mode": "ForecastAndScale", "SchedulingBufferTime": 300,
                "MaxCapacityBreachBehavior": "IncreaseMaxCapacity", "MaxCapacityBuffer": 10"""));

        assertEquals("ForecastAndScale", parsed.get("Mode"));
        assertEquals(300, parsed.get("SchedulingBufferTime"));
        assertEquals("IncreaseMaxCapacity", parsed.get("MaxCapacityBreachBehavior"));
        assertEquals(10, parsed.get("MaxCapacityBuffer"));
        List<?> specifications = (List<?>) parsed.get("MetricSpecifications");
        Map<?, ?> first = (Map<?, ?>) specifications.get(0);
        assertEquals(50.0, first.get("TargetValue"));
        assertEquals(Map.of("PredefinedMetricType", "ECSServiceCPUUtilization"),
                first.get("PredefinedMetricPairSpecification"));
    }

    @Test
    void numbersThatArriveAsTextAreStoredAsNumbers() {
        Map<String, Object> parsed = parse(config("\"70\"", ", \"SchedulingBufferTime\": \"120\""));

        assertEquals(120, parsed.get("SchedulingBufferTime"));
        Map<?, ?> first = (Map<?, ?>) ((List<?>) parsed.get("MetricSpecifications")).get(0);
        assertEquals(70.0, first.get("TargetValue"));
    }

    @Test
    void aConfigurationThatIsAbsentIsNull() {
        assertNull(ScalingConfigurationParser.parsePredictiveScaling(null, mapper));
        assertNull(parse("null"));
    }

    @Test
    void theMetricSpecificationsAreRequiredAndEachNeedsATargetValue() {
        assertRefused("{}");
        assertRefused("{\"MetricSpecifications\": []}");
        assertRefused("{\"MetricSpecifications\": [{}]}");
        assertUnreadable("{\"MetricSpecifications\": [{\"TargetValue\": true}]}");
        assertUnreadable("{\"MetricSpecifications\": [{\"TargetValue\": \"high\"}]}");
        assertUnreadable("{\"MetricSpecifications\": [5]}");
        assertUnreadable("[]");
    }

    @Test
    void theModeAndTheBreachBehaviorTakeOnlyTheValuesTheApiNames() {
        assertRefused(config("50", ", \"Mode\": \"Always\""));
        assertRefused(config("50", ", \"MaxCapacityBreachBehavior\": \"Ignore\""));
        parse(config("50", ", \"Mode\": \"ForecastOnly\", \"MaxCapacityBreachBehavior\": \"HonorMaxCapacity\""));
    }

    @Test
    void theSchedulingBufferIsAtMostTheForecastIntervalAndTheCapacityBufferIsAPercentage() {
        parse(config("50", ", \"SchedulingBufferTime\": 0"));
        parse(config("50", ", \"SchedulingBufferTime\": 3600"));
        assertRefused(config("50", ", \"SchedulingBufferTime\": 3601"));
        assertRefused(config("50", ", \"SchedulingBufferTime\": -1"));
        assertUnreadable(config("50", ", \"SchedulingBufferTime\": \"soon\""));

        String increase = ", \"MaxCapacityBreachBehavior\": \"IncreaseMaxCapacity\", \"MaxCapacityBuffer\": ";
        parse(config("50", increase + "0"));
        parse(config("50", increase + "100"));
        assertRefused(config("50", increase + "101"));
        assertRefused(config("50", increase + "-1"));
    }

    @Test
    void theCapacityBufferIsRequiredByIncreaseMaxCapacityAndRefusedOtherwise() {
        assertRefused(config("50", ", \"MaxCapacityBreachBehavior\": \"IncreaseMaxCapacity\""));
        assertRefused(config("50", ", \"MaxCapacityBuffer\": 10"));
        assertRefused(config("50", ", \"MaxCapacityBreachBehavior\": \"HonorMaxCapacity\", \"MaxCapacityBuffer\": 10"));
    }
}
