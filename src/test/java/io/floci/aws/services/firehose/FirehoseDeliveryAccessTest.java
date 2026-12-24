package io.floci.aws.services.firehose;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.EncryptionConfiguration;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.KmsEncryptionConfig;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.s3.model.PutObjectOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement Firehose writes to a customer's bucket as the destination's role, which has to trust
 * {@code firehose.amazonaws.com} for the stream and be allowed {@code s3:PutObject} on the object, and floci-duck
 * converts a batch with a session reaching only that batch's staging objects. It reads a Kinesis stream as the
 * source's role, which has to be allowed the Kinesis read actions and the stream's key.
 */
class FirehoseDeliveryAccessTest {

    private static final String ACCOUNT = "111122223333";
    private static final String STREAM = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/orders";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/firehose-delivery";
    private static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/0f1e2d3c-4b5a-6978-8091-a2b3c4d5e6f7";
    private static final String SOURCE_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/firehose-source";
    private static final String SOURCE_STREAM = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders-in";

    private ServiceRoleCallAuthorizer roles;
    private IamEnforcementFilter enforcement;
    private KinesisKeyAuthorizer streamKeys;
    private FirehoseDeliveryAccess access;
    private DeliveryStreamDescription stream;

    @BeforeEach
    void setUp() {
        roles = mock(ServiceRoleCallAuthorizer.class);
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        streamKeys = mock(KinesisKeyAuthorizer.class);
        when(streamKeys.roleRefusal(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        access = new FirehoseDeliveryAccess(roles, enforcement, streamKeys);
        stream = new DeliveryStreamDescription();
        stream.setDeliveryStreamARN(STREAM);
        stream.setAccountId(ACCOUNT);
    }

    @Test
    void aWriteIsTheRolesAsFirehoseAssumesItForTheStream() {
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), any(), any()))
                .thenReturn(Decision.ALLOW);

        assertDoesNotThrow(() -> access.requirePut(stream, writtenAs(ROLE), "orders", "2026/12/20/part"));

