package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The keys of each metric that a request names, whatever the protocol and wherever the metric stands in the request. */
class MetricConditionKeysTest {

    private static final String PUT = "cloudwatch:PutMetricData";
    private static final Map<String, List<String>> LATENCY = Map.of("example:namespace", List.of("Example/Service"),
            "example:metricname", List.of("Latency"), "example:dimensions", List.of("TenantId", "Host"),
            "example:dimension/TenantId", List.of("tenant-1"), "example:dimension/Host", List.of("a"));
    private static final Map<String, List<String>> ERRORS = Map.of("example:namespace", List.of("Example/Service"),
            "example:metricname", List.of("Errors"));

    @Test
    void aQueryRequestGivesEveryMetricItNumbersASetOfItsOwn() {
        assertEquals(List.of(ERRORS, LATENCY), MetricConditionKeys.ofForm("example", PUT, Map.of(
                "Action", "PutMetricData", "Namespace", "Example/Service",
                "MetricData.member.3.MetricName", "Latency",
                "MetricData.member.3.Dimensions.member.1.Name", "TenantId",
                "MetricData.member.3.Dimensions.member.1.Value", "tenant-1",
                "MetricData.member.3.Dimensions.member.2.Name", "Host",
                "MetricData.member.3.Dimensions.member.2.Value", "a",
                "EntityMetricData.member.1.MetricData.member.1.MetricName", "Errors")));
    }

    @Test
    void aJsonRequestGivesEveryMetricASetOfItsOwn() throws Exception {
        assertEquals(List.of(LATENCY, ERRORS), MetricConditionKeys.ofBody("example", PUT,
                JacksonConfig.jsonMapper().readTree("""
                        {"Namespace":"Example/Service",
                         "MetricData":[{"MetricName":"Latency","Dimensions":[
                          {"Name":"TenantId","Value":"tenant-1"},{"Name":"Host","Value":"a"}]}],
                         "EntityMetricData":[{"MetricData":[{"MetricName":"Errors","Dimensions":[]}]}]}""")));
    }

    @Test
    void aStatisticsRequestIsAboutOneMetric() throws Exception {
        String statistics = "cloudwatch:GetMetricStatistics";
        assertEquals(List.of(LATENCY), MetricConditionKeys.ofForm("example", statistics, Map.of(
                "Namespace", "Example/Service", "MetricName", "Latency",
                "Dimensions.member.1.Name", "TenantId", "Dimensions.member.1.Value", "tenant-1",
                "Dimensions.member.2.Name", "Host", "Dimensions.member.2.Value", "a")));
        assertEquals(List.of(ERRORS), MetricConditionKeys.ofBody("example", statistics, JacksonConfig.jsonMapper()
                .readTree("{\"Namespace\":\"Example/Service\",\"MetricName\":\"Errors\"}")));
    }
}
