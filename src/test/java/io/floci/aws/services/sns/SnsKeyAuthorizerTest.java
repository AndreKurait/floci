package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The publisher and the service principal of an encrypted topic are decided by the generated table's requests, on every
 * publish: SNS reuses a data key, but its guide does not say a request answered from one skips the caller's
 * permissions.
 */
class SnsKeyAuthorizerTest {

    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:orders";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String BUCKET = "arn:aws:s3:::uploads";
    private static final String ROLE = "arn:aws:iam::000000000000:role/publisher";
    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=AKIDONE/20260101/us-east-1/sns/aws4_request";
    private static final Caller SIGNER = Caller.signer(AUTHORIZATION);
    private static final String DENIED = "User is not authorized to perform: kms:GenerateDataKey on resource: " + KEY;
    private static final Decision ALLOWED = new Decision.Allowed();
    private static final Decision REFUSED = new Decision.Refused(DENIED);

    private ForwardedRequestAuthorizer forwarded;
    private SnsService snsService;
    private KmsService kmsService;
    private SnsKeyAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        forwarded = mock(ForwardedRequestAuthorizer.class);
        snsService = mock(SnsService.class);
        kmsService = mock(KmsService.class);
        when(snsService.findTopicKey(TOPIC)).thenReturn(Optional.of(KEY));
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenReturn(ALLOWED);
        when(kmsService.dataKeyRefusal(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        authorizer = new SnsKeyAuthorizer(forwarded, snsService, kmsService);
    }

    private void refuseEveryone() {
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenReturn(REFUSED);
    }

    private KeyRefusal keyState(String state, String code) {
        return new KeyRefusal(state, new AwsException(code, "Key is " + state, 400));
    }

    @Test
    void aHandlerIsNotBuiltWithoutTheKeyCheck() {
        assertThrows(NullPointerException.class, () -> new SnsQueryHandler(snsService, null, null));
        assertThrows(NullPointerException.class,
                () -> new SnsJsonHandler(snsService, null, null, JacksonConfig.jsonMapper()));
    }

    @Test
    void aPublisherTheKeyRefusesIsRefusedInSnsWords() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(TOPIC))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.requireProducer(SIGNER, TOPIC));

        assertThat(refused.getErrorCode(), is("KMSAccessDenied"));
        assertThat(refused.getHttpStatus(), is(400));
        assertThat(refused.getMessage(), is(DENIED));
    }

    @Test
    void aPublishAsksKmsForTheGeneratedKeyActionsOfTheTable() {
        authorizer.requireProducer(SIGNER, TOPIC);

        verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("sns:Publish")), eq(KEY), eq(TOPIC));
    }

    @Test
    void theRequestsOfAPublishCarryTheServicesAndTheTopicsEncryptionContext() {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("sns:Publish");

        assertThat(uses.stream().map(IamAuthorizedActions.Forwarded::action).toList(),
                is(List.of("kms:GenerateDataKey", "kms:Decrypt")));
        for (IamAuthorizedActions.Forwarded use : uses) {
            assertThat(use.calledVia(), is("sns.amazonaws.com"));
            assertThat(use.context().key(), is("aws:sns:topicArn"));
            assertThat(use.context().request(TOPIC).path("EncryptionContext").path("aws:sns:topicArn").asString(),
                    is(TOPIC));
        }
    }

    @Test
    void aBatchPublishAsksKmsForTheSameRequestsAsAPublish() {
        assertThat(IamAuthorizedActions.forwarded("sns:PublishBatch"),
                is(IamAuthorizedActions.forwarded("sns:Publish")));
    }

    @Test
    void aTopicWithoutAKeyAsksNoOne() {
        when(snsService.findTopicKey(TOPIC)).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> authorizer.requireProducer(SIGNER, TOPIC));

        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aValueThatIsNoTopicArnAsksNoOne() {
        assertDoesNotThrow(() -> authorizer.requireProducer(SIGNER, "+15555550100"));
        assertDoesNotThrow(() -> authorizer.requireProducer(SIGNER, null));

        verifyNoInteractions(forwarded, kmsService);
    }

    @Test
    void aKeyKmsHoldsNothingUnderIsRefusedAsNotFound() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(TOPIC))).thenReturn(new Decision.NoSuchKey(KEY));

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.requireProducer(SIGNER, TOPIC));

        assertThat(refused.getErrorCode(), is("KMSNotFound"));
        assertThat(refused.getMessage(), is("Key '" + KEY + "' does not exist"));
    }

    @Test
    void aKeyThatIsNotEnabledRefusesThePublishAfterThePermissionAsDisabled() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(keyState("Disabled", "DisabledException")));

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.requireProducer(SIGNER, TOPIC));

        assertThat(refused.getErrorCode(), is("KMSDisabled"));
        assertThat(refused.getHttpStatus(), is(400));
    }

    @Test
    void aKeyInAnotherStateRefusesThePublishAsInvalidState() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(keyState("PendingDeletion", "KMSInvalidStateException")));

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.requireProducer(SIGNER, TOPIC));

        assertThat(refused.getErrorCode(), is("KMSInvalidState"));
    }

    @Test
    void aKeyNotEnabledIsNotAskedForWhenThePermissionRefuses() {
        refuseEveryone();

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.requireProducer(SIGNER, TOPIC));

        assertThat(refused.getErrorCode(), is("KMSAccessDenied"));
        verifyNoInteractions(kmsService);
    }

    @Test
    void aKeyWithNoStateIsNotRefusedByTheKeyStateCheck() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(new KeyRefusal(null, new AwsException("NotFoundException", "No key", 400))));

        assertDoesNotThrow(() -> authorizer.requireProducer(SIGNER, TOPIC));
    }

    @Test
    void everyPublishIsAskedAgainBecauseNoDataKeyIsHeld() {
        authorizer.requireProducer(SIGNER, TOPIC);
        refuseEveryone();

        assertThrows(AwsException.class, () -> authorizer.requireProducer(SIGNER, TOPIC));
        verify(forwarded, times(2)).decide(any(), anyList(), anyString(), anyString());
    }

    @Test
    void aRoleTheKeyRefusesIsRefusedWithTheMessage() {
        when(forwarded.decide(eq(Caller.role(ROLE)), anyList(), eq(KEY), eq(TOPIC))).thenReturn(REFUSED);

        assertThat(authorizer.roleProducerRefusal(ROLE, TOPIC), is(Optional.of(DENIED)));
    }

    @Test
    void aRoleTheKeyAllowsIsNotRefused() {
        assertThat(authorizer.roleProducerRefusal(ROLE, TOPIC), is(Optional.empty()));
    }

    @Test
    void aServiceTheKeyPolicyDoesNotNameIsRefusedWithTheMessage() {
        Caller s3 = Caller.service("s3", BUCKET, "000000000000");
        when(forwarded.decide(eq(s3), anyList(), eq(KEY), eq(TOPIC))).thenReturn(REFUSED);

        assertThat(authorizer.serviceRefusal("s3", TOPIC, BUCKET, "000000000000"), is(Optional.of(DENIED)));
    }

    @Test
    void aServiceTheKeyPolicyNamesIsNotRefused() {
        assertThat(authorizer.serviceRefusal("s3", TOPIC, BUCKET, "000000000000"), is(Optional.empty()));
    }

    @Test
    void aServiceTheKeyPolicyNamesIsRefusedWhenTheKeyIsNotEnabled() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(keyState("Disabled", "DisabledException")));

        assertThat(authorizer.serviceRefusal("s3", TOPIC, BUCKET, "000000000000"), is(Optional.of("Key is Disabled")));
    }

    @Test
    void aServiceTheKeyPolicyNamesIsRefusedWhenTheKeyIsPendingDeletion() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(keyState("PendingDeletion", "KMSInvalidStateException")));

        assertThat(authorizer.serviceRefusal("events", TOPIC, null, null),
                is(Optional.of("Key is PendingDeletion")));
    }

    @Test
    void aServiceTheKeyPolicyRefusesIsRefusedForThePolicyWhateverTheStateOfTheKey() {
        refuseEveryone();

        assertThat(authorizer.serviceRefusal("s3", TOPIC, BUCKET, "000000000000"), is(Optional.of(DENIED)));
        verifyNoInteractions(kmsService);
    }

    @Test
    void aServiceUnderAKeyKmsHoldsNoStateForIsNotRefusedByTheKeyState() {
        when(kmsService.dataKeyRefusal(KEY, "000000000000", "us-east-1"))
                .thenReturn(Optional.of(new KeyRefusal(null, new AwsException("NotFoundException", "No key", 400))));

        assertThat(authorizer.serviceRefusal("s3", TOPIC, BUCKET, "000000000000"), is(Optional.empty()));
    }

    @Test
    void aServiceAsksTheTableForTheSameRequestsAsAPublisher() {
        authorizer.serviceRefusal("events", TOPIC, null, null);

        verify(forwarded).decide(eq(Caller.service("events", null, null)),
                eq(IamAuthorizedActions.forwarded("sns:Publish")), eq(KEY), eq(TOPIC));
    }

    @Test
    void aServicePublishingToAnUnencryptedTopicAsksNoOne() {
        when(snsService.findTopicKey(TOPIC)).thenReturn(Optional.empty());

        assertThat(authorizer.serviceRefusal("s3", TOPIC, BUCKET, "000000000000"), is(Optional.empty()));

        verifyNoInteractions(forwarded, kmsService);
    }

    // Catches: SNS's managed key of any account taken for the one of the topic's account.
    @Test
    void anArchiveUnderTheAwsManagedKeyOfItsOwnAccountAloneNeedsNoPermission() {
        String theirs = KEY.replace("000000000000", "111111111111");
        for (String key : List.of(KEY, theirs)) {
            when(kmsService.findKeyArnOfAccount(key, "000000000000", "us-east-1")).thenReturn(Optional.of(key));
            when(kmsService.isAwsManagedKeyOf(key, "sns", key.split(":")[4])).thenReturn(true);
        }
        refuseEveryone();

        assertThat(authorizer.archiveRefusal(TOPIC, KEY), is(Optional.empty()));
        assertThat(authorizer.archiveRefusal(TOPIC, theirs), is(Optional.of(DENIED)));
    }
}
