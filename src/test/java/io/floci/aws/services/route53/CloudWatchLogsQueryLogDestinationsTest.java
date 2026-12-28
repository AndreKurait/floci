package io.floci.aws.services.route53;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.LogGroupDeliveryPolicies;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudWatchLogsQueryLogDestinationsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ZONE = "Z0123456789ABCDEFGHIJ";
    private static final String GROUP = "/aws/route53/example";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + GROUP;

    private final CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

    private CloudWatchLogsQueryLogDestinations destinations(String region, String partition, boolean enforcing) {
        when(config.services().iam().enforcementEnabled()).thenReturn(enforcing);
        return new CloudWatchLogsQueryLogDestinations(logs, new LogGroupDeliveryPolicies(config, logs,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper())), new RegionResolver(region, ACCOUNT, partition));
    }

    private static ResourcePolicy policy(String partition, String region, String sourceZone) {
        ResourcePolicy policy = new ResourcePolicy();
        policy.setPolicyName("route53-query-logging");
        policy.setPolicyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"route53.amazonaws.com\"},"
                + "\"Action\":[\"logs:CreateLogStream\",\"logs:PutLogEvents\"],"
                + "\"Resource\":\"arn:" + partition + ":logs:" + region + ":" + ACCOUNT + ":log-group:/aws/route53/*\","
                + "\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"arn:" + partition + ":route53:::hostedzone/"
                + sourceZone + "\"},\"StringEquals\":{\"aws:SourceAccount\":\"" + ACCOUNT + "\"}}}]}");
        return policy;
    }

    private void groupExists(String region) {
        when(logs.logGroupExists(GROUP, region)).thenReturn(true);
    }

    @Test
    void aGroupThatAPolicyOpensToTheZoneIsAccepted() {
        groupExists("us-east-1");
        when(logs.describeResourcePolicies("us-east-1")).thenReturn(List.of(policy("aws", "us-east-1", ZONE)));

        assertDoesNotThrow(() -> destinations("us-east-1", "aws", true).requireDeliverable(GROUP_ARN, ZONE));
    }

    @Test
    void aPolicyThatOpensTheGroupOnlyToRequestsSentOverTlsAcceptsRoute53sOwnWrite() {
        groupExists("us-east-1");
        ResourcePolicy overTls = policy("aws", "us-east-1", ZONE);
        overTls.setPolicyDocument(overTls.getPolicyDocument().replace("\"StringEquals\":{",
                "\"Bool\":{\"aws:SecureTransport\":\"true\"},\"StringEquals\":{"));
        when(logs.describeResourcePolicies("us-east-1")).thenReturn(List.of(overTls));

        assertDoesNotThrow(() -> destinations("us-east-1", "aws", true).requireDeliverable(GROUP_ARN, ZONE));
    }

    @Test
    void aDenyOfRequestsNotSentOverTlsDoesNotRefuseRoute53sOwnWrite() {
        groupExists("us-east-1");
        ResourcePolicy denyPlain = new ResourcePolicy();
        denyPlain.setPolicyName("only-tls");
        denyPlain.setPolicyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                + "\"Principal\":\"*\",\"Action\":\"logs:*\",\"Resource\":\"*\","
                + "\"Condition\":{\"BoolIfExists\":{\"aws:SecureTransport\":\"false\"}}}]}");
        when(logs.describeResourcePolicies("us-east-1"))
                .thenReturn(List.of(policy("aws", "us-east-1", ZONE), denyPlain));

        assertDoesNotThrow(() -> destinations("us-east-1", "aws", true).requireDeliverable(GROUP_ARN, ZONE));
    }

    @Test
    void aGroupArnWithAllStreamsIsTheSameGroup() {
        groupExists("us-east-1");
        when(logs.describeResourcePolicies("us-east-1")).thenReturn(List.of(policy("aws", "us-east-1", ZONE)));

        assertDoesNotThrow(() -> destinations("us-east-1", "aws", true).requireDeliverable(GROUP_ARN + ":*", ZONE));
    }

    @Test
    void aPolicyScopedToTheGroupIsRead() {
        groupExists("us-east-1");
        when(logs.describeResourcePolicies(true, GROUP_ARN, "us-east-1"))
                .thenReturn(List.of(policy("aws", "us-east-1", ZONE)));

        assertDoesNotThrow(() -> destinations("us-east-1", "aws", true).requireDeliverable(GROUP_ARN, ZONE));
    }

    @Test
    void aGroupWithoutAPolicyIsRefusedWhenEnforcing() {
        groupExists("us-east-1");

        AwsException error = assertThrows(AwsException.class,
                () -> destinations("us-east-1", "aws", true).requireDeliverable(GROUP_ARN, ZONE));

        assertEquals("InsufficientCloudWatchLogsResourcePolicy", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void aPolicyForAnotherZoneIsRefused() {
        groupExists("us-east-1");
        when(logs.describeResourcePolicies("us-east-1")).thenReturn(List.of(policy("aws", "us-east-1", "ZOTHER")));

        AwsException error = assertThrows(AwsException.class,
                () -> destinations("us-east-1", "aws", true).requireDeliverable(GROUP_ARN, ZONE));

        assertEquals("InsufficientCloudWatchLogsResourcePolicy", error.getErrorCode());
    }

    @Test
    void aGroupWithoutAPolicyIsAcceptedWithoutEnforcement() {
        groupExists("us-east-1");

        assertDoesNotThrow(() -> destinations("us-east-1", "aws", false).requireDeliverable(GROUP_ARN, ZONE));
    }

    @Test
    void aGroupThatDoesNotExistIsRefused() {
        AwsException error = assertThrows(AwsException.class,
                () -> destinations("us-east-1", "aws", false).requireDeliverable(GROUP_ARN, ZONE));

        assertEquals("NoSuchCloudWatchLogsLogGroup", error.getErrorCode());
        assertEquals(404, error.getHttpStatus());
    }

    @Test
    void aGroupOfAnotherAccountIsRefused() {
        groupExists("us-east-1");

        AwsException error = assertThrows(AwsException.class, () -> destinations("us-east-1", "aws", false)
                .requireDeliverable("arn:aws:logs:us-east-1:111122223333:log-group:" + GROUP, ZONE));

        assertEquals("NoSuchCloudWatchLogsLogGroup", error.getErrorCode());
    }

    @Test
    void aValueThatIsNotALogGroupArnIsInvalidInput() {
        AwsException notAnArn = assertThrows(AwsException.class,
                () -> destinations("us-east-1", "aws", false).requireDeliverable(GROUP, ZONE));
        AwsException otherService = assertThrows(AwsException.class, () -> destinations("us-east-1", "aws", false)
                .requireDeliverable("arn:aws:sns:us-east-1:" + ACCOUNT + ":topic", ZONE));

        assertEquals("InvalidInput", notAnArn.getErrorCode());
        assertEquals("InvalidInput", otherService.getErrorCode());
    }

    @Test
    void theZoneAndTheGroupOfAChinaDeploymentCarryItsPartition() {
        when(logs.logGroupExists(GROUP, "cn-north-1")).thenReturn(true);
        when(logs.describeResourcePolicies("cn-north-1")).thenReturn(List.of(policy("aws-cn", "cn-north-1", ZONE)));
        String chinaArn = "arn:aws-cn:logs:cn-north-1:" + ACCOUNT + ":log-group:" + GROUP;
        CloudWatchLogsQueryLogDestinations china = destinations("cn-north-1", "aws-cn", true);

        assertDoesNotThrow(() -> china.requireDeliverable(chinaArn, ZONE));
        AwsException error = assertThrows(AwsException.class, () -> china.requireDeliverable(GROUP_ARN, ZONE));
        assertEquals("NoSuchCloudWatchLogsLogGroup", error.getErrorCode());
    }

    @Test
    void aPolicyNamingTheCommercialZoneDoesNotOpenAChinaGroup() {
        when(logs.logGroupExists(anyString(), anyString())).thenReturn(true);
        when(logs.describeResourcePolicies("cn-north-1")).thenReturn(List.of(policy("aws", "cn-north-1", ZONE)));
        String chinaArn = "arn:aws-cn:logs:cn-north-1:" + ACCOUNT + ":log-group:" + GROUP;

        AwsException error = assertThrows(AwsException.class,
                () -> destinations("cn-north-1", "aws-cn", true).requireDeliverable(chinaArn, ZONE));

        assertEquals("InsufficientCloudWatchLogsResourcePolicy", error.getErrorCode());
    }
}
