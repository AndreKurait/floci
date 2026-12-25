package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LogsAuthorizationFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createRole;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement a log group's events reach a stream as the subscription filter's role, which has to trust
 * CloudWatch Logs for the group and allow the put.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SubscriptionStreamRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String LOGS = "logs.amazonaws.com";
    private static final String GROUP_ARN = "arn:aws:logs:" + REGION + ":" + ACCOUNT + ":log-group:%s:*";

    enum Stream {
        KINESIS("Kinesis", "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/", "kinesis:PutRecord"),
        FIREHOSE("Firehose", "arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/", "firehose:PutRecord");

        final String named;
        final String arnPrefix;
        final String action;

        Stream(String named, String arnPrefix, String action) {
            this.named = named;
            this.arnPrefix = arnPrefix;
            this.action = action;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectSpy
    KinesisService kinesis;
    @InjectSpy
    FirehoseService firehose;

    @TestHTTPResource
    URI baseUri;

    private final String group = uniqueName("streamed");
    private final String groupArn = GROUP_ARN.formatted(group);
    private final String stream = uniqueName("receiver");

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTheGroup() {
        doReturn("1").when(kinesis).putRecordForAccount(anyString(), eq(stream), any(), anyString(), anyString());
        doNothing().when(firehose).putRecord(anyString(), anyString(), eq(stream), any());
        logs("CreateLogGroup", Map.of("logGroupName", group)).statusCode(200);
        cleanup.register(() -> logs("DeleteLogGroup", Map.of("logGroupName", group)));
        logs("CreateLogStream", Map.of("logGroupName", group, "logStreamName", "app")).statusCode(200);
    }

    @ParameterizedTest
    @EnumSource(Stream.class)
    void aStreamIsSubscribedOnlyAsARoleThatMayPutForTheGroup(Stream kind) {
        String streamArn = kind.arnPrefix + stream;
        String may = policyOf(statement("Allow", kind.action, streamArn));

        assertRefused(streamArn, null,
                "destinationArn for vendor " + kind.named.toLowerCase(Locale.ROOT) + " cannot be used without roleArn");
        String undelivered = ("Could not deliver test message to specified %1$s stream. Check if the given %1$s stream "
                + "is in ACTIVE state.").formatted(kind.named);
        assertRefused(streamArn, role("untrusting", "events.amazonaws.com", groupArn, may), undelivered);
        assertRefused(streamArn, role("elsewhere", LOGS, GROUP_ARN.formatted(group + "-other"), may), undelivered);
        assertRefused(streamArn, role("unable", LOGS, groupArn,
                policyOf(statement("Allow", kind.action, streamArn + "-other"))),
                "Could not deliver test message to specified " + kind.named + " stream. User: arn:aws:sts::" + ACCOUNT
                        + ":assumed-role/" + stream + "-unable is not authorized to perform: " + kind.action
                        + " on resource: " + streamArn + " because no identity-based policy allows the " + kind.action
                        + " action");

        String able = role("able", LOGS, groupArn, may);
        subscribe(streamArn, able).statusCode(200);
        filters().body("subscriptionFilters.roleArn", contains(able));
        write();
        verifyDeliveries(kind, 1);
    }

    @ParameterizedTest
    @EnumSource(Stream.class)
    void aPermissionTakenFromTheRoleEndsTheDelivery(Stream kind) {
        String streamArn = kind.arnPrefix + stream;
        String may = policyOf(statement("Allow", kind.action, streamArn));
        subscribe(streamArn, role("able", LOGS, groupArn, may)).statusCode(200);
        putRolePolicy(policyOf(statement("Deny", kind.action, streamArn)));

        write();

        verifyDeliveries(kind, 0);
        putRolePolicy(may);
        write();
        verifyDeliveries(kind, 1);
    }

    private String role(String name, String trusted, String sourceArn, String policy) {
        return createRole(cleanup, port(), ACCOUNT, "/", stream + "-" + name, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                 "Action":"sts:AssumeRole","Condition":{"ArnLike":{"aws:SourceArn":"%s"}}}]}"""
                .formatted(trusted, sourceArn), policy);
    }

    private void putRolePolicy(String policy) {
        query(port(), auth(ACCOUNT, "iam"), "PutRolePolicy", "RoleName", stream + "-able", "PolicyName", "p",
                "PolicyDocument", policy).statusCode(200);
    }

    private void assertRefused(String streamArn, String roleArn, String message) {
        subscribe(streamArn, roleArn).statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo(message));
        filters().body("subscriptionFilters", empty());
    }

    private ValidatableResponse subscribe(String streamArn, String roleArn) {
        Map<String, Object> filter = new HashMap<>(Map.of("logGroupName", group, "filterName", "to-stream",
                "filterPattern", "", "destinationArn", streamArn));
        if (roleArn != null) {
            filter.put("roleArn", roleArn);
        }
        return logs("PutSubscriptionFilter", filter);
    }

    private ValidatableResponse filters() {
        return logs("DescribeSubscriptionFilters", Map.of("logGroupName", group)).statusCode(200);
    }

    private void write() {
        LogsAuthorizationFixtures.putEvent(port(), ACCOUNT, REGION, group, "app");
    }

    private void verifyDeliveries(Stream kind, int count) {
        switch (kind) {
            case KINESIS -> verify(kinesis, times(count))
                    .putRecordForAccount(eq(ACCOUNT), eq(stream), any(), eq("app"), eq(REGION));
            case FIREHOSE -> verify(firehose, times(count)).putRecord(eq(ACCOUNT), eq(REGION), eq(stream), any());
        }
    }

    private ValidatableResponse logs(String operation, Map<String, ?> body) {
        return LogsAuthorizationFixtures.call(port(), ACCOUNT, REGION, operation, body).then();
    }

    private int port() {
        return baseUri.getPort();
    }
}
