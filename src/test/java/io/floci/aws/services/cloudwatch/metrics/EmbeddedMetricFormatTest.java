package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The rules of AWS's specification of the format, by its own names for them. */
class EmbeddedMetricFormatTest {

    private static final Instant NOW = Instant.ofEpochMilli(1574109732004L);

    /** AWS's example of a valid document. */
    private static final String EXAMPLE = """
            {
              "_aws": {
                "Timestamp": 1574109732004,
                "CloudWatchMetrics": [
                  {
                    "Namespace": "lambda-function-metrics",
                    "Dimensions": [["functionVersion"]],
                    "Metrics": [{"Name": "time", "Unit": "Milliseconds", "StorageResolution": 60}]
                  }
                ]
              },
              "functionVersion": "$LATEST",
              "time": 100,
              "requestId": "989ffbf8-9ace-4817-a57c-e4dd734019ee"
            }
            """;

    @Test
    void awsExampleGivesItsMetric() {
        EmbeddedMetricFormat.Declared declared = EmbeddedMetricFormat.read(EXAMPLE, NOW).getFirst();

        assertEquals("lambda-function-metrics", declared.namespace());
        MetricDatum time = declared.datums().getFirst();
        assertEquals(1, declared.datums().size());
        assertEquals("time", time.getMetricName());
        assertEquals("Milliseconds", time.getUnit());
        assertEquals(100, time.getValue());
        assertEquals(List.of(new Dimension("functionVersion", "$LATEST")), time.getDimensions());
        assertEquals(1574109732L, time.getTimestamp());
    }

    /** As in the performance log events of Container Insights: the declarations at the root, the timestamp a string. */
    @Test
    void versionZeroHasTheDeclarationsAtTheRoot() {
        List<EmbeddedMetricFormat.Declared> declared = EmbeddedMetricFormat.read("""
                {
                  "CloudWatchMetrics": [{"Metrics": [{"Unit": "Count", "Name": "cluster_node_count"}],
                    "Dimensions": [["ClusterName"]], "Namespace": "ContainerInsights"}],
                  "ClusterName": "myCICluster", "Timestamp": "1574109732004", "Type": "Cluster", "Version": "0",
                  "cluster_node_count": 3
                }
                """, NOW);

        assertEquals("ContainerInsights", declared.getFirst().namespace());
        assertEquals(3, declared.getFirst().datums().getFirst().getValue());
    }

    @Test
    void eachSetOfDimensionsIsAMetricOfItsOwn() {
        List<MetricDatum> datums = datums("[[\"Operation\"], [\"Operation\", \"Cell\"], []]", "{\"Name\": \"Latency\"}",
                "\"Operation\": \"Aggregator\", \"Cell\": \"001\", \"Latency\": 7");

        assertEquals(List.of(List.of(new Dimension("Operation", "Aggregator")),
                        List.of(new Dimension("Operation", "Aggregator"), new Dimension("Cell", "001")), List.of()),
                datums.stream().map(MetricDatum::getDimensions).toList());
        assertEquals(List.of("None", "None", "None"), datums.stream().map(MetricDatum::getUnit).toList());
    }

    @Test
    void anArrayHoldsSeveralSamples() {
        MetricDatum latency = datums("[[]]", "{\"Name\": \"Latency\"}", "\"Latency\": [3, 1, 2]").getFirst();

        assertArrayEquals(new double[] {3, 1, 2}, latency.getSampleValues());
        assertEquals(List.of(3.0, 6.0, 1.0, 3.0),
                List.of(latency.getSampleCount(), latency.getSum(), latency.getMinimum(), latency.getMaximum()));
    }