        verify(roles).authorizeWithResourceKeys("firehose", ROLE, "s3:PutObject",
                "arn:aws:s3:::orders/2026/12/20/part", STREAM, ACCOUNT, Map.of("sts:ExternalId", List.of(ACCOUNT)),
                Map.of());
    }

    @Test
    void aDestinationsKeyIsInTheWriteAndInWhatTheRoleIsAskedFor() {
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), any(), any()))
                .thenReturn(Decision.ALLOW);
        S3Destination destination = writtenAs(ROLE);
        KmsEncryptionConfig key = new KmsEncryptionConfig();
        key.setAwsKmsKeyArn(KEY);
        destination.setEncryptionConfiguration(new EncryptionConfiguration());
        destination.getEncryptionConfiguration().setKmsEncryptionConfig(key);

        access.requirePut(stream, destination, "orders", "k");
        PutObjectOptions options = new PutObjectOptions();
        access.writeFor(destination, options);

        verify(roles).authorizeWithResourceKeys("firehose", ROLE, "s3:PutObject", "arn:aws:s3:::orders/k", STREAM,
                ACCOUNT, Map.of("sts:ExternalId", List.of(ACCOUNT)),
                Map.of("s3:x-amz-server-side-encryption", List.of("aws:kms"),
                        "s3:x-amz-server-side-encryption-aws-kms-key-id", List.of(KEY)));
        assertEquals("aws:kms", options.getServerSideEncryption());
        assertEquals(KEY, options.getSseKmsKeyId());
        assertEquals(ROLE, options.getCallerRole());

        when(enforcement.enforces()).thenReturn(false);
        PutObjectOptions unchecked = new PutObjectOptions();
        access.writeFor(destination, unchecked);
        assertEquals(KEY, unchecked.getSseKmsKeyId());
        assertNull(unchecked.getCallerRole());
    }

    private static S3Destination writtenAs(String role) {
        S3Destination destination = new S3Destination();
        destination.setRoleArn(role);
        return destination;
    }

    @Test
    void aRoleThatMayNotPutTheObjectRefusesTheWrite() {
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), any(), any()))
                .thenReturn(Decision.DENY);

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> access.requirePut(stream, writtenAs(ROLE), "orders", "2026/12/20/part"));

        assertTrue(refused.getMessage().contains("s3://orders/2026/12/20/part"), refused.getMessage());
        assertTrue(refused.getMessage().contains("s3:PutObject"), refused.getMessage());
        assertTrue(refused.getMessage().contains(ROLE), refused.getMessage());
    }

    @Test
    void aDestinationWithNoRoleIsRefusedRatherThanUnchecked() {
        when(roles.authorizeWithResourceKeys(eq("firehose"), eq(""), anyString(), anyString(), anyString(),
                anyString(), any(), any()))
                .thenReturn(Decision.DENY);

        assertThrows(IllegalStateException.class, () -> access.requirePut(stream, writtenAs(null), "orders", "k"));
    }

    @Test
    void withEnforcementOffNothingIsChecked() {
        when(enforcement.enforces()).thenReturn(false);

        access.requirePut(stream, writtenAs(ROLE), "orders", "k");

        verify(roles, never()).authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), any(), any());
        assertNull(access.stagingSession(stream, "floci-firehose-staging", "s/a.ndjson", "s/a.parquet"));
    }

    @Test
    void aSourceStreamIsReadAsTheRolesAsFirehoseAssumesItForEachActionThePollPerforms() {
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), any()))
                .thenReturn(Decision.ALLOW);

        assertDoesNotThrow(() -> access.requireSourceRead(stream, SOURCE_ROLE, SOURCE_STREAM));

        for (String action : List.of("kinesis:DescribeStream", "kinesis:GetShardIterator", "kinesis:GetRecords")) {
            verify(roles).authorizeWithResourceKeys("firehose", SOURCE_ROLE, action, SOURCE_STREAM, STREAM, ACCOUNT,
                    Map.of("sts:ExternalId", List.of(ACCOUNT)));
        }
        verify(roles, never()).authorizeWithResourceKeys(anyString(), anyString(), eq("kinesis:ListShards"),
                anyString(), anyString(), anyString(), any());
    }

    @Test
    void aSourceRoleThatMayNotPerformOneOfTheActionsRefusesTheReadNamingStreamRoleAndAction() {
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), any()))
                .thenReturn(Decision.ALLOW);
        when(roles.authorizeWithResourceKeys(eq("firehose"), eq(SOURCE_ROLE), eq("kinesis:GetRecords"),
                eq(SOURCE_STREAM), anyString(), anyString(), any()))
                .thenReturn(Decision.DENY);

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> access.requireSourceRead(stream, SOURCE_ROLE, SOURCE_STREAM));

        assertTrue(refused.getMessage().contains(SOURCE_STREAM), refused.getMessage());
        assertTrue(refused.getMessage().contains(SOURCE_ROLE), refused.getMessage());
        assertTrue(refused.getMessage().contains("kinesis:GetRecords"), refused.getMessage());
    }

    @Test
    void aSourceWithNoRoleIsRefusedRatherThanReadUnchecked() {
        when(roles.authorizeWithResourceKeys(eq("firehose"), eq(""), anyString(), anyString(), anyString(),
                anyString(), any()))
                .thenReturn(Decision.DENY);

        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, null, SOURCE_STREAM));
    }

    @Test
    void withEnforcementOffASourceStreamsRoleIsNotChecked() {
        when(enforcement.enforces()).thenReturn(false);

        assertDoesNotThrow(() -> access.requireSourceRead(stream, null, SOURCE_STREAM));

        verify(roles, never()).authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), any());
    }

    @Test
    void aSourceStreamIsReadAsTheSourcesRoleOnTheStreamsKey() {
        assertDoesNotThrow(() -> access.requireSourceKey(SOURCE_ROLE, SOURCE_STREAM));

        verify(streamKeys).roleRefusal(SOURCE_ROLE, "GetRecords", SOURCE_STREAM);
    }

    @Test
    void aSourceRoleThatMayNotUseTheStreamsKeyRefusesTheReadNamingStreamRoleAndReason() {
        when(streamKeys.roleRefusal(SOURCE_ROLE, "GetRecords", SOURCE_STREAM))
                .thenReturn(Optional.of("not allowed to perform kms:Decrypt"));

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> access.requireSourceKey(SOURCE_ROLE, SOURCE_STREAM));

        assertTrue(refused.getMessage().contains(SOURCE_STREAM), refused.getMessage());
        assertTrue(refused.getMessage().contains(SOURCE_ROLE), refused.getMessage());
        assertTrue(refused.getMessage().contains("kms:Decrypt"), refused.getMessage());
    }

    @Test
    void aSourceWithNoRoleIsHandedToTheKeyCheckAsNoRoleRatherThanSkipped() {
        when(streamKeys.roleRefusal(null, "GetRecords", SOURCE_STREAM)).thenReturn(Optional.of("no role"));

        assertThrows(IllegalStateException.class, () -> access.requireSourceKey(null, SOURCE_STREAM));
    }

    @Test
    void aSourceStreamsKeyIsCheckedWithEnforcementOffAsWellSoAKeyKmsCannotUseStillRefuses() {
        when(enforcement.enforces()).thenReturn(false);
        when(streamKeys.roleRefusal(SOURCE_ROLE, "GetRecords", SOURCE_STREAM))
                .thenReturn(Optional.of("the key is disabled"));

        assertThrows(IllegalStateException.class, () -> access.requireSourceKey(SOURCE_ROLE, SOURCE_STREAM));
    }

    @Test
    void flociDuckConvertsABatchWithASessionReachingOnlyItsStagingObjects() {
        IamService.ForwardAccessCredentials session =
                new IamService.ForwardAccessCredentials("ASIASTAGING000000001", "secret", "token");
        when(enforcement.forwardAccessSession(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(session);

        assertEquals(session, access.stagingSession(stream, "floci-firehose-staging", "s/a.ndjson", "s/a.parquet"));
        access.endStagingSession(stream, session);

        verify(enforcement).forwardAccessSession(eq(ACCOUNT), eq(ACCOUNT), eq("firehose.amazonaws.com"),
                eq(List.of("floci-firehose-staging/s/a.ndjson")), eq(List.of("floci-firehose-staging/s/a.parquet")),
                any());
        verify(enforcement).endForwardAccessSession(ACCOUNT, "ASIASTAGING000000001");
    }
}
