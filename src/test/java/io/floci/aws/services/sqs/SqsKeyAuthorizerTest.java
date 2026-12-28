package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import io.floci.aws.services.sqs.SqsService.MoveSource;
import io.floci.aws.services.sqs.SqsService.QueueKey;
import io.floci.aws.services.sqs.SqsService.ReceiveKeys;
import io.floci.aws.services.sqs.model.Message;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The producer, the consumer and the service principal of an encrypted queue are decided by the generated table's
 * requests, and a data key SQS holds is not asked for again until its reuse period ends.
 */
class SqsKeyAuthorizerTest {

    private static final String REGION = "us-east-1";
    private static final String QUEUE_URL = "http://localhost/000000000000/orders";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String DESTINATION = "arn:aws:sqs:us-east-1:000000000000:target";
    private static final String DESTINATION_KEY =
            "arn:aws:kms:us-east-1:000000000000:key/fedcba98-12ab-34cd-56ef-1234567890ab";
    private static final String BUCKET = "arn:aws:s3:::uploads";
    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=AKIDONE/20260101/us-east-1/sqs/aws4_request";
    private static final Caller SIGNER = Caller.signer(AUTHORIZATION);
    private static final String DENIED = "User is not authorized to perform: kms:GenerateDataKey on resource: " + KEY;
    private static final Decision ALLOWED = new Decision.Allowed();
    private static final Decision REFUSED = new Decision.Refused(DENIED);