    /** As the OpenTelemetry Collector's exporter for CloudWatch writes summaries and histograms. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"Max\": 5, \"Min\": 1, \"Count\": 4, \"Sum\": 10}",
            "{\"Values\": [1, 2, 5], \"Counts\": [1, 2, 1], \"Max\": 5, \"Min\": 1, \"Count\": 4, \"Sum\": 10}"})
    void statisticsStandForTheirSamples(String statistics) {
        MetricDatum latency = datums("[[]]", "{\"Name\": \"Latency\"}", "\"Latency\": " + statistics).getFirst();

        assertEquals(List.of(4.0, 10.0, 1.0, 5.0),
                List.of(latency.getSampleCount(), latency.getSum(), latency.getMinimum(), latency.getMaximum()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "a target that is missing        | [[\"Nobody\"], [\"Operation\"]]",
            "a target that is no string      | [[\"Latency\"], [\"Operation\"]]",
            "a target that is blank          | [[\"Blank\"], [\"Operation\"]]",
            "a name that starts with a colon | [[\":Colon\"], [\"Operation\"]]",
            "a name that is no string        | [[7], [\"Operation\"]]",
            "no array                        | [\"Operation\", [\"Operation\"]]"})
    void aSetOfDimensionsThatBreaksARuleIsLeftOutAlone(String rule, String dimensions) {
        List<MetricDatum> datums = datums(dimensions, "{\"Name\": \"Latency\"}",
                "\"Operation\": \"Aggregator\", \"Blank\": \" \", \":Colon\": \"x\", \"Latency\": 7");

        assertEquals(List.of(List.of(new Dimension("Operation", "Aggregator"))),
                datums.stream().map(MetricDatum::getDimensions).toList(), rule);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"seven\"", "null", "true", "[]", "[1, \"2\"]", "1e200", "[1, 1e200]", "{\"Max\": 5}",
            "{\"Max\": 5, \"Min\": 1, \"Count\": 0, \"Sum\": 0}"})
    void aMetricWithoutANumberIsLeftOutAlone(String value) {
        List<MetricDatum> datums = datums("[[]]", """
                {"Name": "Odd"}, {"Name": "Even"}, {"Name": "Missing"}, {"Name": " "}, {}
                """, "\"Odd\": " + value + ", \" \": 1, \"Even\": 2");

        assertEquals(List.of("Even"), datums.stream().map(MetricDatum::getMetricName).toList());
    }

    @ParameterizedTest
    @CsvSource({"14, 1", "15, 0", "-0.08, 1", "-0.09, 0"})
    void aTimestampIsAtMostTwoWeeksOldAndTwoHoursAhead(double daysOld, int published) {
        Instant later = NOW.plusMillis((long) (daysOld * Duration.ofDays(1).toMillis()));

        assertEquals(published, EmbeddedMetricFormat.read(EXAMPLE, later).size());
    }

    @Test
    void anEventWithMoreThanAHundredMetricsGivesNone() {
        String hundred = String.join(",", Collections.nCopies(100, "{\"Name\": \"Latency\"}"));

        assertEquals(100, datums("[[]]", hundred, "\"Latency\": 7").size());
        assertEquals(0, datums("[[]]", hundred + ", {\"Name\": \"Latency\"}", "\"Latency\": 7").size());
    }

    @Test
    void anEventWithMoreThanAHundredValuesInAMetricGivesNone() {
        String metrics = "{\"Name\": \"Latency\"}, {\"Name\": \"Many\"}";

        assertEquals(2, datums("[[]]", metrics, "\"Latency\": 7, \"Many\": " + Collections.nCopies(100, 1)).size());
        assertEquals(0, datums("[[]]", metrics, "\"Latency\": 7, \"Many\": " + Collections.nCopies(101, 1)).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"INFO \"CloudWatchMetrics\"", "[\"CloudWatchMetrics\"]", "{\"CloudWatchMetrics\": []}",
            "{\"CloudWatchMetrics\": [{\"Namespace\": \"a\"}], \"Version\": \"1\"}",
            "{\"_aws\": {\"CloudWatchMetrics\": {}}}"})
    void anyOtherEventGivesNone(String message) {
        assertEquals(List.of(), EmbeddedMetricFormat.read(message, NOW));
    }

    @Test
    void anEventWithTextAroundTheDocumentGivesNone() {
        assertEquals(List.of(), EmbeddedMetricFormat.read("INFO " + EXAMPLE, NOW));
        assertEquals(List.of(), EmbeddedMetricFormat.read(EXAMPLE + "{}", NOW));
    }

    @Test
    void anInvalidNamespaceTakesItsMetricsAloneWithIt() {
        List<EmbeddedMetricFormat.Declared> declared = EmbeddedMetricFormat.read("""
                {"_aws": {"Timestamp": 1574109732004, "CloudWatchMetrics": [
                  {"Namespace": " ", "Dimensions": [[]], "Metrics": [{"Name": "time"}]},
                  {"Namespace": "MyApp", "Dimensions": [[]], "Metrics": [{"Name": "time"}]}]}, "time": 1}
                """, NOW);

        assertEquals(List.of("MyApp"), declared.stream().map(EmbeddedMetricFormat.Declared::namespace).toList());
    }

    private static List<MetricDatum> datums(String dimensions, String metrics, String targets) {
        return EmbeddedMetricFormat.read("""
                {"_aws": {"Timestamp": 1574109732004, "CloudWatchMetrics": [
                  {"Namespace": "MyApp", "Dimensions": %s, "Metrics": [%s]}]}, %s}
                """.formatted(dimensions, metrics, targets), NOW).stream()
                .flatMap(declared -> declared.datums().stream()).toList();
    }
}
