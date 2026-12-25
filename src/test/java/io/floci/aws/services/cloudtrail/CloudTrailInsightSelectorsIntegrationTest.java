package io.floci.aws.services.cloudtrail;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.CloudTrailRequests.invokeCloudTrail;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

/** The Insights selectors and the aggregation of events of a trail, which Floci keeps and gives back. */
@QuarkusTest
class CloudTrailInsightSelectorsIntegrationTest {

    private final String trail = "insights-" + UUID.randomUUID().toString().substring(0, 8);
    private String arn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTrail() {
        arn = invokeCloudTrail("CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"insights-logs\"}")
                .then().statusCode(200).extract().path("TrailARN");
    }

    @AfterEach
    void deleteTrail() {
        invokeCloudTrail("DeleteTrail", "{\"Name\":\"" + trail + "\"}").then().statusCode(200);
    }

    @Test
    void insightsArePutReadAndTurnedOffByAnEmptyList() {
        refused("GetInsightSelectors", "", "InsightNotEnabledException");

        invokeCloudTrail("PutInsightSelectors", request("""
                "InsightSelectors":[{"InsightType":"ApiCallRateInsight"},
                {"InsightType":"ApiErrorRateInsight","EventCategories":["Management","Data"]}]"""))
                .then().statusCode(200)
                .body("TrailARN", equalTo(arn))
                .body("InsightSelectors.InsightType", equalTo(List.of("ApiCallRateInsight", "ApiErrorRateInsight")));
        invokeCloudTrail("GetInsightSelectors", "{\"TrailName\":\"" + arn + "\"}").then().statusCode(200)
                .body("TrailARN", equalTo(arn))
                .body("InsightSelectors", hasSize(2))
                .body("InsightSelectors[0].EventCategories", nullValue())
                .body("InsightSelectors[1].EventCategories", equalTo(List.of("Management", "Data")));
        hasInsightSelectors(true);

        // Neither the event selectors nor the settings of the trail take them away.
        invokeCloudTrail("PutEventSelectors", request("""
                "EventSelectors":[{"ReadWriteType":"All","IncludeManagementEvents":true}]""")).then().statusCode(200);
        invokeCloudTrail("UpdateTrail", "{\"Name\":\"" + trail + "\",\"EnableLogFileValidation\":true}")
                .then().statusCode(200);
        hasInsightSelectors(true);

        invokeCloudTrail("PutInsightSelectors", request("\"InsightSelectors\":[]")).then().statusCode(200)
                .body("InsightSelectors", hasSize(0));
        refused("GetInsightSelectors", "", "InsightNotEnabledException");
        hasInsightSelectors(false);
    }

    @Test
    void theAggregationOfDataEventsIsPutReadAndTurnedOffByAnEmptyList() {
        invokeCloudTrail("GetEventConfiguration", request("")).then().statusCode(200)
                .body("TrailARN", equalTo(arn))
                .body("AggregationConfigurations", hasSize(0));

        invokeCloudTrail("PutEventConfiguration", request("""
                "AggregationConfigurations":[{"EventCategory":"Data","Templates":["API_ACTIVITY","USER_ACTIONS"]}]"""))
                .then().statusCode(200)
                .body("TrailARN", equalTo(arn))
                .body("AggregationConfigurations[0].EventCategory", equalTo("Data"));
        // A request without them changes nothing.
        invokeCloudTrail("PutEventConfiguration", request("")).then().statusCode(200);
        invokeCloudTrail("GetEventConfiguration", request("")).then().statusCode(200)
                .body("AggregationConfigurations", hasSize(1))
                .body("AggregationConfigurations[0].Templates", equalTo(List.of("API_ACTIVITY", "USER_ACTIONS")));

        invokeCloudTrail("PutEventConfiguration", request("\"AggregationConfigurations\":[]")).then().statusCode(200);
        invokeCloudTrail("GetEventConfiguration", request("")).then().statusCode(200)
                .body("AggregationConfigurations", hasSize(0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PutInsightSelectors | InvalidParameterException |
            PutInsightSelectors | InvalidInsightSelectorsException | "InsightSelectors":[{"InsightType":"Other"}]
            PutInsightSelectors | InvalidInsightSelectorsException | "InsightSelectors":[{}]
            PutInsightSelectors | InvalidParameterException \
                | "InsightSelectors":[{"InsightType":"ApiCallRateInsight","EventCategories":["Insight"]}]
            PutInsightSelectors | InvalidParameterCombinationException | "InsightSelectors":[],"EventDataStore":"store"
            PutInsightSelectors | InvalidParameterCombinationException \
                | "InsightSelectors":[],"InsightsDestination":"store"
            GetInsightSelectors | InvalidParameterCombinationException | "EventDataStore":"store"
            PutEventConfiguration | InvalidParameterCombinationException | "MaxEventSize":"Large"
            PutEventConfiguration | InvalidParameterCombinationException | "ContextKeySelectors":[]
            PutEventConfiguration | InvalidParameterException \
                | "AggregationConfigurations":[{"EventCategory":"Management","Templates":["API_ACTIVITY"]}]
            PutEventConfiguration | InvalidParameterException \
                | "AggregationConfigurations":[{"EventCategory":"Data","Templates":[]}]
            PutEventConfiguration | InvalidParameterException \
                | "AggregationConfigurations":[{"EventCategory":"Data","Templates":["OTHER"]}]
            PutEventConfiguration | InvalidParameterException \
                | "AggregationConfigurations":[{"EventCategory":"Data","Templates":["API_ACTIVITY"]},\
            {"EventCategory":"Data","Templates":["API_ACTIVITY"]}]
            """)
    void aRequestThatSaysSomethingElseIsRefused(String action, String code, String members) {
        refused(action, members == null ? "" : members, code);
    }

    @ParameterizedTest
    @CsvSource({"PutInsightSelectors", "GetInsightSelectors", "PutEventConfiguration", "GetEventConfiguration"})
    void aTrailThatIsNotThereAndAnEventDataStoreAreRefused(String action) {
        invokeCloudTrail(action, "{\"TrailName\":\"" + trail + "-gone\",\"InsightSelectors\":[]}")
                .then().statusCode(400).body("__type", containsString("TrailNotFoundException"));
        invokeCloudTrail(action, "{\"EventDataStore\":\"store\",\"InsightSelectors\":[]}")
                .then().statusCode(400).body("__type", containsString("UnsupportedOperationException"));
    }

    private void hasInsightSelectors(boolean expected) {
        invokeCloudTrail("GetTrail", "{\"Name\":\"" + trail + "\"}").then().statusCode(200)
                .body("Trail.HasInsightSelectors", equalTo(expected));
    }

    private void refused(String action, String members, String code) {
        invokeCloudTrail(action, request(members)).then().statusCode(400).body("__type", containsString(code));
    }

    private String request(String members) {
        return "{\"TrailName\":\"" + trail + "\"" + (members.isEmpty() ? "" : "," + members) + "}";
    }
}
