package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Logs writes to a destination's Kinesis stream as the destination's role: with the role's own {@code kinesis:PutRecord}
 * settled, an encrypted stream's customer managed KMS key has to allow the role as well.
 */
class CloudWatchLogsDestinationTargetServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final String DESTINATION = "arn:aws:logs:us-east-1:" + ACCOUNT + ":destination:orders";
    private static final String STREAM = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders-in";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/logs-delivery";
    private static final String SOURCE = "arn:aws:logs:us-east-1:444455556666:*";

    private KinesisService kinesis;
    private ServiceRoleAuthorizer roles;
    private KinesisKeyAuthorizer streamKeys;
    private CloudWatchLogsDestinationTargetService targets;
    private LogDestination destination;

    @BeforeEach
    void setUp() {
        kinesis = mock(KinesisService.class);
        IamService iam = mock(IamService.class);
        roles = mock(ServiceRoleAuthorizer.class);
        streamKeys = mock(KinesisKeyAuthorizer.class);
        when(roles.refusal(anyString(), anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        when(streamKeys.roleRefusal(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        when(iam.findRole(ACCOUNT, "logs-delivery"))
                .thenReturn(Optional.of(new IamRole("AROAEXAMPLE", "logs-delivery", "/", ROLE, "{}")));
        when(kinesis.describeStreamForAccount(ACCOUNT, "orders-in", "us-east-1"))
                .thenReturn(new KinesisStream("orders-in", STREAM));
        targets = new CloudWatchLogsDestinationTargetService(kinesis, iam, roles, streamKeys,
                new RegionResolver("us-east-1", ACCOUNT), JacksonConfig.jsonMapper());
        destination = new LogDestination();
        destination.setDestinationName("orders");
        destination.setArn(DESTINATION);
        destination.setTargetArn(STREAM);
        destination.setRoleArn(ROLE);
    }

    @Test
    void validate_theStreamsKeyIsAskedForPutRecordAsTheDestinationsRole() {
        assertDoesNotThrow(() -> targets.validate(destination, "444455556666", SOURCE));

        verify(streamKeys).roleRefusal(ROLE, "PutRecord", STREAM);
    }

    @Test
    void validate_aRoleThatMayNotUseTheStreamsKey_isRefusedAsAnInvalidParameter() {
        when(streamKeys.roleRefusal(ROLE, "PutRecord", STREAM))
                .thenReturn(Optional.of("User is not authorized to perform: kms:GenerateDataKey"));

        AwsException refused = assertThrows(AwsException.class,
                () -> targets.validate(destination, "444455556666", SOURCE));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertTrue(refused.getMessage().contains("kms:GenerateDataKey"), refused.getMessage());
    }

    @Test
    void deliver_aRoleThatMayNotUseTheStreamsKey_putsNothing() {
        when(streamKeys.roleRefusal(ROLE, "PutRecord", STREAM)).thenReturn(Optional.of("not allowed"));

        assertThrows(AwsException.class,
                () -> targets.deliver(destination, "444455556666", SOURCE, new byte[] {1}, "pk"));

        verify(kinesis, never()).putRecordForAccount(anyString(), anyString(), any(byte[].class), anyString(),
                anyString());
    }

    @Test
    void deliver_aRoleThatMayUseTheStreamsKey_putsTheRecordToTheStream() {
        targets.deliver(destination, "444455556666", SOURCE, new byte[] {1}, "pk");

        verify(kinesis).putRecordForAccount(eq(ACCOUNT), eq("orders-in"), any(byte[].class), eq("pk"),
                eq("us-east-1"));
    }

    @Test
    void validate_aRoleRefusedItsOwnKinesisPermission_isNotAskedAboutTheKey() {
        when(roles.refusal(anyString(), anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.of("The role may not perform kinesis:PutRecord"));

        assertThrows(AwsException.class, () -> targets.validate(destination, "444455556666", SOURCE));

        verifyNoInteractions(streamKeys);
    }
}
