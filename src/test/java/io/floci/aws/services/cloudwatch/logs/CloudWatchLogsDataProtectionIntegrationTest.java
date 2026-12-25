package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DataProtectionPolicies;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.DataProtectionStatus;
import software.amazon.awssdk.services.cloudwatchlogs.model.GetDataProtectionPolicyResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.GetQueryResultsResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.InheritedProperty;
import software.amazon.awssdk.services.cloudwatchlogs.model.InvalidParameterException;
import software.amazon.awssdk.services.cloudwatchlogs.model.LogGroup;
import software.amazon.awssdk.services.cloudwatchlogs.model.LogGroupClass;
import software.amazon.awssdk.services.cloudwatchlogs.model.OutputLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.PolicyType;
import software.amazon.awssdk.services.cloudwatchlogs.model.PutDataProtectionPolicyResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.Scope;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the data protection policies of a log group and of its account mask, and where the data can be read. */
@QuarkusTest
class CloudWatchLogsDataProtectionIntegrationTest {

    private static final String ACCOUNT = "555566668191";
    private static final String STREAM = "stream";
    private static final String EMAIL = DataProtectionPolicies.masking("EmailAddress");

    private final String group = "/data-protection/" + UUID.randomUUID();
    private CloudWatchLogsClient logs;
    private long now;

