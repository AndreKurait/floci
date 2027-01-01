package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.redshiftdata.RedshiftTargetAuthorizer;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * An EventBridge delivery to a Kinesis stream puts the record with the target's role, which the Kinesis Data Streams
 * developer guide has allow {@code kms:GenerateDataKey} on the stream's customer managed key.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeKinesisKeyTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111122223333";
    private static final String RULE = "arn:aws:events:us-east-1:" + ACCOUNT + ":rule/orders";
    private static final String STREAM = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
    private static final String DELIVERY_STREAM =
            "arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/orders";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/delivery";
    private static final String EVENT = "{\"id\":\"evt-1\",\"detail\":{}}";

    private EmulatorConfig config;
    private EmulatorConfig.IamServiceConfig iam;
    private KinesisKeyAuthorizer streamKeys;
    private FirehoseKeyAuthorizer deliveryStreamKeys;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        iam = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(services.iam()).thenReturn(iam);
        when(iam.enforcementEnabled()).thenReturn(true);
        streamKeys = mock(KinesisKeyAuthorizer.class);
        deliveryStreamKeys = mock(FirehoseKeyAuthorizer.class);
    }

    @Test
    void requireStreamKey_aRoleThatMayNotUseTheKey_isRefusedAsTheDeliveryRole() {
        when(streamKeys.roleRefusal(ROLE, "PutRecord", STREAM)).thenReturn(Optional.of("kms:GenerateDataKey denied"));

        AwsException refused = assertThrows(AwsException.class,
                () -> access().requireStreamKey(RULE, ACCOUNT, STREAM, ROLE));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
    }

    @Test
    void requireStreamKey_aRoleThatMayUseTheKey_isAllowed() {
        when(streamKeys.roleRefusal(ROLE, "PutRecord", STREAM)).thenReturn(Optional.empty());

        access().requireStreamKey(RULE, ACCOUNT, STREAM, ROLE);

        verify(streamKeys).roleRefusal(ROLE, "PutRecord", STREAM);
    }

    // Catches: a record put into an encrypted Firehose stream as a role that may not use its key.
    @Test
    void requireStreamKey_aFirehoseStreamsKey_isAskedOfTheRoleToo() {
        when(deliveryStreamKeys.roleRefusal(ROLE, "PutRecord", DELIVERY_STREAM))
                .thenReturn(Optional.of("kms:Decrypt denied"));

        AwsException refused = assertThrows(AwsException.class,
                () -> access().requireStreamKey(RULE, ACCOUNT, DELIVERY_STREAM, ROLE));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        access().requireStreamKey(RULE, ACCOUNT, DELIVERY_STREAM + "-2", ROLE);
    }

    @Test
    void requireStreamKey_withoutIamEnforcement_checksNoKey() {
        when(iam.enforcementEnabled()).thenReturn(false);

        access().requireStreamKey(RULE, ACCOUNT, STREAM, ROLE);

        verifyNoInteractions(streamKeys, deliveryStreamKeys);
    }

    @Test
    void invokeTarget_aRoleThatMayNotUseTheStreamsKey_putsNoRecord() {
        EventBridgeTargetAccess targetAccess = mock(EventBridgeTargetAccess.class);
        doThrow(new AwsException("AccessDeniedException", "kms:GenerateDataKey denied", 403))
                .when(targetAccess).requireStreamKey(RULE, ACCOUNT, STREAM, ROLE);
        KinesisService kinesis = mock(KinesisService.class);

        EventBridgeInvoker invoker = invoker(kinesis, targetAccess);

        assertThrows(AwsException.class, () -> invoker.invokeTarget(target(), EVENT, REGION, RULE));

        verifyNoInteractions(kinesis);
    }

    // Catches: a Firehose target whose key check is left out of the delivery.
    @Test
    void invokeTarget_aRoleThatMayNotUseAFirehoseStreamsKey_putsNoRecord() {
        EventBridgeTargetAccess targetAccess = mock(EventBridgeTargetAccess.class);
        doThrow(new AwsException("AccessDeniedException", "kms:Decrypt denied", 403))
                .when(targetAccess).requireStreamKey(RULE, ACCOUNT, DELIVERY_STREAM, ROLE);
        FirehoseService firehose = mock(FirehoseService.class);
        Target target = target();
        target.setArn(DELIVERY_STREAM);

        AwsException refused = assertThrows(AwsException.class,
                () -> invoker(firehose, null, targetAccess).invokeTarget(target, EVENT, REGION, RULE));

        assertEquals("kms:Decrypt denied", refused.getMessage());
        verifyNoInteractions(firehose);
    }

    @Test
    void invokeTarget_aRoleThatMayUseTheStreamsKey_putsTheRecord() {
        EventBridgeTargetAccess targetAccess = mock(EventBridgeTargetAccess.class);
        KinesisService kinesis = mock(KinesisService.class);

        invoker(kinesis, targetAccess).invokeTarget(target(), EVENT, REGION, RULE);

        verify(targetAccess).requireStreamKey(RULE, ACCOUNT, STREAM, ROLE);
        verify(kinesis).putRecordForAccount(eq(ACCOUNT), eq("orders"), any(byte[].class), eq("evt-1"), eq(REGION));
    }

    private EventBridgeTargetAccess access() {
        return new EventBridgeTargetAccess(config, mock(ServiceRoleAuthorizer.class),
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceRoleCallAuthorizer.class),
                mock(ServiceCallAuthorizer.class), mock(SqsKeyAuthorizer.class), mock(SnsKeyAuthorizer.class),
                streamKeys, deliveryStreamKeys);
    }

    private EventBridgeInvoker invoker(KinesisService kinesis, EventBridgeTargetAccess targetAccess) {
        return invoker(null, kinesis, targetAccess);
    }

    private EventBridgeInvoker invoker(FirehoseService firehose, KinesisService kinesis,
                                       EventBridgeTargetAccess targetAccess) {
        return new EventBridgeInvoker(mock(LambdaService.class), mock(SqsService.class), mock(SnsService.class),
                null, firehose, kinesis, null, null, null, null, mock(RedshiftDataService.class),
                allowing(RedshiftTargetAuthorizer.class),
                mock(ServiceRegistry.class), mock(RegionResolver.class), JacksonConfig.jsonMapper(), config, null, null,
                targetAccess, null);
    }

    private static Target target() {
        Target target = new Target("stream", STREAM, null, null);
        target.setRoleArn(ROLE);
        return target;
    }
}
