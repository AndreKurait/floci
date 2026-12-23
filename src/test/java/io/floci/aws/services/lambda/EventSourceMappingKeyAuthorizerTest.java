package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import io.floci.aws.services.lambda.EventSourceMappingKeyAuthorizer.Encryption;
import io.floci.aws.services.lambda.EventSourceMappingKeyAuthorizer.FilterCriteriaError;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventSourceMappingKeyAuthorizerTest {

    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:f";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final Encryption ENCRYPTION = new Encryption(KEY, FUNCTION, QUEUE);
    private static final Caller CALLER = Caller.role("arn:aws:iam::000000000000:role/r");

    private final ForwardedRequestAuthorizer forwarded = mock(ForwardedRequestAuthorizer.class);
    private final KmsService kms = mock(KmsService.class);
    private final EventSourceMappingKeyAuthorizer authorizer = new EventSourceMappingKeyAuthorizer(forwarded, kms);

    @BeforeEach
    void allowEverything() {
        decide(new Decision.Allowed());
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.empty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateEventSourceMapping", "UpdateEventSourceMapping"})
    void encryptingAsksForTheKeysDetailsAndADataKey(String operation) {
        authorizer.requireEncryptable(CALLER, operation, ENCRYPTION);

        assertEquals(List.of("kms:DescribeKey", "kms:GenerateDataKey"), asked(QUEUE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateEventSourceMapping", "GetEventSourceMapping", "UpdateEventSourceMapping",
            "DeleteEventSourceMapping"})
    void readingAsksToDecrypt(String operation) {
        assertEquals(Optional.empty(), authorizer.readRefusal(CALLER, operation, ENCRYPTION));

        assertEquals(List.of("kms:Decrypt"), asked(QUEUE));
    }

    /** "Self-managed Kafka event sources [...] don't have an EventSourceArn." */
    @Test
    void aMappingToASelfManagedKafkaClusterGivesNoSourceArn() {
        authorizer.requireDecryptable(CALLER, "UpdateEventSourceMapping", new Encryption(KEY, FUNCTION, null));

        assertEquals(List.of("kms:Decrypt"), asked(""));
    }

    @Test
    void aRefusedCallerIsToldWhatKmsSays() {
        decide(new Decision.Refused("User: u is not authorized to perform: kms:Decrypt"));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireEncryptable(CALLER, "CreateEventSourceMapping", ENCRYPTION));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: u is not authorized to perform: kms:Decrypt", refused.getMessage());
        assertEquals(Optional.of(new FilterCriteriaError("AccessDeniedException",
                "User: u is not authorized to perform: kms:Decrypt")), read());
    }

    @Test
    void aKeyThatIsNotThereIsNotUsed() {
        decide(new Decision.NoSuchKey(KEY));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireEncryptable(CALLER, "CreateEventSourceMapping", ENCRYPTION));
        assertEquals("InvalidParameterValueException", refused.getErrorCode());
        assertEquals("Lambda was unable to use the AWS KMS key for the filter criteria: Key '" + KEY
                + "' does not exist", refused.getMessage());
        assertEquals(Optional.of(new FilterCriteriaError("NotFoundException", "Key '" + KEY + "' does not exist")),
                read());
    }

    @Test
    void aDisabledKeyIsNotUsedForAnyone() {
        when(kms.dataKeyRefusal(KEY, "000000000000", "us-east-1")).thenReturn(Optional.of(
                new KeyRefusal("Disabled", new AwsException("DisabledException", KEY + " is disabled.", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireEncryptable(CALLER, "CreateEventSourceMapping", ENCRYPTION));
        assertEquals("InvalidParameterValueException", refused.getErrorCode());
        assertEquals(Optional.of(new FilterCriteriaError("DisabledException", KEY + " is disabled.")), read());
    }

    @Test
    void aPlaceholderKeyIsTakenWhileNothingIsChecked() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal(null, new AwsException("NotFoundException", "no key", 400))));

        assertDoesNotThrow(() -> authorizer.requireEncryptable(CALLER, "CreateEventSourceMapping", ENCRYPTION));
        assertEquals(Optional.empty(), read());
    }

    @Test
    void anAliasIsRecordedAsTheKeyItNames() {
        String alias = "arn:aws:kms:us-east-1:000000000000:alias/filters";
        when(kms.findKeyArnOfAccount(alias, "000000000000", "us-east-1")).thenReturn(Optional.of(KEY));

        assertEquals(KEY, authorizer.recordedKey(alias, FUNCTION));
        assertEquals("arn:aws:kms:us-east-1:000000000000:key/none",
                authorizer.recordedKey("arn:aws:kms:us-east-1:000000000000:key/none", FUNCTION));
    }

    private Optional<FilterCriteriaError> read() {
        return authorizer.readRefusal(CALLER, "GetEventSourceMapping", ENCRYPTION);
    }

    private void decide(Decision decision) {
        when(forwarded.decide(any(), any(), any(), any(), any())).thenReturn(decision);
    }

    /** The actions asked for as the caller on the key, for the function and the event source given. */
    @SuppressWarnings("unchecked")
    private List<String> asked(String source) {
        ArgumentCaptor<List<Forwarded>> uses = ArgumentCaptor.forClass(List.class);
        verify(forwarded).decide(eq(CALLER), uses.capture(), eq(KEY), eq(FUNCTION),
                eq(Map.of("aws:lambda:EventSourceArn", source)));
        return uses.getValue().stream().map(Forwarded::action).toList();
    }
}