    @BeforeEach
    void createGroup() {
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), ACCOUNT, Region.US_EAST_1);
        now = System.currentTimeMillis();
        logs.createLogGroup(request -> request.logGroupName(group));
        logs.createLogStream(request -> request.logGroupName(group).logStreamName(STREAM));
    }

    @AfterEach
    void deleteGroup() {
        logs.deleteLogGroup(request -> request.logGroupName(group));
        logs.close();
    }

    @Test
    void eventsAreMaskedFromThePolicyOnUntilItIsDeleted() {
        put("old a@b.com");
        assertNull(describe().dataProtectionStatus());
        PutDataProtectionPolicyResponse put = logs.putDataProtectionPolicy(request -> request
                .logGroupIdentifier(group).policyDocument(EMAIL));
        assertEquals(group, put.logGroupIdentifier());
        assertEquals(EMAIL, put.policyDocument());
        put("new a@b.com");

        GetDataProtectionPolicyResponse held = logs.getDataProtectionPolicy(request -> request
                .logGroupIdentifier(describe().logGroupArn()));
        assertEquals(EMAIL, held.policyDocument());
        assertEquals(put.lastUpdatedTime(), held.lastUpdatedTime());
        assertEquals(DataProtectionStatus.ACTIVATED, describe().dataProtectionStatus());
        assertEquals(List.of("old a@b.com", "new *******"), messages(false));
        assertEquals(List.of("old a@b.com", "new a@b.com"), messages(true));

        logs.deleteDataProtectionPolicy(request -> request.logGroupIdentifier(group));
        put("last a@b.com");
        assertNull(logs.getDataProtectionPolicy(request -> request.logGroupIdentifier(group)).policyDocument());
        assertEquals(DataProtectionStatus.DELETED, describe().dataProtectionStatus());
        assertEquals(List.of("old a@b.com", "new *******", "last a@b.com"), messages(false));
    }

    @Test
    void aFilterPatternFindsWhatTheReaderIsShown() {
        logs.putDataProtectionPolicy(request -> request.logGroupIdentifier(group).policyDocument(EMAIL));
        put("sent to a@b.com");

        assertEquals(List.of(), filtered("\"a@b.com\"", false));
        assertEquals(List.of("sent to *******"), filtered("sent", false));
        assertEquals(List.of("sent to a@b.com"), filtered("\"a@b.com\"", true));
    }

    @Test
    void aQueryShowsTheDataOnlyWhereItUnmasksTheMessage() {
        logs.putDataProtectionPolicy(request -> request.logGroupIdentifier(group).policyDocument(EMAIL));
        put("{\"to\":\"a@b.com\"}");

        assertEquals(List.of("{\"to\":\"*******\"}"), queried("fields @message", "@message"));
        assertEquals(List.of("*******"), queried("fields to", "to"));
        assertEquals(List.of(), queried("fields @message | filter @message like /a@b/", "@message"));
        assertEquals(List.of("{\"to\":\"a@b.com\"}"), queried("fields unmask(@message)", "unmask(@message)"));
        String both = "fields @message as shown, unmask(@message) as plain | filter plain like /a@b/";
        assertEquals(List.of("{\"to\":\"a@b.com\"}"), queried(both, "plain"));
        assertEquals(List.of("{\"to\":\"*******\"}"), queried(both, "shown"));
        assertEquals(List.of(), queried(both + " | filter shown like /a@b/", "shown"));
        assertEquals(List.of("1"), queried("fields unmask(@message) as plain | filter plain like /a@b/"
                + " | stats count(*) as n by plain", "n"));
    }

    @Test
    void aMetricFilterReadsTheMaskedEvent() {
        try (CloudWatchClient metrics = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            logs.putDataProtectionPolicy(request -> request.logGroupIdentifier(group).policyDocument(EMAIL));
            for (String pattern : List.of("\"a@b.com\"", "sent")) {
                logs.putMetricFilter(request -> request.logGroupName(group).filterName("f" + pattern.length())
                        .filterPattern(pattern).metricTransformations(metric -> metric.metricNamespace(group)
                                .metricName("m" + pattern.length()).metricValue("1")));
            }
            put("sent to a@b.com");

            await().untilAsserted(() -> assertEquals(1.0, sum(metrics, "m4")));
            assertEquals(0.0, sum(metrics, "m9"));
        }
    }

    @Test
    void theAccountsPolicyMasksInEveryGroupBesideTheGroupsOwn() {
        String name = "policy-" + UUID.randomUUID();
        logs.putAccountPolicy(request -> request.policyName(name).policyType(PolicyType.DATA_PROTECTION_POLICY)
                .policyDocument(EMAIL).scope(Scope.ALL));
        try {
            assertEquals(List.of(InheritedProperty.ACCOUNT_DATA_PROTECTION), describe().inheritedProperties());
            put("a@b.com 10.0.0.1");
            logs.putDataProtectionPolicy(request -> request.logGroupIdentifier(group)
                    .policyDocument(DataProtectionPolicies.masking("IpAddress")));
            put("a@b.com 10.0.0.1");
            assertEquals(List.of("******* 10.0.0.1", "******* ********"), messages(false));
        } finally {
            logs.deleteAccountPolicy(request -> request.policyName(name)
                    .policyType(PolicyType.DATA_PROTECTION_POLICY));
        }
        put("a@b.com 10.0.0.1");
        assertEquals("a@b.com ********", messages(false).getLast());
        assertTrue(describe().inheritedProperties().isEmpty());
    }

    @Test
    void aPolicyThatIsNoneAndAMissingGroupAreRefused() {
        assertThrows(InvalidParameterException.class, () -> logs.putDataProtectionPolicy(request -> request
                .logGroupIdentifier(group).policyDocument("{}")));
        assertThrows(InvalidParameterException.class, () -> logs.putAccountPolicy(request -> request.policyName("p")
                .policyType(PolicyType.DATA_PROTECTION_POLICY).policyDocument("{}").scope(Scope.ALL)));
        assertNull(describe().dataProtectionStatus());
        String other = group + "-other";
        String missing = "Log group '" + other + "' for owner '" + ACCOUNT + "' cannot be found";
        assertRefused("ResourceNotFoundException", missing, () -> logs.putDataProtectionPolicy(request -> request
                .logGroupIdentifier(other).policyDocument(EMAIL)));
        assertRefused("ResourceNotFoundException", missing, () -> logs.getDataProtectionPolicy(request -> request
                .logGroupIdentifier(other)));
        assertRefused("ResourceNotFoundException", missing, () -> logs.deleteDataProtectionPolicy(request -> request
                .logGroupIdentifier(other)));
    }

    @Test
    void anIdentifierThatIsNoneIsRefusedAsOnAws() {
        String arn = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + group;
        assertRefused("ValidationException", "1 validation error detected: Value at 'logGroupIdentifier' failed to "
                        + "satisfy constraint: Member must satisfy regular expression pattern: [\\w#+=/:,.@-]*",
                () -> logs.deleteDataProtectionPolicy(request -> request.logGroupIdentifier(group + "!")));
        assertRefused("InvalidParameterException",
                "Invalid LogGroup or LogStream, both must have length less than or equal to 512.",
                () -> logs.deleteDataProtectionPolicy(request -> request.logGroupIdentifier("x".repeat(513))));
        assertRefused("ValidationException", "Could not parse value as a valid ARN.",
                () -> logs.deleteDataProtectionPolicy(request -> request
                        .logGroupIdentifier(arn + "x".repeat(2049 - arn.length()))));
    }

    @Test
    void aDeliveryGroupHasNoPolicyAndAnInfrequentAccessOneMay() {
        String delivery = group + "-delivery";
        String infrequent = group + "-infrequent";
        logs.createLogGroup(request -> request.logGroupName(delivery).logGroupClass(LogGroupClass.DELIVERY));
        logs.createLogGroup(request -> request.logGroupName(infrequent)
                .logGroupClass(LogGroupClass.INFREQUENT_ACCESS));
        try {
            String refusal = "This operation is only supported on the Standard log class.";
            assertRefused("ValidationException", refusal, () -> logs.putDataProtectionPolicy(request -> request
                    .logGroupIdentifier(delivery).policyDocument(EMAIL)));
            assertRefused("ValidationException", refusal, () -> logs.getDataProtectionPolicy(request -> request
                    .logGroupIdentifier(delivery)));
            logs.putDataProtectionPolicy(request -> request.logGroupIdentifier(infrequent).policyDocument(EMAIL));
            assertEquals(EMAIL, logs.getDataProtectionPolicy(request -> request.logGroupIdentifier(infrequent))
                    .policyDocument());
        } finally {
            logs.deleteLogGroup(request -> request.logGroupName(delivery));
            logs.deleteLogGroup(request -> request.logGroupName(infrequent));
        }
    }

    private static void assertRefused(String code, String message, Executable call) {
        CloudWatchLogsException refused = assertThrows(CloudWatchLogsException.class, call);
        assertEquals(code, refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
    }

    private void put(String message) {
        now++;
        logs.putLogEvents(request -> request.logGroupName(group).logStreamName(STREAM)
                .logEvents(event -> event.timestamp(now).message(message)));
    }

    private LogGroup describe() {
        return logs.describeLogGroups(request -> request.logGroupNamePrefix(group)).logGroups().getFirst();
    }

    private List<String> messages(boolean unmask) {
        return logs.getLogEvents(request -> request.logGroupName(group).logStreamName(STREAM).startFromHead(true)
                .unmask(unmask)).events().stream().map(OutputLogEvent::message).toList();
    }

    private List<String> filtered(String pattern, boolean unmask) {
        return logs.filterLogEvents(request -> request.logGroupName(group).filterPattern(pattern).unmask(unmask))
                .events().stream().map(event -> event.message()).toList();
    }

    private List<String> queried(String query, String field) {
        String id = logs.startQuery(request -> request.logGroupName(group).startTime(now / 1000 - 60)
                .endTime(now / 1000 + 60).queryString(query)).queryId();
        GetQueryResultsResponse results = logs.getQueryResults(request -> request.queryId(id));
        assertEquals("Complete", results.statusAsString());
        return results.results().stream().map(row -> row.stream().filter(each -> each.field().equals(field))
                .findFirst().orElseThrow().value()).toList();
    }

    private double sum(CloudWatchClient metrics, String metric) {
        return metrics.getMetricStatistics(request -> request.namespace(group).metricName(metric)
                .startTime(Instant.ofEpochMilli(now).minusSeconds(120))
                .endTime(Instant.ofEpochMilli(now).plusSeconds(120)).period(60).statistics(Statistic.SUM))
                .datapoints().stream().mapToDouble(point -> point.sum()).sum();
    }
}
