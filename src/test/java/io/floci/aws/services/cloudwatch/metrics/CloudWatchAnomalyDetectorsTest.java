package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The anomaly detector operations in the form and the JSON protocol. */
class CloudWatchAnomalyDetectorsTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final RegionResolver regions = new RegionResolver(REGION, "123456789012");
    private final CloudWatchAnomalyDetectorsHandler detectors = new CloudWatchAnomalyDetectorsHandler(
            new CloudWatchAnomalyDetectorsService(new InMemoryStorage<>(), new CloudWatchMetricsService(
                    new InMemoryStorage<>(), new InMemoryStorage<String, Alarm>(), regions), regions));
    private final CloudWatchMetricsQueryHandler query =
            new CloudWatchMetricsQueryHandler(null, null, null, null, detectors, null, null, null);
    private final CloudWatchMetricsJsonHandler json =
            new CloudWatchMetricsJsonHandler(null, null, null, MAPPER, null, detectors, null, null, null);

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
                "Dimensions": [{"Name": "Stage", "Value": "beta"}, {"Name": "Zone", "Value": "a"}]""";
        String ranges = "\"ExcludedTimeRanges\": [{\"StartTime\": 1782864000, \"EndTime\": 1782950399}]";
        assertEquals(MAPPER.readTree("{\"AnomalyDetectorId\": \"" + id + "\", " + metric
                + ", \"SingleMetricAnomalyDetector\": {" + metric + "}, "
                + "\"Configuration\": {" + ranges + ", \"MetricTimezone\": \"UTC\"}, "
                + "\"MetricCharacteristics\": {\"PeriodicSpikes\": true}, \"StateValue\": \"PENDING_TRAINING\"}"),
                described);

        assertEquals(id, body("PutAnomalyDetector", "{\"SingleMetricAnomalyDetector\": {" + metric + "}, "
                + "\"Configuration\": {" + ranges + "}}").path("AnomalyDetectorId").asString());
        XmlPath listed = form("DescribeAnomalyDetectors", "Namespace=Example&Dimensions.member.1.Name=Stage"
                + "&Dimensions.member.1.Value=beta");
        String member = "DescribeAnomalyDetectorsResponse.DescribeAnomalyDetectorsResult.AnomalyDetectors.member";
        assertEquals("Zone", listed.getString(member + ".Dimensions.member[1].Name"));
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
        "PutAnomalyDetector | {'Namespace': 'n', 'MetricName': 'm', 'Stat': 'Median'} | InvalidParameterValue",
        "PutAnomalyDetector | {'Stat': 'Sum', 'SingleMetricAnomalyDetector': {}} | InvalidParameterCombination",
        "PutAnomalyDetector | {'MetricMathAnomalyDetector': {}} | MissingParameter",
        "PutAnomalyDetector | {'MetricMathAnomalyDetector': {'MetricDataQueries': [{'Id': 'm1', 'ReturnData': false, "
                + "'MetricStat': {'Metric': {'Namespace': 'n', 'MetricName': 'm'}, 'Period': 60, 'Stat': 'Sum'}}]}} "
                + "| InvalidParameterValue",
        "PutAnomalyDetector | {'SingleMetricAnomalyDetector': {'AccountId': '210987654321', 'Namespace': 'n', "
                + "'MetricName': 'm', 'Stat': 'Sum'}} | InvalidParameterValue",
        "PutAnomalyDetector | {'Namespace': 'n', 'MetricName': 'm', 'Stat': 'Sum', "
                + "'Configuration': {'AdaptationSpeed': 'WARP'}} | InvalidParameterValue",
        "PutAnomalyDetector | {'Namespace': 'n', 'MetricName': 'm', 'Stat': 'Sum', "
                + "'Configuration': {'ExcludedTimeRanges': [{'StartTime': 1}]}} | MissingParameter",
        "DescribeAnomalyDetectors | {'AnomalyDetectorIds': ['a'], 'Namespace': 'n'} | InvalidParameterCombination",
        "DescribeAnomalyDetectors | {'MaxResults': 101} | InvalidParameterValue",
        "DescribeAnomalyDetectors | {'NextToken': 'x'} | InvalidNextToken",
        "DeleteAnomalyDetector | {'AnomalyDetectorId': 'a', 'Stat': 'Sum'} | InvalidParameterCombination",
        "DeleteAnomalyDetector | {'AnomalyDetectorId': 'a'} | ResourceNotFoundException"})
    void aRequestThatDoesNotFitIsRefused(String operation, String request, String code) {
        assertRefused(operation, request.replace('\'', '"'), code);
        assertEquals(0, body("DescribeAnomalyDetectors", "{}").path("AnomalyDetectors").size());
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
