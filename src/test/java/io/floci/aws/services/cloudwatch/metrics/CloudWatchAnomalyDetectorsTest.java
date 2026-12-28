package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The anomaly detector operations in the form and the JSON protocol. */
class CloudWatchAnomalyDetectorsTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final RegionResolver regions = new RegionResolver(REGION, "123456789012");
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory("123456789012");
    private final CloudWatchDetectorsAndRulesHandler detectors = new CloudWatchDetectorsAndRulesHandler(
            new AnomalyDetectorService(storage, new CloudWatchMetricsService(new InMemoryStorage<>(),
                    new InMemoryStorage<String, Alarm>(), regions), regions), null, regions, MAPPER);
    private final CloudWatchMetricsQueryHandler query =
            new CloudWatchMetricsQueryHandler(null, null, null, null, null, null, null, detectors);
    private final CloudWatchMetricsJsonHandler json =
            new CloudWatchMetricsJsonHandler(null, null, null, MAPPER, null, null, null, null, detectors);

    @Test
    void bothProtocolsReachTheOneModelOfAMetric() {
        String id = form("PutAnomalyDetector", "Namespace=Example&MetricName=Latency&Stat=TM(5%:95%)"
                + "&Dimensions.member.2.Name=Stage&Dimensions.member.2.Value=beta"
                + "&Dimensions.member.1.Name=Zone&Dimensions.member.1.Value=a"
                + "&Configuration.ExcludedTimeRanges.member.1.StartTime=2026-07-01T00:00:00Z"
                + "&Configuration.ExcludedTimeRanges.member.1.EndTime=2026-07-01T23:59:59Z"
                + "&Configuration.MetricTimezone=UTC&MetricCharacteristics.PeriodicSpikes=true")
                .getString("PutAnomalyDetectorResponse.PutAnomalyDetectorResult.AnomalyDetectorId");

        JsonNode described = body("DescribeAnomalyDetectors", "{}").path("AnomalyDetectors").get(0);
        String metric = """
                "Namespace": "Example", "MetricName": "Latency", "Stat": "TM(5%:95%)",
                "Dimensions": [{"Name": "Zone", "Value": "a"}, {"Name": "Stage", "Value": "beta"}]""";
        String ranges = "\"ExcludedTimeRanges\": [{\"StartTime\": 1782864000.0, \"EndTime\": 1782950399.0}]";
        assertEquals(MAPPER.readTree("{\"AnomalyDetectorId\": \"" + id + "\", " + metric
                + ", \"SingleMetricAnomalyDetector\": {\"AccountId\": \"123456789012\", " + metric + "}, "
                + "\"Configuration\": {" + ranges + ", \"MetricTimezone\": \"UTC\"}, "
                + "\"MetricCharacteristics\": {\"PeriodicSpikes\": true}, \"StateValue\": \"PENDING_TRAINING\"}"),
                described);

        assertEquals(id, body("PutAnomalyDetector", "{\"SingleMetricAnomalyDetector\": {" + metric + "}, "
                + "\"Configuration\": {" + ranges + "}}").path("AnomalyDetectorId").asString());
        XmlPath listed = form("DescribeAnomalyDetectors", "Namespace=Example&Dimensions.member.1.Name=Stage"
                + "&Dimensions.member.1.Value=beta");
        String member = "DescribeAnomalyDetectorsResponse.DescribeAnomalyDetectorsResult.AnomalyDetectors.member";
        assertEquals("Stage", listed.getString(member + ".Dimensions.member[1].Name"));
        assertEquals("2026-07-01T23:59:59Z",
                listed.getString(member + ".Configuration.ExcludedTimeRanges.member.EndTime"));
        assertEquals("", listed.getString(member + ".Configuration.MetricTimezone"));
        assertEquals(0, body("DescribeAnomalyDetectors", "{\"Namespace\": \"Other\"}").path("AnomalyDetectors").size());

        form("DeleteAnomalyDetector", "AnomalyDetectorId=" + id);
        assertRefused("DeleteAnomalyDetector", "{" + metric + "}", "ResourceNotFoundException");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "PutAnomalyDetector | {'MetricName': 'm', 'Stat': 'Sum'} | MissingParameter",
        "PutAnomalyDetector | {'Namespace': 'n', 'MetricName': 'm', 'Stat': 'Median'} | ValidationError",
        "PutAnomalyDetector | {'Stat': 'Sum', 'SingleMetricAnomalyDetector': {}} | InvalidParameterCombination",
        "PutAnomalyDetector | {'MetricMathAnomalyDetector': {}} | MissingParameter",
        "PutAnomalyDetector | {'MetricMathAnomalyDetector': {'MetricDataQueries': [{'Id': 'm1', 'ReturnData': false, "
                + "'MetricStat': {'Metric': {'Namespace': 'n', 'MetricName': 'm'}, 'Period': 60, 'Stat': 'Sum'}}]}} "
                + "| ValidationError",
        "PutAnomalyDetector | {'MetricMathAnomalyDetector': {'MetricDataQueries': [{'Id': 'e1', "
                + "'Expression': 'm1 *'}]}} | InvalidParameterValue",
        "PutAnomalyDetector | {'Namespace': 'n', 'MetricName': 'm', 'Stat': 'Sum', "
                + "'Configuration': {'AdaptationSpeed': 'WARP'}} | ValidationError",
        "PutAnomalyDetector | {'Namespace': 'n', 'MetricName': 'm', 'Stat': 'Sum', "
                + "'Configuration': {'ExcludedTimeRanges': [{'StartTime': 1}]}} | ValidationError",
        "DescribeAnomalyDetectors | {'AnomalyDetectorIds': ['a'], 'Namespace': 'n'} | InvalidParameterCombination",
        "DescribeAnomalyDetectors | {'MaxResults': 101} | InvalidParameterValue",
        "DescribeAnomalyDetectors | {'NextToken': 'x'} | InvalidNextToken",
        "DeleteAnomalyDetector | {'AnomalyDetectorId': 'a', 'Stat': 'Sum'} | InvalidParameterCombination",
        "DeleteAnomalyDetector | {'AnomalyDetectorId': 'a'} | ResourceNotFoundException"})
    void aRequestThatDoesNotFitIsRefused(String operation, String request, String code) {
        assertRefused(operation, request.replace('\'', '"'), code);
        assertEquals(0, body("DescribeAnomalyDetectors", "{}").path("AnomalyDetectors").size());
    }

    /** They have random IDs, by which a stack knows its detector, and no account. */
    @Test
    void theDetectorsOfAnEarlierVersionKeepTheirIds() {
        String metric = "{\"Namespace\": \"Example\", \"MetricName\": \"Latency\", \"Stat\": \"p90\", "
                + "\"Dimensions\": [{\"Name\": \"Zone\", \"Value\": \"a\"}]}";
        String queries = "{\"MetricDataQueries\": [{\"Id\": \"m1\", \"ReturnData\": true, \"MetricStat\": {\"Period\": 60, "
                + "\"Stat\": \"Sum\", \"Metric\": {\"Namespace\": \"Example\", \"MetricName\": \"Errors\"}}}]}";
        String configuration = "{\"ExcludedTimeRanges\": [{\"StartTime\": 1782864000.0, \"EndTime\": 1782950399.0}], "
                + "\"MetricTimezone\": \"UTC\", \"AdaptationSpeed\": \"SLOW\"}";
        store("{\"id\": \"7c1d\", \"subject\": {\"SingleMetricAnomalyDetector\": " + metric + "}, \"configuration\": "
                + configuration + ", \"characteristics\": {\"PeriodicSpikes\": true}}");
        store("{\"id\": \"9f2e\", \"subject\": {\"MetricMathAnomalyDetector\": " + queries
                + "}, \"configuration\": {\"ExcludedTimeRanges\": []}}");

        JsonNode single = body("DescribeAnomalyDetectors", "{\"AnomalyDetectorIds\": [\"7c1d\"]}")
                .at("/AnomalyDetectors/0");
        assertEquals("123456789012", single.at("/SingleMetricAnomalyDetector/AccountId").asString());
        assertEquals("a", single.at("/Dimensions/0/Value").asString());
        assertEquals(1782950399, single.at("/Configuration/ExcludedTimeRanges/0/EndTime").asLong());
        assertEquals("SLOW", single.at("/Configuration/AdaptationSpeed").asString());
        assertTrue(single.at("/MetricCharacteristics/PeriodicSpikes").asBoolean());

        assertEquals("7c1d", body("PutAnomalyDetector", metric).path("AnomalyDetectorId").asString());
        assertEquals("9f2e", body("PutAnomalyDetector", "{\"MetricMathAnomalyDetector\": " + queries + "}")
                .path("AnomalyDetectorId").asString());
        assertTrue(detectors.isDetectorOn("7c1d", MAPPER.readTree(metric), REGION));
        assertEquals(Optional.empty(), detectors.createDetector(MAPPER.readTree(metric), REGION));
        body("DeleteAnomalyDetector", metric);
        body("DeleteAnomalyDetector", "{\"AnomalyDetectorId\": \"9f2e\"}");
        assertRefused("DeleteAnomalyDetector", "{\"AnomalyDetectorId\": \"7c1d\"}", "ResourceNotFoundException");
    }

    private void store(String detector) {
        AnomalyDetector stored = MAPPER.readValue(detector, AnomalyDetector.class);
        storage.create("cloudwatchmetrics", "cwanomalydetectors.json",
                new TypeReference<Map<String, AnomalyDetector>>() {}).put(REGION + "::" + stored.id(), stored);
    }

    private void assertRefused(String operation, String request, String code) {
        assertEquals(code, assertThrows(AwsException.class, () -> body(operation, request)).getErrorCode());
    }

    private JsonNode body(String operation, String request) {
        return MAPPER.readTree(json.handle(operation, MAPPER.readTree(request), REGION).getEntity().toString());
    }

    private XmlPath form(String operation, String parameters) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        for (String parameter : parameters.split("&")) {
            String[] parts = parameter.split("=", 2);
            form.putSingle(parts[0], parts[1]);
        }
        return XmlPath.from(query.handle(operation, form, REGION).getEntity().toString());
    }
}
