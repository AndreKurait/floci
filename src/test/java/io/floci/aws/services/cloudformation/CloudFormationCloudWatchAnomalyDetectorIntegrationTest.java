package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.AnomalyDetector;
import software.amazon.awssdk.services.cloudwatch.model.AnomalyDetectorType;
import software.amazon.awssdk.services.cloudwatch.model.Range;
import software.amazon.awssdk.services.cloudwatch.model.ResourceNotFoundException;

import java.time.Instant;
import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::CloudWatch::AnomalyDetector} through the AWS SDK. */
@QuarkusTest
class CloudFormationCloudWatchAnomalyDetectorIntegrationTest {

    private static final String BEFORE = """
            , "Configuration": {"MetricTimeZone": "UTC", "AdaptationSpeed": "SLOW", "ExcludedTimeRanges": [
              {"StartTime": "2026-07-01T00:00:00", "EndTime": "2026-07-01T23:59:59"}]}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-anomaly-detector");

    private final String metric = stack.name();

    @Test
    void aDetectorIsMadeChangedReplacedAndRemovedWithTheStack() {
        Stack created = stack.create(template(metric, BEFORE, ""));
        String id = output(created, "Ref");
        assertEquals(id, output(created, "Id"));
        assertBefore(id);

        stack.update(template(metric, "", CfnStackWaits.failingResourceAfter("Detector")), "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(id);

        String spiky = """
                , "MetricCharacteristics": {"PeriodicSpikes": true}, "Configuration": {"AdaptationSpeed": "FAST"}""";
        assertEquals(id, output(stack.update(template(metric, spiky, ""), "UPDATE_COMPLETE"), "Ref"),
                "a metric has one model");
        AnomalyDetector changed = detector(id);
        assertTrue(changed.metricCharacteristics().periodicSpikes());
        assertEquals("FAST", changed.configuration().adaptationSpeedAsString());
        assertEquals(List.of(), changed.configuration().excludedTimeRanges());

        String other = metric + "-other";
        String taken = cloudWatch().putAnomalyDetector(request -> request.singleMetricAnomalyDetector(single -> single
                .namespace("Example").metricName(other).stat("p90"))).anomalyDetectorId();
        stack.update(template(other, BEFORE, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("FAST", detector(id).configuration().adaptationSpeedAsString());
        assertEquals(List.of(), detector(taken).configuration().excludedTimeRanges(), "one made elsewhere stays");
        cloudWatch().deleteAnomalyDetector(request -> request.anomalyDetectorId(taken));

        String replaced = output(stack.update(template(other, BEFORE, ""), "UPDATE_COMPLETE"), "Ref");
        assertNotEquals(id, replaced);
        assertEquals(other, detector(replaced).singleMetricAnomalyDetector().metricName());
        assertEquals(List.of(), found(id));
    }

    @Test
    void aDetectorOnMetricMathIsListedByItsType() {
        String id = output(stack.create("""
                {"Resources": {"Detector": {"Type": "AWS::CloudWatch::AnomalyDetector", "Properties": {
                   "MetricMathAnomalyDetector": {"MetricDataQueries": [
                     {"Id": "m1", "ReturnData": false, "MetricStat": {"Period": 300, "Stat": "Sum",
                       "Metric": {"Namespace": "Example", "MetricName": "%s"}}},
                     {"Id": "e1", "Expression": "m1 * 2", "ReturnData": true}]}}}},
                 "Outputs": {"Ref": {"Value": {"Ref": "Detector"}}}}""".formatted(metric)), "Ref");

        assertEquals("m1 * 2", detector(id).metricMathAnomalyDetector().metricDataQueries().get(1).expression());
        assertEquals(List.of(), listed(id, AnomalyDetectorType.SINGLE_METRIC));
        assertEquals(1, listed(id, AnomalyDetectorType.METRIC_MATH).size());
        cloudWatch().deleteAnomalyDetector(request -> request.metricMathAnomalyDetector(
                detector(id).metricMathAnomalyDetector()));
        assertThrows(ResourceNotFoundException.class, () -> cloudWatch().deleteAnomalyDetector(request ->
                request.anomalyDetectorId(id)));
    }

    private void assertBefore(String id) {
        AnomalyDetector detector = detector(id);
        assertEquals(metric, detector.singleMetricAnomalyDetector().metricName());
        assertEquals("p90", detector.singleMetricAnomalyDetector().stat());
        assertEquals("PENDING_TRAINING", detector.stateValueAsString());
        assertEquals("UTC", detector.configuration().metricTimezone());
        assertEquals("SLOW", detector.configuration().adaptationSpeedAsString());
        assertEquals(List.of(Range.builder().startTime(Instant.parse("2026-07-01T00:00:00Z"))
                .endTime(Instant.parse("2026-07-01T23:59:59Z")).build()),
                detector.configuration().excludedTimeRanges());
    }

    private AnomalyDetector detector(String id) {
        List<AnomalyDetector> found = found(id);
        assertEquals(1, found.size());
        return found.getFirst();
    }

    private List<AnomalyDetector> found(String id) {
        return cloudWatch().describeAnomalyDetectors(request -> request.anomalyDetectorIds(id)).anomalyDetectors();
    }

    private List<AnomalyDetector> listed(String id, AnomalyDetectorType type) {
        return cloudWatch().describeAnomalyDetectorsPaginator(request -> request.anomalyDetectorTypes(type)
                .maxResults(1)).anomalyDetectors().stream()
                .filter(found -> id.equals(found.anomalyDetectorId())).toList();
    }

    private CloudWatchClient cloudWatch() {
        return stack.client(CloudWatchClient.builder());
    }

    private static String template(String metric, String more, String resources) {
        return """
                {"Resources": {"Detector": {"Type": "AWS::CloudWatch::AnomalyDetector", "Properties": {
                   "SingleMetricAnomalyDetector": {"Namespace": "Example", "MetricName": "%s", "Stat": "p90"}%s}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Detector"}},
                   "Id": {"Value": {"Fn::GetAtt": ["Detector", "AnomalyDetectorId"]}}}}""".formatted(metric, more,
                resources);
    }
}
