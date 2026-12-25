package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class CloudWatchMetricMathTest {
    private static final String REGION = "us-east-1";
    private static final String NAMESPACE = "Example/MetricMath";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final Instant bucket = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 60 * 60 - 60);
    private final CloudWatchMetricsService service = new CloudWatchMetricsService(
            new InMemoryStorage<>(), new InMemoryStorage<String, Alarm>(),
            new RegionResolver(REGION, "123456789012"));
    private final CloudWatchMetricsJsonHandler json = new CloudWatchMetricsJsonHandler(
            service, mock(CloudWatchDashboardsService.class), mock(CloudWatchMetricStreamsService.class), MAPPER);
    private final CloudWatchMetricsQueryHandler query = new CloudWatchMetricsQueryHandler(
            service, mock(CloudWatchDashboardsService.class), mock(CloudWatchMetricStreamsService.class));

    @Test
    void bothProtocolsCalculateMathAndHonorAccountAndPeriodSelection() throws Exception {
        put("Errors", 5);
        put("Requests", 20);
        ObjectNode request = MAPPER.createObjectNode()
                .put("StartTime", bucket.getEpochSecond()).put("EndTime", bucket.plusSeconds(60).getEpochSecond());
        request.set("MetricDataQueries", MAPPER.valueToTree(alarm("100*e/r").getMetrics()));
        JsonNode result = (JsonNode) json.handle("GetMetricData", request, REGION).getEntity();
        assertEquals(25.0, JsonNodes.asDouble(result.path("MetricDataResults").get(0).path("Values").get(0), 0.0));
        ((ObjectNode) request.path("MetricDataQueries").get(0)).put("Period", 300);
        assertThrows(AwsException.class, () -> json.handle("GetMetricData", request, REGION));
        ((ObjectNode) request.path("MetricDataQueries").get(0)).put("Period", 60);
        ((ObjectNode) request.path("MetricDataQueries").get(1)).put("AccountId", "999999999999");
        assertThrows(AwsException.class, () -> json.handle("GetMetricData", request, REGION));

        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.putSingle("StartTime", bucket.toString());
        parameters.putSingle("EndTime", bucket.plusSeconds(60).toString());
        parameters.putSingle("MetricDataQueries.member.1.Id", "answer");
        parameters.putSingle("MetricDataQueries.member.1.Expression", "100*e/r");
        parameters.putSingle("MetricDataQueries.member.1.ReturnData", "true");
        int index = 2;
        for (String name : List.of("Errors", "Requests")) {
            String prefix = "MetricDataQueries.member." + index++;
            parameters.putSingle(prefix + ".Id", name.equals("Errors") ? "e" : "r");
            parameters.putSingle(prefix + ".ReturnData", "false");
            parameters.putSingle(prefix + ".MetricStat.Metric.Namespace", NAMESPACE);
            parameters.putSingle(prefix + ".MetricStat.Metric.MetricName", name);
            parameters.putSingle(prefix + ".MetricStat.Period", "60");
            parameters.putSingle(prefix + ".MetricStat.Stat", "Sum");
        }
        Document xml = XmlParser.parseDocument(
                (String) query.handle("GetMetricData", parameters, REGION).getEntity());
        assertEquals("answer", xml.getElementsByTagName("Id").item(0).getTextContent());
        assertEquals("25.0", xml.getElementsByTagName("Values").item(0).getTextContent().strip());
        parameters.putSingle("MetricDataQueries.member.1.Period", "300");
        assertThrows(AwsException.class, () -> query.handle("GetMetricData", parameters, REGION));
        parameters.putSingle("MetricDataQueries.member.1.Period", "60");
        parameters.putSingle("MetricDataQueries.member.2.AccountId", "999999999999");
        assertThrows(AwsException.class, () -> query.handle("GetMetricData", parameters, REGION));
    }

    @Test
    void rejectsAnInvalidUpdateWithoutReplacingThePreviousAlarm() {
        service.putMetricAlarm(alarm("100*e/r"), REGION);
        service.setAlarmState("math", "ALARM", "preserved", null, REGION);
        List<AlarmMetricDataQuery> before = stored().getMetrics();

        assertThrows(AwsException.class, () -> service.putMetricAlarm(alarm("unknown+1"), REGION));
        assertEquals(before, stored().getMetrics());
        assertEquals("ALARM", stored().getStateValue());
        assertThrows(AwsException.class, () -> service.putMetricAlarm(alarm("SERVICE_QUOTA(e)"), REGION));
        assertEquals(before, stored().getMetrics());
    }

    @Test
    @SuppressWarnings("unchecked")
    void realSamplesDriveErrorRatioAlarmAndRecovery() {
        service.putMetricAlarm(alarm("100*e/r"), REGION);
        put("Errors", 30);
        put("Requests", 100);
        AlarmEvaluator evaluator = new AlarmEvaluator(service, mock(Instance.class));
        try {
            evaluator.evaluate(stored());
            assertEquals("ALARM", stored().getStateValue());
            put("Requests", 900);
            evaluator.evaluate(stored());
            assertEquals("OK", stored().getStateValue());
        } finally {
            evaluator.stop();
        }
    }

    @ParameterizedTest
    @CsvSource({"missing,INSUFFICIENT_DATA", "notBreaching,OK", "breaching,ALARM", "ignore,ALARM"})
    @SuppressWarnings("unchecked")
    void divisionByZeroUsesTheAlarmMissingDataPolicy(String policy, String expected) {
        MetricAlarm alarm = alarm("100*e/r");
        alarm.setTreatMissingData(policy);
        service.putMetricAlarm(alarm, REGION);
        service.setAlarmState("math", "ALARM", "previous", null, REGION);
        put("Errors", 10);
        put("Requests", 0);
        AlarmEvaluator evaluator = new AlarmEvaluator(service, mock(Instance.class));
        try {
            evaluator.evaluate(stored());
            assertEquals(expected, stored().getStateValue());
        } finally {
            evaluator.stop();
        }
    }

    @Test
    void getMetricDataExcludesTheEndBoundary() {
        put("Errors", 5);
        put("Requests", 20);
        service.putMetricData(NAMESPACE, List.of(
                MetricDatum.of("Errors", "Count", 100, List.of(), bucket.plusSeconds(60).getEpochSecond())), REGION);
        ObjectNode request = MAPPER.createObjectNode()
                .put("StartTime", bucket.getEpochSecond()).put("EndTime", bucket.plusSeconds(60).getEpochSecond());
        request.set("MetricDataQueries", MAPPER.valueToTree(alarm("e+r").getMetrics()));
        JsonNode result = (JsonNode) json.handle("GetMetricData", request, REGION).getEntity();
        assertEquals(1, result.path("MetricDataResults").get(0).path("Values").size());
        assertEquals(25.0, JsonNodes.asDouble(result.path("MetricDataResults").get(0).path("Values").get(0), 0.0));
    }

    @Test
    @SuppressWarnings("unchecked")
    void sqsBacklogAlarmWithFillIsAcceptedAndEvaluatesFilledZerosInsteadOfMissingData() {
        AlarmEvaluator evaluator = new AlarmEvaluator(service, mock(Instance.class));
        try {
            // The evaluator reads the wall clock, so a scenario that straddles a minute boundary is re-run.
            for (int attempt = 0; attempt < 3; attempt++) {
                String queue = "dead-letters-" + attempt;
                long minute = Instant.now().getEpochSecond() / 60;
                Instant closed = Instant.ofEpochSecond(minute * 60 - 60);
                service.putMetricAlarm(backlogAlarm(queue), REGION);
                assertEquals("FILL(visible, 0) + FILL(notVisible, 0)",
                        stored().getMetrics().getFirst().expression());
                // A datum in the still-open period is neither evaluated nor allowed to stop the fill.
                putQueue(queue, "ApproximateNumberOfMessagesNotVisible", 9, closed.plusSeconds(60));
                // TreatMissingData=breaching would raise ALARM if any evaluated period were missing.
                evaluator.evaluate(stored());
                String empty = stored().getStateValue();
                putQueue(queue, "ApproximateNumberOfMessagesVisible", 4, closed);
                evaluator.evaluate(stored());
                String backlog = stored().getStateValue();
                if (Instant.now().getEpochSecond() / 60 == minute) {
                    assertEquals("OK", empty);
                    assertEquals("ALARM", backlog);
                    return;
                }
            }
            throw new AssertionError("Every attempt straddled a minute boundary");
        } finally {
            evaluator.stop();
        }
    }

    @ParameterizedTest
    @CsvSource({",1 2 3", "TimestampDescending,1 2 3", "TimestampAscending,3 2 1"})
    void bothProtocolsAnswerInTheOrderOfScanBy(String scanBy, String expected) throws Exception {
        for (int minutesAgo = 0; minutesAgo < 3; minutesAgo++) {
            service.putMetricData(NAMESPACE, List.of(MetricDatum.of("Depth", "Count", minutesAgo + 1, List.of(),
                    bucket.minusSeconds(60L * minutesAgo).getEpochSecond())), REGION);
        }
        Instant start = bucket.minusSeconds(120);
        ObjectNode request = MAPPER.createObjectNode().put("StartTime", start.getEpochSecond())
                .put("EndTime", bucket.plusSeconds(60).getEpochSecond());
        ObjectNode stat = request.putArray("MetricDataQueries").addObject().put("Id", "depth")
                .putObject("MetricStat").put("Period", 60).put("Stat", "Sum");
        stat.putObject("Metric").put("Namespace", NAMESPACE).put("MetricName", "Depth");
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.putSingle("StartTime", start.toString());
        parameters.putSingle("EndTime", bucket.plusSeconds(60).toString());
        parameters.putSingle("MetricDataQueries.member.1.Id", "depth");
        String prefix = "MetricDataQueries.member.1.MetricStat.";
        parameters.putSingle(prefix + "Metric.Namespace", NAMESPACE);
        parameters.putSingle(prefix + "Metric.MetricName", "Depth");
        parameters.putSingle(prefix + "Period", "60");
        parameters.putSingle(prefix + "Stat", "Sum");
        if (scanBy != null) {
            request.put("ScanBy", scanBy);
            parameters.putSingle("ScanBy", scanBy);
        }

        JsonNode result = ((JsonNode) json.handle("GetMetricData", request, REGION).getEntity())
                .path("MetricDataResults").get(0);
        Document xml = XmlParser.parseDocument(
                (String) query.handle("GetMetricData", parameters, REGION).getEntity());

        for (int place = 0; place < 3; place++) {
            int minutesAgo = Integer.parseInt(expected.split(" ")[place]) - 1;
            Instant at = bucket.minusSeconds(60L * minutesAgo);
            assertEquals(minutesAgo + 1.0, JsonNodes.asDouble(result.path("Values").get(place), 0.0));
            assertEquals(at.getEpochSecond(), JsonNodes.asLong(result.path("Timestamps").get(place), 0));
            assertEquals(String.valueOf(minutesAgo + 1.0), member(xml, "Values", place));
            assertEquals(at.toString(), member(xml, "Timestamps", place));
        }
    }

    @Test
    void bothProtocolsRefuseAnUnknownScanBy() {
        ObjectNode request = MAPPER.createObjectNode().put("ScanBy", "Newest")
                .put("StartTime", bucket.getEpochSecond()).put("EndTime", bucket.plusSeconds(60).getEpochSecond());
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.putSingle("ScanBy", "Newest");
        parameters.putSingle("StartTime", bucket.toString());
        parameters.putSingle("EndTime", bucket.plusSeconds(60).toString());
        String expected = "1 validation error detected: Value 'Newest' at 'scanBy' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [TimestampAscending, TimestampDescending]";
        assertEquals(expected, assertThrows(AwsException.class,
                () -> json.handle("GetMetricData", request, REGION)).getMessage());
        assertEquals(expected, assertThrows(AwsException.class,
                () -> query.handle("GetMetricData", parameters, REGION)).getMessage());
    }

    private static String member(Document xml, String list, int place) {
        return ((Element) xml.getElementsByTagName(list).item(0)).getElementsByTagName("member").item(place)
                .getTextContent();
    }

    @Test
    void getMetricDataFillsEveryPeriodOfTheRequestedRange() {
        putQueue("dead-letters", "ApproximateNumberOfMessagesVisible", 3, bucket);
        ObjectNode request = MAPPER.createObjectNode()
                .put("StartTime", bucket.minusSeconds(150).getEpochSecond())
                .put("EndTime", bucket.plusSeconds(60).getEpochSecond()).put("ScanBy", "TimestampAscending");
        request.set("MetricDataQueries", MAPPER.valueToTree(backlogAlarm("dead-letters").getMetrics()));
        JsonNode values = ((JsonNode) json.handle("GetMetricData", request, REGION).getEntity())
                .path("MetricDataResults").get(0).path("Values");
        assertEquals(4, values.size());
        assertEquals(3.0, JsonNodes.asDouble(values.get(3), 0.0));
        assertEquals(0.0, JsonNodes.asDouble(values.get(0), 0.0));
    }

    private void putQueue(String queue, String name, double value, Instant timestamp) {
        service.putMetricData("AWS/SQS", List.of(MetricDatum.of(name, "Count", value,
                List.of(new Dimension("QueueName", queue)), timestamp.getEpochSecond())), REGION);
    }

    private static MetricAlarm backlogAlarm(String queue) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("math");
        alarm.setMetrics(List.of(
                new AlarmMetricDataQuery("expr_1", "FILL(visible, 0) + FILL(notVisible, 0)", null, true,
                        null, null, null),
                queueMetric(queue, "visible", "ApproximateNumberOfMessagesVisible"),
                queueMetric(queue, "notVisible", "ApproximateNumberOfMessagesNotVisible")));
        alarm.setEvaluationPeriods(1);
        alarm.setThreshold(0.0);
        alarm.setComparisonOperator("GreaterThanThreshold");
        alarm.setTreatMissingData("breaching");
        alarm.setActionsEnabled(false);
        return alarm;
    }

    private static AlarmMetricDataQuery queueMetric(String queue, String id, String name) {
        return new AlarmMetricDataQuery(id, null, null, false, null, null,
                new AlarmMetricDataQuery.MetricStat(new AlarmMetricDataQuery.Metric("AWS/SQS", name,
                        List.of(new AlarmMetricDataQuery.MetricDimension("QueueName", queue))), 60, "Maximum",
                        null));
    }

    private void put(String name, double value) {
        service.putMetricData(NAMESPACE,
                List.of(MetricDatum.of(name, "Count", value, List.of(), bucket.getEpochSecond())), REGION);
    }

    private MetricAlarm stored() {
        return service.describeAlarms(List.of("math"), null, REGION).getFirst();
    }

    private static MetricAlarm alarm(String expression) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("math");
        alarm.setMetrics(List.of(
                new AlarmMetricDataQuery("answer", expression, null, true, null, null, null),
                metric("e", "Errors"), metric("r", "Requests")));
        alarm.setEvaluationPeriods(1);
        alarm.setThreshold(10.0);
        alarm.setComparisonOperator("GreaterThanThreshold");
        alarm.setTreatMissingData("notBreaching");
        alarm.setActionsEnabled(false);
        return alarm;
    }

    private static AlarmMetricDataQuery metric(String id, String name) {
        return new AlarmMetricDataQuery(id, null, null, false, null, null,
                new AlarmMetricDataQuery.MetricStat(
                        new AlarmMetricDataQuery.Metric(NAMESPACE, name, List.of()), 60, "Sum", null));
    }
}