    private final TestClock clock = new TestClock();
    private ForwardedRequestAuthorizer forwarded;
    private SqsService sqsService;
    private KmsService kmsService;
    private IamEnforcementFilter filter;
    private SqsKeyAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        forwarded = mock(ForwardedRequestAuthorizer.class);
        sqsService = mock(SqsService.class);
        kmsService = mock(KmsService.class);
        filter = mock(IamEnforcementFilter.class);
        AccountResolver accounts = mock(AccountResolver.class);
        when(filter.enforces()).thenReturn(true);
        when(accounts.extractAccessKeyId(AUTHORIZATION)).thenReturn("AKIDONE");
        when(sqsService.queueKey(QUEUE_URL, REGION)).thenReturn(Optional.of(new QueueKey(QUEUE, KEY, 300)));
        when(sqsService.queueKeyOfArn(QUEUE)).thenReturn(Optional.of(new QueueKey(QUEUE, KEY, 300)));
        when(sqsService.receiveContext(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of()));
        allowEveryone();
        when(kmsService.dataKeyRefusal(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        authorizer = new SqsKeyAuthorizer(forwarded, sqsService, kmsService, filter, accounts,
                new SqsKeyUseCache(clock));
    }

    private void allowEveryone() {
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenReturn(ALLOWED);
    }

    private void refuseEveryone() {
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenReturn(REFUSED);
    }

    @Test
    void aProducerTheKeyRefusesIsRefusedInKmsWords() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(QUEUE))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        assertThat(refused.getHttpStatus(), is(400));
        assertThat(refused.getMessage(), is(DENIED));
    }

    @Test
    void aSendAsksKmsForTheGeneratedKeyActionsOfTheTable() {
        authorizer.requireProducer(SIGNER, QUEUE_URL, REGION);

        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sqs:SendMessage")),
                eq(KEY), eq(QUEUE));
    }

    @Test
    void theRequestsOfASendCarryTheServicesAndTheQueuesEncryptionContext() {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("sqs:SendMessage");

        assertThat(uses.stream().map(IamAuthorizedActions.Forwarded::action).toList(),
                is(List.of("kms:GenerateDataKey", "kms:Decrypt")));
        for (IamAuthorizedActions.Forwarded use : uses) {
            assertThat(use.calledVia(), is("sqs.amazonaws.com"));
            assertThat(use.context().key(), is("aws:sqs:arn"));
            assertThat(use.context().request(QUEUE).path("EncryptionContext").path("aws:sqs:arn").asString(),
                    is(QUEUE));
        }
    }

    @Test
    void aQueueWithoutAKeyAsksNoOne() {
        when(sqsService.queueKey(QUEUE_URL, REGION)).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));

        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aKeyKmsHoldsNothingUnderIsRefusedWithEnforcementOn() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(QUEUE))).thenReturn(new Decision.NoSuchKey(KEY));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));

        assertThat(refused.getErrorCode(), is("KMS.NotFoundException"));
        assertThat(refused.getMessage(), is("Key '" + KEY + "' does not exist"));
    }

    @Test
    void aKeyKmsHoldsThatIsNotEnabledRefusesTheSendAfterThePermission() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal("Disabled",
                new AwsException("DisabledException", "Key is disabled", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));

        assertThat(refused.getErrorCode(), is("KMS.DisabledException"));
    }

    @Test
    void aKeyKmsHoldsThatIsNotEnabledIsNotAskedForWhenThePermissionRefuses() {
        refuseEveryone();

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verifyNoInteractions(kmsService);
    }

    @Test
    void aKeyWithNoStateIsNotRefusedByTheKeyStateCheck() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal(null,
                new AwsException("NotFoundException", "Key not found", 400))));

        assertDoesNotThrow(() -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));
    }

    @Test
    void aKeyDisabledIsRefusedWithEnforcementOffToo() {
        when(filter.enforces()).thenReturn(false);
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal("Disabled",
                new AwsException("DisabledException", "Key is disabled", 400))));

        assertThrows(AwsException.class, () -> authorizer.requireProducer(null, QUEUE_URL, REGION));
    }

    @Test
    void aSendIsNotAskedAgainWhileSqsHoldsTheDataKey() {
        authorizer.requireProducer(SIGNER, QUEUE_URL, REGION);
        refuseEveryone();
        clock.advance(Duration.ofSeconds(299));

        assertDoesNotThrow(() -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));
    }

    @Test
    void aSendIsAskedAgainWhenTheReusePeriodEnds() {
        authorizer.requireProducer(SIGNER, QUEUE_URL, REGION);
        refuseEveryone();
        clock.advance(Duration.ofSeconds(300));

        assertThrows(AwsException.class, () -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));
    }

    @Test
    void aRefusalIsNotRememberedSoTheNextSendIsAsked() {
        refuseEveryone();
        assertThrows(AwsException.class, () -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));
        allowEveryone();

        assertDoesNotThrow(() -> authorizer.requireProducer(SIGNER, QUEUE_URL, REGION));
        verify(forwarded, times(2)).decide(any(), anyList(), anyString(), anyString());
    }

    @Test
    void anotherAccessKeyDoesNotShareTheDataKey() {
        String otherAuthorization = "AWS4-HMAC-SHA256 Credential=AKIDTWO/20260101/us-east-1/sqs/aws4_request";
        AccountResolver accounts = mock(AccountResolver.class);
        when(accounts.extractAccessKeyId(AUTHORIZATION)).thenReturn("AKIDONE");
        when(accounts.extractAccessKeyId(otherAuthorization)).thenReturn("AKIDTWO");
        authorizer = new SqsKeyAuthorizer(forwarded, sqsService, kmsService, filter, accounts,
                new SqsKeyUseCache(clock));
        authorizer.requireProducer(SIGNER, QUEUE_URL, REGION);

        authorizer.requireProducer(Caller.signer(otherAuthorization), QUEUE_URL, REGION);

        verify(forwarded, times(2)).decide(any(), anyList(), eq(KEY), eq(QUEUE));
    }

    @Test
    void aProducersDataKeyIsNotTheConsumers() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of(KEY)));
        authorizer.requireProducer(SIGNER, QUEUE_URL, REGION);

        authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION);

        verify(forwarded, times(2)).decide(any(), anyList(), eq(KEY), eq(QUEUE));
    }

    @Test
    void aSendWithEnforcementOffRemembersNoDataKey() {
        when(filter.enforces()).thenReturn(false);

        authorizer.requireProducer(SIGNER, QUEUE_URL, REGION);
        authorizer.requireProducer(SIGNER, QUEUE_URL, REGION);

        verify(forwarded, times(2)).decide(any(), anyList(), anyString(), anyString());
    }

    @Test
    void aSendNobodyIdentifiesIsRefusedAsTheDecisionSays() {
        when(forwarded.decide(isNull(), anyList(), anyString(), anyString()))
                .thenReturn(new Decision.Refused("The request names no caller."));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireProducer(null, QUEUE_URL, REGION));

        assertThat(refused.getMessage(), is("The request names no caller."));
        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
    }

    @Test
    void aConsumerIsCheckedOnEveryKeyOfTheMessagesItCouldReceive() {
        String older = "arn:aws:kms:us-east-1:000000000000:key/older";
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of(KEY, older)));
        when(forwarded.decide(any(), anyList(), eq(older), anyString())).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sqs:ReceiveMessage")),
                eq(older), eq(QUEUE));
    }

    @Test
    void aConsumerOfAQueueWithNoMessageToReturnAsksNoOne() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of()));

        authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION);

        verifyNoInteractions(forwarded);
    }

    @Test
    void aConsumerWithEnforcementOffIsNotCheckedAndTheQueueIsNotRead() {
        when(filter.enforces()).thenReturn(false);

        authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION);

        verifyNoInteractions(forwarded, sqsService);
    }

    @Test
    void aConsumerNobodyIdentifiesIsDecidedRatherThanSkipped() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of(KEY)));
        when(forwarded.decide(isNull(), anyList(), anyString(), anyString()))
                .thenReturn(new Decision.Refused("The request names no caller."));

        assertThrows(AwsException.class, () -> authorizer.requireConsumer(null, QUEUE_URL, REGION));
    }

    @Test
    void aReceiveIsAskedAgainWhenTheReusePeriodEnds() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 60, Set.of(KEY)));
        authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION);
        refuseEveryone();

        clock.advance(Duration.ofSeconds(59));
        assertDoesNotThrow(() -> authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION));
        clock.advance(Duration.ofSeconds(1));
        assertThrows(AwsException.class, () -> authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION));
    }

    @Test
    void theMessagesAReceiveReturnedAreCheckedOnTheirKeysAndPutBackWhenOneIsRefused() {
        Message first = received("one", KEY);
        Message second = received("two", null);
        refuseEveryone();

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION, List.of(first, second)));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sqs:ReceiveMessage")),
                eq(KEY), eq(QUEUE));
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-one", REGION);
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-two", REGION);
    }

    @Test
    void theMessagesAReceiveReturnedAreKeptWhenTheirKeysAreAllowed() {
        assertDoesNotThrow(() -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION,
                List.of(received("one", KEY))));

        verify(sqsService, never()).putBackReceived(anyString(), anyString(), anyString());
    }

    @Test
    void aCheckThatFailsWithoutRefusingPutsEveryMessageBackAndThrowsTheFailure() {
        when(forwarded.decide(any(), anyList(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("The decision broke"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION,
                        List.of(received("one", KEY), received("two", KEY))));

        assertThat(failure.getMessage(), is("The decision broke"));
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-one", REGION);
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-two", REGION);
    }

    @Test
    void aMessageThatCannotBePutBackDoesNotKeepTheOthersHiddenAndTheRefusalIsStillThrown() {
        refuseEveryone();
        doThrow(new IllegalStateException("The queue is not readable"))
                .when(sqsService).putBackReceived(QUEUE_URL, "handle-one", REGION);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION,
                        List.of(received("one", KEY), received("two", KEY), received("three", KEY))));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-one", REGION);
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-two", REGION);
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-three", REGION);
    }

    @Test
    void aMessageIsPutBackByTheHandleItHadWhenItWasReceivedNotOneAnotherReceiveGaveItSince() {
        Message first = received("one", KEY);
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenAnswer(invocation -> {
            first.setReceiptHandle("handle-of-another-consumer");
            return REFUSED;
        });

        assertThrows(AwsException.class,
                () -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION, List.of(first)));

        verify(sqsService).putBackReceived(QUEUE_URL, "handle-one", REGION);
        verify(sqsService, never()).putBackReceived(QUEUE_URL, "handle-of-another-consumer", REGION);
    }

    @Test
    void aMessageUnderAKeyTheConsumerHasBeenCheckedForIsNotAskedAgain() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of(KEY)));
        authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION);
        refuseEveryone();

        assertDoesNotThrow(() -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION, List.of(received("one", KEY))));

        verify(forwarded, times(1)).decide(any(), anyList(), anyString(), anyString());
    }

    @Test
    void messagesWithNoKeyAreNotChecked() {
        authorizer.requireReceived(SIGNER, QUEUE_URL, REGION, List.of(received("one", null)));

        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aConsumerOfAKeyKmsHoldsThatIsNotEnabledIsRefusedInKmsWords() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of(KEY)));
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal("Disabled",
                new AwsException("DisabledException", "Key is disabled", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION));

        assertThat(refused.getErrorCode(), is("KMS.DisabledException"));
        assertThat(refused.getHttpStatus(), is(400));
        assertThat(refused.getMessage(), is("Key is disabled"));
    }

    @Test
    void aConsumerTheKeyPolicyRefusesIsRefusedForThePolicyWhateverTheStateOfTheKey() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of(KEY)));
        refuseEveryone();

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verifyNoInteractions(kmsService);
    }

    @Test
    void aConsumerOfAKeyKmsHoldsNoStateForIsNotRefusedByTheKeyState() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of(KEY)));
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal(null,
                new AwsException("NotFoundException", "Key not found", 400))));

        assertDoesNotThrow(() -> authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION));
    }

    @Test
    void aMessageUnderAKeyThatIsNotEnabledIsPutBackAndRefusedInKmsWords() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal(
                "PendingDeletion", new AwsException("KMSInvalidStateException", "Key is pending deletion", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION,
                        List.of(received("one", KEY), received("two", KEY))));

        assertThat(refused.getErrorCode(), is("KMS.KMSInvalidStateException"));
        assertThat(refused.getMessage(), is("Key is pending deletion"));
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-one", REGION);
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-two", REGION);
    }

    @Test
    void aMessageUnderAKeyThatIsNotEnabledIsRefusedWithEnforcementOffToo() {
        when(filter.enforces()).thenReturn(false);
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal("Disabled",
                new AwsException("DisabledException", "Key is disabled", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION, List.of(received("one", KEY))));

        assertThat(refused.getErrorCode(), is("KMS.DisabledException"));
        verify(sqsService).putBackReceived(QUEUE_URL, "handle-one", REGION);
    }

    @Test
    void aMessageUnderAKeyThatIsEnabledIsKeptWithEnforcementOffAndTheQueueIsNotRead() {
        when(filter.enforces()).thenReturn(false);

        assertDoesNotThrow(() -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION,
                List.of(received("one", KEY))));

        verify(sqsService, never()).putBackReceived(anyString(), anyString(), anyString());
        verify(sqsService, never()).receiveKeys(anyString(), anyString());
    }

    @Test
    void aMessageOfAQueueThatIsGoneIsRefusedAsNonExistentQueueWithoutAskingKms() {
        when(sqsService.receiveContext(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(null, 300, Set.of()));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireReceived(SIGNER, QUEUE_URL, REGION, List.of(received("one", KEY))));

        assertThat(refused.getErrorCode(), is("AWS.SimpleQueueService.NonExistentQueue"));
        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aReceiveOfAQueueThatIsGoneChecksNoKey() {
        when(sqsService.receiveKeys(QUEUE_URL, REGION)).thenReturn(new ReceiveKeys(null, 300, Set.of()));

        assertDoesNotThrow(() -> authorizer.requireConsumer(SIGNER, QUEUE_URL, REGION));

        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aMessageMoveIsCheckedOnEveryKeyOfTheSourcesMessagesAsAReceive() {
        String older = "arn:aws:kms:us-east-1:000000000000:key/older";
        when(sqsService.moveSource(QUEUE, REGION)).thenReturn(
                new MoveSource(new ReceiveKeys(QUEUE, 300, Set.of(KEY, older)), Set.of()));
        when(forwarded.decide(any(), anyList(), eq(older), anyString())).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMessageMove(SIGNER, QUEUE, DESTINATION, REGION));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sqs:ReceiveMessage")),
                eq(older), eq(QUEUE));
    }

    @Test
    void aMessageMoveToADestinationIsCheckedOnTheDestinationsKeyAsASend() {
        when(sqsService.moveSource(QUEUE, REGION)).thenReturn(
                new MoveSource(new ReceiveKeys(QUEUE, 300, Set.of()), Set.of(QUEUE_URL)));
        when(sqsService.queueKeyByArn(DESTINATION, REGION))
                .thenReturn(Optional.of(new QueueKey(DESTINATION, DESTINATION_KEY, 300)));
        when(forwarded.decide(any(), anyList(), eq(DESTINATION_KEY), eq(DESTINATION))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMessageMove(SIGNER, QUEUE, DESTINATION, REGION));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sqs:SendMessage")),
                eq(DESTINATION_KEY), eq(DESTINATION));
        verify(sqsService, never()).queueKey(anyString(), anyString());
    }

    @Test
    void aMessageMoveWithoutADestinationIsCheckedOnTheKeysOfTheQueuesTheMessagesCameFrom() {
        String origin = "http://localhost/000000000000/origin";
        String originArn = "arn:aws:sqs:us-east-1:000000000000:origin";
        when(sqsService.moveSource(QUEUE, REGION)).thenReturn(
                new MoveSource(new ReceiveKeys(QUEUE, 300, Set.of()), Set.of(origin)));
        when(sqsService.queueKey(origin, REGION))
                .thenReturn(Optional.of(new QueueKey(originArn, DESTINATION_KEY, 300)));
        when(forwarded.decide(any(), anyList(), eq(DESTINATION_KEY), eq(originArn))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMessageMove(SIGNER, QUEUE, null, REGION));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(sqsService, never()).queueKeyByArn(anyString(), anyString());
    }

    @Test
    void aMessageMoveUnderAKeyThatIsNotEnabledIsRefusedWithEnforcementOffToo() {
        when(filter.enforces()).thenReturn(false);
        when(sqsService.moveSource(QUEUE, REGION)).thenReturn(
                new MoveSource(new ReceiveKeys(QUEUE, 300, Set.of(KEY)), Set.of()));
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal("Disabled",
                new AwsException("DisabledException", "Key is disabled", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMessageMove(SIGNER, QUEUE, DESTINATION, REGION));

        assertThat(refused.getErrorCode(), is("KMS.DisabledException"));
    }

    @Test
    void aMessageMoveToADestinationUnderAKeyThatIsNotEnabledIsRefusedWithEnforcementOffToo() {
        when(filter.enforces()).thenReturn(false);
        when(sqsService.moveSource(QUEUE, REGION)).thenReturn(
                new MoveSource(new ReceiveKeys(QUEUE, 300, Set.of()), Set.of()));
        when(sqsService.queueKeyByArn(DESTINATION, REGION))
                .thenReturn(Optional.of(new QueueKey(DESTINATION, DESTINATION_KEY, 300)));
        when(kmsService.dataKeyRefusal(DESTINATION_KEY, "000000000000", REGION)).thenReturn(Optional.of(
                new KeyRefusal("PendingDeletion",
                        new AwsException("KMSInvalidStateException", "Key is pending deletion", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMessageMove(SIGNER, QUEUE, DESTINATION, REGION));

        assertThat(refused.getErrorCode(), is("KMS.KMSInvalidStateException"));
    }

    @Test
    void aMessageMoveBetweenQueuesWithNoKeyOrThatDoNotExistAsksNoOne() {
        when(sqsService.moveSource(QUEUE, REGION)).thenReturn(
                new MoveSource(new ReceiveKeys(null, 300, Set.of()), Set.of()));
        when(sqsService.queueKeyByArn(DESTINATION, REGION)).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> authorizer.requireMessageMove(SIGNER, QUEUE, DESTINATION, REGION));
        assertDoesNotThrow(() -> authorizer.requireMessageMove(SIGNER, QUEUE, null, REGION));

        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aMessageToMoveIsCheckedOnTheKeyItWasEncryptedWithAsAReceiveOfTheSource() {
        String late = "arn:aws:kms:us-east-1:000000000000:key/late";
        when(sqsService.moveContext(QUEUE, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of()));
        when(forwarded.decide(any(), anyList(), eq(late), anyString())).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMovable(SIGNER, QUEUE, DESTINATION, REGION, received("late", late)));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sqs:ReceiveMessage")),
                eq(late), eq(QUEUE));
    }

    @Test
    void theCheckOfAMoveTaskAsksTheSameOfEachMessageAsRequireMovable() {
        String late = "arn:aws:kms:us-east-1:000000000000:key/late";
        when(sqsService.moveContext(QUEUE, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of()));
        when(forwarded.decide(any(), anyList(), eq(late), anyString())).thenReturn(REFUSED);
        SqsService.MoveCheck check = authorizer.moveCheck(SIGNER, QUEUE, DESTINATION, REGION);

        check.require(received("allowed", null));
        AwsException refused = assertThrows(AwsException.class, () -> check.require(received("late", late)));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sqs:ReceiveMessage")),
                eq(late), eq(QUEUE));
    }

    @Test
    void aMessageToMoveIsCheckedOnTheKeyOfItsDestinationAsASend() {
        when(sqsService.moveContext(QUEUE, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of()));
        when(sqsService.queueKeyByArn(DESTINATION, REGION))
                .thenReturn(Optional.of(new QueueKey(DESTINATION, DESTINATION_KEY, 300)));
        when(forwarded.decide(any(), anyList(), eq(DESTINATION_KEY), eq(DESTINATION))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMovable(SIGNER, QUEUE, DESTINATION, REGION, received("one", KEY)));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sqs:SendMessage")),
                eq(DESTINATION_KEY), eq(DESTINATION));
        verify(sqsService, never()).queueKey(anyString(), anyString());
    }

    @Test
    void aMessageToMoveWithoutADestinationIsCheckedOnTheKeyOfTheQueueItCameFrom() {
        String origin = "http://localhost/000000000000/origin";
        String originArn = "arn:aws:sqs:us-east-1:000000000000:origin";
        Message message = received("one", KEY);
        when(sqsService.deadLetterSourceUrl(message, REGION)).thenReturn(origin);
        when(sqsService.moveContext(QUEUE, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of()));
        when(sqsService.queueKey(origin, REGION))
                .thenReturn(Optional.of(new QueueKey(originArn, DESTINATION_KEY, 300)));
        when(forwarded.decide(any(), anyList(), eq(DESTINATION_KEY), eq(originArn))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMovable(SIGNER, QUEUE, null, REGION, message));

        assertThat(refused.getErrorCode(), is("KMS.AccessDeniedException"));
        verify(sqsService, never()).queueKeyByArn(anyString(), anyString());
    }

    @Test
    void aMessageToMoveWithNoKeyBetweenQueuesWithNoKeyAsksNoOne() {
        when(sqsService.queueKeyByArn(DESTINATION, REGION)).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> authorizer.requireMovable(SIGNER, QUEUE, DESTINATION, REGION, received("one", null)));
        assertDoesNotThrow(() -> authorizer.requireMovable(SIGNER, QUEUE, null, REGION, received("two", null)));

        verifyNoInteractions(forwarded, kmsService);
        verify(sqsService, never()).moveContext(anyString(), anyString());
    }

    @Test
    void aMessageToMoveUnderAKeyThatIsNotEnabledIsRefusedWithEnforcementOffToo() {
        when(filter.enforces()).thenReturn(false);
        when(sqsService.moveContext(QUEUE, REGION)).thenReturn(new ReceiveKeys(QUEUE, 300, Set.of()));
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal("Disabled",
                new AwsException("DisabledException", "Key is disabled", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMovable(SIGNER, QUEUE, DESTINATION, REGION, received("one", KEY)));

        assertThat(refused.getErrorCode(), is("KMS.DisabledException"));
    }

    @Test
    void aMessageToMoveFromAQueueThatIsGoneIsRefusedAsNonExistentQueue() {
        when(sqsService.moveContext(QUEUE, REGION)).thenReturn(new ReceiveKeys(null, 300, Set.of()));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireMovable(SIGNER, QUEUE, DESTINATION, REGION, received("one", KEY)));

        assertThat(refused.getErrorCode(), is("AWS.SimpleQueueService.NonExistentQueue"));
    }

    @Test
    void aRoleIsAProducerLikeASigner() {
        String role = "arn:aws:iam::000000000000:role/r";
        when(forwarded.decide(eq(Caller.role(role)), anyList(), eq(KEY), eq(QUEUE))).thenReturn(REFUSED);

        assertThat(authorizer.roleProducerRefusal(role, QUEUE), is(Optional.of(DENIED)));
        assertThat(authorizer.roleProducerRefusal("arn:aws:iam::000000000000:role/other", QUEUE),
                is(Optional.empty()));
    }

    @Test
    void aServiceIsDecidedAsTheSendTheGuideGivesItWithTheSourceItNames() {
        authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000");

        verify(forwarded).decide(eq(Caller.service("s3", BUCKET, "000000000000")),
                eq(IamAuthorizedActions.forwarded("sqs:SendMessage")), eq(KEY), eq(QUEUE));
    }

    @Test
    void aServiceTheKeyPolicyDoesNotAllowIsRefusedInTheWordsOfTheDecision() {
        when(forwarded.decide(eq(Caller.service("s3", BUCKET, "000000000000")), anyList(), eq(KEY), eq(QUEUE)))
                .thenReturn(REFUSED);

        assertThat(authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000"), is(Optional.of(DENIED)));
    }

    @Test
    void aServiceTheKeyPolicyAllowsIsNotRefused() {
        assertThat(authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000"), is(Optional.empty()));
    }

    @Test
    void aServiceSendingToAQueueUnderAKeyThatIsNotEnabledIsRefusedInKmsWords() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal("Disabled",
                new AwsException("DisabledException", "Key is disabled", 400))));

        assertThat(authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000"), is(Optional.of("Key is disabled")));
    }

    @Test
    void aServiceSendingToAQueueUnderAKeyThatIsNotEnabledIsRefusedWithEnforcementOffToo() {
        when(filter.enforces()).thenReturn(false);
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal(
                "PendingDeletion", new AwsException("KMSInvalidStateException", "Key is pending deletion", 400))));

        assertThat(authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000"),
                is(Optional.of("Key is pending deletion")));
    }

    @Test
    void aServiceTheKeyPolicyRefusesIsRefusedForThePolicyWhateverTheStateOfTheKey() {
        refuseEveryone();

        assertThat(authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000"), is(Optional.of(DENIED)));
        verifyNoInteractions(kmsService);
    }

    @Test
    void aServiceSendingUnderAKeyKmsHoldsNoStateForIsNotRefusedByTheKeyState() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", REGION)).thenReturn(Optional.of(new KeyRefusal(null,
                new AwsException("NotFoundException", "Key not found", 400))));

        assertThat(authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000"), is(Optional.empty()));
    }

    @Test
    void aServiceSendingToAQueueWithoutAKeyIsNotChecked() {
        when(sqsService.queueKeyOfArn(QUEUE)).thenReturn(Optional.empty());

        assertThat(authorizer.serviceRefusal("sns", QUEUE, "arn:aws:sns:us-east-1:000000000000:t", "000000000000"),
                is(Optional.empty()));

        verifyNoInteractions(forwarded);
    }

    @Test
    void aServiceSendingToAQueueUnderAKeyKmsDoesNotHoldIsRefused() {
        when(forwarded.decide(any(), anyList(), anyString(), eq(QUEUE))).thenReturn(new Decision.NoSuchKey(KEY));

        assertThat(authorizer.serviceRefusal("events", QUEUE, "arn:aws:events:us-east-1:000000000000:rule/r",
                "000000000000"), is(Optional.of("Key '" + KEY + "' does not exist")));
    }

    @Test
    void aServiceRemembersNoDataKeySoEveryDeliveryIsDecided() {
        authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000");
        authorizer.serviceRefusal("s3", QUEUE, BUCKET, "000000000000");

        verify(forwarded, times(2)).decide(any(), anyList(), eq(KEY), eq(QUEUE));
    }

    private static Message received(String id, String keyArn) {
        Message message = new Message("body-" + id);
        message.setMessageId(id);
        message.setReceiptHandle("handle-" + id);
        message.setKmsKey(keyArn);
        return message;
    }

    private static final class TestClock extends Clock {

        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
