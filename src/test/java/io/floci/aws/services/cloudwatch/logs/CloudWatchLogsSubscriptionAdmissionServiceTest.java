package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.lambda.LambdaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What the role of a subscription filter to a stream is asked for. */
class CloudWatchLogsSubscriptionAdmissionServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/to-stream";
    private static final String STREAM = "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/orders";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ServiceRoleAuthorizer roles = mock(ServiceRoleAuthorizer.class);
    private final RoleResourceAccessAuthorizer access = mock(RoleResourceAccessAuthorizer.class);
    private final KinesisKeyAuthorizer streamKeys = mock(KinesisKeyAuthorizer.class);
    private final FirehoseKeyAuthorizer deliveryStreamKeys = mock(FirehoseKeyAuthorizer.class);
    private final CloudWatchLogsSubscriptionAdmissionService admission = new CloudWatchLogsSubscriptionAdmissionService(
            config, mock(CloudWatchLogsCrossAccountService.class), mock(CloudWatchLogsDestinationAccess.class),
            mock(CloudWatchLogsDestinationTargetService.class), mock(LambdaService.class),
            mock(ServiceCallAuthorizer.class), roles, access, streamKeys, deliveryStreamKeys,
            new RegionResolver("us-east-1", ACCOUNT));

    @BeforeEach
    void allowEverything() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(roles.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(access.serviceCallRefusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(streamKeys.roleRefusal(any(), any(), any())).thenReturn(Optional.empty());
    }

    /** A delivery reads an ARN without its Region, account or type too: the role is asked for the stream it reaches. */
    @ParameterizedTest
    @CsvSource({
            "arn:aws:kinesis:::orders, " + STREAM + ", kinesis:PutRecord",
            STREAM + ", " + STREAM + ", kinesis:PutRecord",
            "arn:aws:firehose:eu-west-1::orders, arn:aws:firehose:eu-west-1:111122223333:deliverystream/orders, "
                    + "firehose:PutRecord"})
    void theRoleIsAskedForTheStreamTheDeliveryReaches(String destinationArn, String reached, String action) {
        admission.requireStreamRole(destinationArn, ROLE, "app", REGION, ACCOUNT);

        verify(roles).refusal(ROLE, ACCOUNT, "logs.amazonaws.com", "arn:aws:logs:" + REGION + ":" + ACCOUNT
                + ":log-group:app:*", List.of());
        verify(access).serviceCallRefusal(ROLE, action, reached, REGION, Map.of());
        verify(streamKeys).roleRefusal(ROLE, "PutRecord", reached);
    }

    @Test
    void aRoleThatMayNotUseTheStreamsKeyIsRefused() {
        when(streamKeys.roleRefusal(ROLE, "PutRecord", STREAM)).thenReturn(Optional.of("not on this key"));

        AwsException refused = assertThrows(AwsException.class,
                () -> admission.requireStreamRole(STREAM, ROLE, "app", REGION, ACCOUNT));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("Could not deliver test message to specified Kinesis stream. not on this key",
                refused.getMessage());
    }

    @Test
    void aRoleThatMayNotUseTheKeyOfAFirehoseStreamIsRefusedToo() {
        String stream = "arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/orders";
        when(deliveryStreamKeys.roleRefusal(ROLE, "PutRecord", stream)).thenReturn(Optional.of("not on this key"));

        AwsException refused = assertThrows(AwsException.class,
                () -> admission.requireStreamRole(stream, ROLE, "app", REGION, ACCOUNT));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertTrue(refused.getMessage().endsWith("not on this key"), refused.getMessage());
    }

    @Test
    void aFilterWithoutARoleIsTakenWhileNothingIsEnforced() {
        assertThrows(AwsException.class, () -> admission.requireStreamRole(STREAM, null, "app", REGION, ACCOUNT));
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertDoesNotThrow(() -> admission.requireStreamRole(STREAM, null, "app", REGION, ACCOUNT));
    }
}
