package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CfnAlarmIgnoredPropertyMergeTest {
    private static final String TYPE = "AWS::CloudWatch::Alarm";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private final CloudWatchMetricsService metrics = mock(CloudWatchMetricsService.class);

    @ParameterizedTest
    @ValueSource(strings = {"ExtendedStatistic", "EvaluateLowSampleCountPercentile", "Metrics", "EvaluationCriteria",
            "ThresholdMetricId", "EvaluationWindow", "WarmUpConfiguration", "ActionConfiguration"})
    void implementedAlarmPropertiesReachTheProvisionerUnderStrictConfiguration(String property) throws Exception {
        ObjectNode properties = JSON.createObjectNode().put("AlarmName", "merged-alarm");
        switch (property) {
            case "ExtendedStatistic" -> properties.put(property, "p90");
            case "EvaluateLowSampleCountPercentile" -> properties.put(property, "ignore");
            case "Metrics" -> properties.set(property,
                    JSON.readTree("[{\"Id\":\"result\",\"Expression\":\"1 + 1\",\"ReturnData\":true}]"));
            case "EvaluationCriteria" -> properties.set(property,
                    JSON.readTree("{\"PromQLCriteria\":{\"Query\":\"up > 1\"}}"));
            case "ThresholdMetricId" -> properties.put(property, "band");
            case "EvaluationWindow" -> properties.set(property,
                    JSON.readTree("{\"WallClockWindow\":{\"Timezone\":\"UTC\"}}"));
            case "WarmUpConfiguration" -> properties.set(property,
                    JSON.readTree("{\"WarmUpPeriodDurationInMinutes\":30}"));
            case "ActionConfiguration" -> properties.set(property,
                    JSON.readTree("{\"AlarmTagsPropagation\":{\"Enabled\":true}}"));
            default -> throw new AssertionError(property);
        }

        StackResource resource = dispatcher().provision("Alarm", TYPE, properties,
                ProvisionContexts.passthroughEngine(), REGION, "123456789012", "stack");

        assertFalse(CfnIgnoredProperties.of(TYPE).contains(property));
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertNull(resource.getStatusReason());
        ArgumentCaptor<MetricAlarm> alarm = ArgumentCaptor.forClass(MetricAlarm.class);
        ArgumentCaptor<CloudWatchMetricsService.AlarmEvaluation> evaluation =
                ArgumentCaptor.forClass(CloudWatchMetricsService.AlarmEvaluation.class);
        verify(metrics).putMetricAlarm(alarm.capture(), eq(REGION), evaluation.capture());
        switch (property) {
            case "ExtendedStatistic" -> assertEquals("p90", alarm.getValue().getExtendedStatistic());
            case "EvaluateLowSampleCountPercentile" ->
                    assertEquals("ignore", alarm.getValue().getEvaluateLowSampleCountPercentile());
            case "Metrics" -> assertEquals("1 + 1", alarm.getValue().getMetrics().getFirst().expression());
            case "EvaluationCriteria" -> assertEquals("up > 1", evaluation.getValue().promQl().query());
            case "ThresholdMetricId" -> assertEquals("band", alarm.getValue().getThresholdMetricId());
            case "EvaluationWindow" ->
                    assertEquals("UTC", alarm.getValue().getEvaluationWindow().wallClockWindow().timezone());
            case "WarmUpConfiguration" ->
                    assertEquals(30, alarm.getValue().getWarmUpConfiguration().warmUpPeriodDurationInMinutes());
            case "ActionConfiguration" -> assertTrue(
                    alarm.getValue().getActionConfiguration().alarmTagsPropagation().enabled());
            default -> throw new AssertionError(property);
        }
    }

    @Test
    void anEvaluationWindowThatIsNotAnObjectFailsBeforeTheBackendRuns() {
        ObjectNode properties = JSON.createObjectNode().put("AlarmName", "merged-alarm").put("EvaluationWindow", 30);

        StackResource resource = dispatcher().provision("Alarm", TYPE, properties,
                ProvisionContexts.passthroughEngine(), REGION, "123456789012", "stack");

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertNull(resource.getPhysicalId());
        verifyNoInteractions(metrics);
    }

    private CfnResourceDispatcher dispatcher() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudformation().allowIgnoredProperties()).thenReturn(false);
        return new CfnResourceDispatcher(JSON,
                new CloudFormationResourceRegistry(List.of(new CloudWatchCfnProvisioner(metrics))),
                mock(CfnDynamicReferences.class), config, CfnResourceAccesses.unchecked());
    }
}
