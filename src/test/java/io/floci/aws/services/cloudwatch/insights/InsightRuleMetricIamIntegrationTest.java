package io.floci.aws.services.cloudwatch.insights;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.CloudWatchException;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataQuery;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** GetMetricData reads a Contributor Insights rule only for who may also cloudwatch:GetInsightRuleReport of it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class InsightRuleMetricIamIntegrationTest {

    private static final String ACCOUNT = "555566668193";
    private static final String RULE_ARN = "arn:aws:cloudwatch:us-east-1:" + ACCOUNT + ":insight-rule/";
    private static final String METRIC_DATA = "cloudwatch:GetMetricData";
    private static final String REPORT = "cloudwatch:GetInsightRuleReport";
    private static final String DEFINITION = """
            {"Schema":{"Name":"CloudWatchLogRule","Version":1},"LogGroupNames":["/insight/metric"],"LogFormat":"JSON",
            "Contribution":{"Keys":["$.client"],"Filters":[]},"AggregateOn":"Count"}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String rule = "metric-" + UUID.randomUUID();
    private final Instant start = Instant.now().truncatedTo(ChronoUnit.MINUTES).minusSeconds(300);

    @BeforeEach
    void createRule() {
        CloudWatchClient root = client(ACCOUNT);
        cleanup.register(root::close);
        root.putInsightRule(request -> request.ruleName(rule).ruleDefinition(DEFINITION));
        cleanup.register(() -> root.deleteInsightRules(request -> request.ruleNames(rule)));
    }

    @Test
    void whoMayReadTheReportReadsItsMetric() {
        try (CloudWatchClient reader = client(userWith(IamTestPolicies.allow(
                "[\"" + METRIC_DATA + "\",\"" + REPORT + "\"]", "*")))) {
            assertEquals(List.of(0.0), read(reader, contributors(rule, true)));
        }
    }

    @Test
    void whoMayOnlyReadMetricsIsRefusedTheMetricOfARule() {
        String accessKey = userWith(IamTestPolicies.allow("\"" + METRIC_DATA + "\"", "*"));
        try (CloudWatchClient reader = client(accessKey)) {
            assertRefused(reader, rule, contributors(rule, true));
            assertRefused(reader, rule, contributors(rule, false), sum("rule + 1"));
            assertRefused(reader, "absent", contributors("absent", true));
        }

        given().header("Authorization", auth(accessKey, "monitoring"))
                .formParam("Action", "GetMetricData").formParam("Version", "2010-08-01")
                .formParam("StartTime", start.toString()).formParam("EndTime", start.plusSeconds(60).toString())
                .formParam("MetricDataQueries.member.1.Id", "rule").formParam("MetricDataQueries.member.1.Period", "60")
                .formParam("MetricDataQueries.member.1.Expression", expression(rule))
            .when()
                .post("/")
            .then()
                .statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"))
                .body(containsString("is not authorized to perform: " + REPORT + " on resource: " + RULE_ARN + rule));
    }

    @Test
    void theReportIsAskedOfEachRuleTheRequestNames() {
        String other = "other-" + UUID.randomUUID();
        try (CloudWatchClient reader = client(userWith(IamTestPolicies.allowAllBut(REPORT, RULE_ARN + rule,
                METRIC_DATA)))) {
            assertEquals(List.of(), read(reader, contributors(other, true)));
            assertRefused(reader, rule, contributors(other, false), sum(
                    "rule + INSIGHT_RULE_METRIC('" + rule + "', 'Sum')"));
        }
    }

    private void assertRefused(CloudWatchClient reader, String refusedRule, MetricDataQuery... queries) {
        CloudWatchException error = assertThrows(CloudWatchException.class, () -> read(reader, queries));
        assertEquals(403, error.statusCode());
        assertTrue(error.awsErrorDetails().errorCode().startsWith("AccessDenied"), error.awsErrorDetails().errorCode());
        String message = error.awsErrorDetails().errorMessage();
        assertTrue(message.contains("is not authorized to perform: " + REPORT + " on resource: " + RULE_ARN
                + refusedRule), message);
    }

    private List<Double> read(CloudWatchClient cloudWatch, MetricDataQuery... queries) {
        return cloudWatch.getMetricData(request -> request.startTime(start).endTime(start.plusSeconds(60))
                .metricDataQueries(queries)).metricDataResults().getFirst().values();
    }

    private static MetricDataQuery contributors(String ruleName, boolean returnData) {
        return MetricDataQuery.builder().id("rule").period(60).expression(expression(ruleName)).returnData(returnData)
                .build();
    }

    private static MetricDataQuery sum(String expression) {
        return MetricDataQuery.builder().id("sum").period(60).expression(expression).build();
    }

    private static String expression(String ruleName) {
        return "INSIGHT_RULE_METRIC(\"" + ruleName + "\", \"UniqueContributors\")";
    }

    private String userWith(String policy) {
        String name = "insight-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(ACCOUNT, "iam"), name);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), name, "p", policy);
        return credentials.accessKeyId();
    }

    private static CloudWatchClient client(String accessKey) {
        return AwsTestClients.create(CloudWatchClient.builder(), accessKey, Region.US_EAST_1);
    }
}
