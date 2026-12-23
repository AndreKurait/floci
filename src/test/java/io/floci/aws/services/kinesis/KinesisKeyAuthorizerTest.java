package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The producer and the consumer of an encrypted stream are decided by the generated table's request for the operation:
 * {@code kms:GenerateDataKey} for a put and {@code kms:Decrypt} for a read, each with the stream's encryption context.
 */
class KinesisKeyAuthorizerTest {

    private static final String STREAM = "arn:aws:kinesis:us-east-1:000000000000:stream/orders";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String ROLE = "arn:aws:iam::000000000000:role/reader";
    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=AKIDONE/20260101/us-east-1/kinesis/aws4_request";
    private static final Caller SIGNER = Caller.signer(AUTHORIZATION);
    private static final String DENIED = "User is not authorized to perform: kms:GenerateDataKey on resource: " + KEY;
    private static final Decision ALLOWED = new Decision.Allowed();
    private static final Decision REFUSED = new Decision.Refused(DENIED);

    private ForwardedRequestAuthorizer forwarded;
    private KinesisService kinesisService;
    private KmsService kmsService;
    private KinesisKeyAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        forwarded = mock(ForwardedRequestAuthorizer.class);
        kinesisService = mock(KinesisService.class);
        kmsService = mock(KmsService.class);
        when(kinesisService.findStreamKey(STREAM)).thenReturn(Optional.of(KEY));
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenReturn(ALLOWED);
        when(kmsService.dataKeyRefusal(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        authorizer = new KinesisKeyAuthorizer(forwarded, kinesisService, kmsService);
    }

    private void refuseEveryone() {
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenReturn(REFUSED);
    }

    private KeyRefusal keyState(String state, String code) {
        return new KeyRefusal(state, new AwsException(code, "Key is " + state, 400));
    }

    @Test
    void aProducerTheKeyRefusesIsRefusedInKinesisWords() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(STREAM))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.require(SIGNER, "PutRecord", STREAM));

        assertThat(refused.getErrorCode(), is("KMSAccessDeniedException"));
        assertThat(refused.getHttpStatus(), is(400));
        assertThat(refused.getMessage(), is(DENIED));
    }

    @Test
    void aConsumerTheKeyRefusesIsRefusedInKinesisWords() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(STREAM))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.require(SIGNER, "GetRecords", STREAM));

        assertThat(refused.getErrorCode(), is("KMSAccessDeniedException"));
    }

    @Test
    void eachOperationAsksKmsForItsOwnGeneratedKeyActions() {
        for (String operation : List.of("PutRecord", "PutRecords", "GetRecords", "SubscribeToShard")) {
            clearInvocations(forwarded);

            authorizer.require(SIGNER, operation, STREAM);

            verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("kinesis:" + operation)),
                    eq(KEY), eq(STREAM));
        }
    }

    @Test
    void theTableAsksAProducerForAGenerateDataKeyAndAConsumerForADecryptWithTheStreamsEncryptionContext() {
        for (String operation : List.of("PutRecord", "PutRecords")) {
            assertThat(actions(operation), is(List.of("kms:GenerateDataKey")));
        }
        for (String operation : List.of("GetRecords", "SubscribeToShard")) {
            assertThat(actions(operation), is(List.of("kms:Decrypt")));
        }
        for (String operation : List.of("PutRecord", "PutRecords", "GetRecords", "SubscribeToShard")) {
            for (IamAuthorizedActions.Forwarded use : IamAuthorizedActions.forwarded("kinesis:" + operation)) {
                assertThat(use.calledVia(), is("kinesis.amazonaws.com"));
                assertThat(use.context().key(), is("aws:kinesis:arn"));
                assertThat(use.context().request(STREAM).path("EncryptionContext").path("aws:kinesis:arn")
                        .asString(), is(STREAM));
            }
        }
    }

    private static List<String> actions(String operation) {
        return IamAuthorizedActions.forwarded("kinesis:" + operation).stream()
                .map(IamAuthorizedActions.Forwarded::action).toList();
    }

    @Test
    void aStreamWithoutAKeyAsksNoOne() {
        when(kinesisService.findStreamKey(STREAM)).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> authorizer.require(SIGNER, "PutRecord", STREAM));

        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aValueThatIsNoStreamArnAsksNoOne() {
        assertDoesNotThrow(() -> authorizer.require(SIGNER, "PutRecord", "orders"));
        assertDoesNotThrow(() -> authorizer.require(SIGNER, "PutRecord", null));

        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aKeyKmsHoldsNothingUnderIsRefusedAsNotFound() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(STREAM))).thenReturn(new Decision.NoSuchKey(KEY));

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.require(SIGNER, "PutRecord", STREAM));

        assertThat(refused.getErrorCode(), is("KMSNotFoundException"));
        assertThat(refused.getMessage(), is("Key '" + KEY + "' does not exist"));
    }

    @Test
    void aKeyThatIsNotEnabledRefusesTheRequestAfterThePermissionAsDisabled() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(keyState("Disabled", "DisabledException")));

        AwsException put = assertThrows(AwsException.class, () -> authorizer.require(SIGNER, "PutRecord", STREAM));
        AwsException read = assertThrows(AwsException.class, () -> authorizer.require(SIGNER, "GetRecords", STREAM));

        assertThat(put.getErrorCode(), is("KMSDisabledException"));
        assertThat(read.getErrorCode(), is("KMSDisabledException"));
        assertThat(put.getHttpStatus(), is(400));
    }

    @Test
    void aKeyInAnotherStateRefusesTheRequestAsInvalidState() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(keyState("PendingDeletion", "KMSInvalidStateException")));

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.require(SIGNER, "PutRecord", STREAM));

        assertThat(refused.getErrorCode(), is("KMSInvalidStateException"));
    }

    @Test
    void aKeyNotEnabledIsNotAskedForWhenThePermissionRefuses() {
        refuseEveryone();

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.require(SIGNER, "PutRecord", STREAM));

        assertThat(refused.getErrorCode(), is("KMSAccessDeniedException"));
        verifyNoInteractions(kmsService);
    }

    @Test
    void aKeyWithNoStateIsNotRefusedByTheKeyStateCheck() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(new KeyRefusal(null, new AwsException("NotFoundException", "No key", 400))));

        assertDoesNotThrow(() -> authorizer.require(SIGNER, "PutRecord", STREAM));
    }

    @Test
    void aRoleTheKeyRefusesIsRefusedWithTheMessage() {
        when(forwarded.decide(eq(Caller.role(ROLE)), anyList(), eq(KEY), eq(STREAM))).thenReturn(REFUSED);

        assertThat(authorizer.roleRefusal(ROLE, "GetRecords", STREAM), is(Optional.of(DENIED)));
    }

    @Test
    void aRoleTheKeyAllowsIsNotRefused() {
        assertThat(authorizer.roleRefusal(ROLE, "GetRecords", STREAM), is(Optional.empty()));
    }

    @Test
    void aRoleReadingAnUnencryptedStreamAsksNoOne() {
        when(kinesisService.findStreamKey(STREAM)).thenReturn(Optional.empty());

        assertThat(authorizer.roleRefusal(ROLE, "GetRecords", STREAM), is(Optional.empty()));

        verifyNoInteractions(forwarded, kmsService);
    }
}
