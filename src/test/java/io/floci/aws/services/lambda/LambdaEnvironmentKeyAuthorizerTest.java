package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import io.floci.aws.services.lambda.LambdaEnvironmentKeyAuthorizer.EnvironmentError;
import io.floci.aws.services.lambda.LambdaEnvironmentKeyAuthorizer.EnvironmentKeyAccess;
import io.floci.aws.services.lambda.LambdaEnvironmentKeyAuthorizer.Wording;
import io.floci.aws.services.lambda.model.LambdaFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LambdaEnvironmentKeyAuthorizerTest {

    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:f";
    private static final Caller CALLER = Caller.signer("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20260101/"
            + "us-east-1/lambda/aws4_request, SignedHeaders=host, Signature=00");

    private ForwardedRequestAuthorizer forwarded;
    private KmsService kms;
    private IamEnforcementFilter enforcement;
    private LambdaEnvironmentKeyAuthorizer authorizer;
    private EnvironmentKeyAccess access;

    @BeforeEach
    void setUp() {
        forwarded = mock(ForwardedRequestAuthorizer.class);
        kms = mock(KmsService.class);
        enforcement = mock(IamEnforcementFilter.class);
        when(forwarded.decide(any(), any(), any(), any())).thenReturn(new Decision.Allowed());
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.empty());
        authorizer = new LambdaEnvironmentKeyAuthorizer(forwarded, kms, enforcement);
        access = authorizer.access(CALLER);
    }

    @Test
    void aFunctionWithoutAKeyAsksNothingOfKms() {
        assertTrue(access.readRefusal("GetFunction", function(null)).isEmpty());
        assertTrue(access.readRefusal("GetFunction", function("")).isEmpty());
        verifyNoInteractions(forwarded, kms);
    }

    @Test
    void aCallerTheKeyRefusesGetsAnAccessDeniedErrorNamingTheMissingPermission() {
        when(forwarded.decide(any(), any(), any(), any())).thenReturn(new Decision.Refused(
                "User: arn:aws:iam::000000000000:user/u is not authorized to perform: kms:Decrypt on resource: " + KEY));

        EnvironmentError error = access.readRefusal("GetFunction", function(KEY)).orElseThrow();

        assertEquals(Wording.denied("kms:Decrypt", KEY), error);
        assertEquals("AccessDeniedException", error.errorCode());
        assertTrue(error.message().contains("kms:Decrypt"));
        assertTrue(error.message().contains(KEY));
    }

    @Test
    void aReadAsksForDecryptOnTheKeyWithTheUnqualifiedFunctionArn() {
        access.readRefusal("GetFunction", function(KEY, FUNCTION + ":3"));

        assertEquals(Set.of("kms:Decrypt"), actionsAsked());
        verify(forwarded).decide(eq(CALLER), any(), eq(KEY), eq(FUNCTION));
    }

    @Test
    void aCallerTheKeyAllowsGetsTheVariables() {
        assertTrue(access.readRefusal("GetFunction", function(KEY)).isEmpty());
    }

    @Test
    void aDisabledKeyRefusesEveryCaller() {
        when(kms.dataKeyRefusal(eq(KEY), eq("000000000000"), eq("us-east-1"))).thenReturn(Optional.of(
                new KeyRefusal("Disabled", new AwsException("DisabledException", "disabled", 400))));

        EnvironmentError error = access.readRefusal("GetFunction", function(KEY)).orElseThrow();

        assertEquals(Wording.disabled(), error);
        assertEquals("KMSDisabledException", error.errorCode());
    }

    @Test
    void aKeyInAnotherStateIsInvalidForDecrypt() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal("PendingDeletion", new AwsException("KMSInvalidStateException", "pending", 400))));

        EnvironmentError error = access.readRefusal("GetFunction", function(KEY)).orElseThrow();

        assertEquals(Wording.invalidState(), error);
        assertEquals("KMSInvalidStateException", error.errorCode());
    }

    @Test
    void aKeyKmsHoldsNothingUnderIsNotFoundOnceTheCheckSaysSo() {
        when(forwarded.decide(any(), any(), any(), any())).thenReturn(new Decision.NoSuchKey(KEY));

        EnvironmentError error = access.readRefusal("GetFunction", function(KEY)).orElseThrow();

        assertEquals(Wording.notFound(), error);
        assertEquals("KMSNotFoundException", error.errorCode());
    }

    @Test
    void aKeyKmsHoldsNothingUnderIsLeftAloneWhenTheCheckDoesNotRun() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal(null, new AwsException("NotFoundException", "no key", 400))));

        assertTrue(access.readRefusal("GetFunction", function(KEY)).isEmpty());
    }

    @Test
    void aKeyKmsRefusesForItsKindAloneIsNotAReasonToWithholdTheVariables() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal(null, new AwsException("InvalidKeyUsageException", "wrong kind", 400))));

        assertTrue(access.readRefusal("GetFunction", function(KEY)).isEmpty());
    }

    @Test
    void configuringAKeyAsksForCreateGrantAndEncrypt() {
        access.requireConfigurable("CreateFunction", KEY, FUNCTION);

        assertEquals(Set.of("kms:CreateGrant", "kms:Encrypt"), actionsAsked());
        verify(forwarded).decide(eq(CALLER), any(), eq(KEY), eq(FUNCTION));
    }

    @Test
    void aRefusedConfigurationIsAnAccessDeniedExceptionInKmsWords() {
        when(forwarded.decide(any(), any(), any(), any())).thenReturn(new Decision.Refused(
                "User: u is not authorized to perform: kms:CreateGrant on resource: " + KEY));

        AwsException refused = assertThrows(AwsException.class,
                () -> access.requireConfigurable("CreateFunction", KEY, FUNCTION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: u is not authorized to perform: kms:CreateGrant on resource: " + KEY,
                refused.getMessage());
    }

    @Test
    void aKeyKmsHoldsNothingUnderCannotBeSetOrUsedOnceTheCheckSaysSo() {
        when(forwarded.decide(any(), any(), any(), any())).thenReturn(new Decision.NoSuchKey(KEY));

        AwsException refused = assertThrows(AwsException.class,
                () -> access.requireEncryptable("UpdateFunctionConfiguration", KEY, FUNCTION));

        assertEquals("InvalidParameterValueException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    // Catches: a disabled key accepted on a function whose every run then fails to decrypt.
    @Test
    void aDisabledKeyCannotBeSetOnAFunctionWhoeverAsksAndWhateverThePoliciesAllow() {
        when(kms.dataKeyRefusal(eq(KEY), eq("000000000000"), eq("us-east-1"))).thenReturn(Optional.of(
                new KeyRefusal("Disabled", new AwsException("DisabledException", "the key is disabled", 400))));

        AwsException created = assertThrows(AwsException.class,
                () -> access.requireConfigurable("CreateFunction", KEY, FUNCTION));
        AwsException updated = assertThrows(AwsException.class,
                () -> access.requireEncryptable("UpdateFunctionConfiguration", KEY, FUNCTION));

        for (AwsException refused : List.of(created, updated)) {
            assertEquals("InvalidParameterValueException", refused.getErrorCode());
            assertEquals(400, refused.getHttpStatus());
            assertTrue(refused.getMessage().contains("KMS Exception: DisabledException"), refused.getMessage());
            assertTrue(refused.getMessage().contains("KMS Message: the key is disabled"), refused.getMessage());
        }
    }

    @Test
    void aKeyPendingDeletionCannotBeSetOnAFunction() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(new KeyRefusal("PendingDeletion",
                new AwsException("KMSInvalidStateException", "pending deletion", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> access.requireConfigurable("UpdateFunctionConfiguration", KEY, FUNCTION));

        assertEquals("InvalidParameterValueException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("KMS Exception: KMSInvalidStateException"), refused.getMessage());
    }

    @Test
    void aKeyKmsHoldsNothingUnderIsAcceptedWhenTheCheckDoesNotRun() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal(null, new AwsException("NotFoundException", "no key", 400))));

        access.requireConfigurable("CreateFunction", KEY, FUNCTION);
        access.requireEncryptable("UpdateFunctionConfiguration", KEY, FUNCTION);
    }

    @Test
    void aKeyThatCannotDecryptDoesNotStopTheVariablesLeavingIt() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal("Disabled", new AwsException("DisabledException", "disabled", 400))));

        access.requireDecryptable("UpdateFunctionConfiguration", KEY, FUNCTION);
    }

    @Test
    void changingTheVariablesAsksForEncryptAndLeavingAKeyForDecrypt() {
        access.requireEncryptable("UpdateFunctionConfiguration", KEY, FUNCTION);
        assertEquals(Set.of("kms:Encrypt"), actionsAsked());

        clearInvocations(forwarded);
        access.requireDecryptable("UpdateFunctionConfiguration", KEY, FUNCTION);
        assertEquals(Set.of("kms:Decrypt"), actionsAsked());
    }

    @Test
    void theCallerOfTheAccessIsTheOneItWasGiven() {
        Caller other = Caller.role("arn:aws:iam::000000000000:role/r");

        authorizer.access(other).readRefusal("GetFunction", function(KEY));

        verify(forwarded).decide(eq(other), any(), eq(KEY), eq(FUNCTION));
    }

    @Test
    void uncheckedAccessAsksNothingOfAnyoneAndRefusesNothing() {
        assertTrue(EnvironmentKeyAccess.UNCHECKED.readRefusal("GetFunction", function(KEY)).isEmpty());
        EnvironmentKeyAccess.UNCHECKED.requireConfigurable("CreateFunction", KEY, FUNCTION);
        EnvironmentKeyAccess.UNCHECKED.requireEncryptable("UpdateFunctionConfiguration", KEY, FUNCTION);
        EnvironmentKeyAccess.UNCHECKED.requireDecryptable("UpdateFunctionConfiguration", KEY, FUNCTION);

        verifyNoInteractions(forwarded);
    }

    @Test
    void anAliasIsRecordedAsTheKeyItNames() {
        String alias = "arn:aws:kms:us-east-1:000000000000:alias/f";
        when(kms.findKeyArnOfAccount(alias, "000000000000", "us-east-1")).thenReturn(Optional.of(KEY));

        assertEquals(KEY, authorizer.recordedKey(alias, FUNCTION));
        assertEquals(KEY, authorizer.recordedKey(KEY, FUNCTION));
        assertEquals("arn:aws:kms:us-east-1:000000000000:key/none",
                authorizer.recordedKey("arn:aws:kms:us-east-1:000000000000:key/none", FUNCTION));
    }

    @Test
    void anInvocationOfAFunctionWithoutAKeyIsNeverRefused() {
        assertTrue(authorizer.invocationRefusal(function(null)).isEmpty());
        assertTrue(authorizer.invocationRefusal(function("")).isEmpty());
        verifyNoInteractions(forwarded, kms);
    }

    @Test
    void anInvocationOfAFunctionWhoseKeyIsDisabledIsRefusedAsLambdaDoes() {
        when(kms.dataKeyRefusal(eq(KEY), eq("000000000000"), eq("us-east-1"))).thenReturn(Optional.of(
                new KeyRefusal("Disabled", new AwsException("DisabledException", "disabled", 400))));

        AwsException refused = authorizer.invocationRefusal(function(KEY, FUNCTION + ":3")).orElseThrow();

        assertEquals("KMSDisabledException", refused.getErrorCode());
        assertEquals(502, refused.getHttpStatus());
        assertEquals("Lambda couldn't decrypt the environment variables because the AWS KMS key used is disabled. "
                + "Check the Lambda function's KMS key settings.", refused.getMessage());
    }

    @Test
    void anInvocationOfAFunctionWhoseKeyIsInAnotherStateIsRefusedAsInvalidForDecrypt() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal("PendingDeletion", new AwsException("KMSInvalidStateException", "pending", 400))));

        AwsException refused = authorizer.invocationRefusal(function(KEY)).orElseThrow();

        assertEquals("KMSInvalidStateException", refused.getErrorCode());
        assertEquals(502, refused.getHttpStatus());
        assertEquals("Lambda couldn't decrypt the environment variables because the state of the AWS KMS key used "
                + "is not valid for Decrypt. Check the function's KMS key settings.", refused.getMessage());
    }

    @Test
    void anInvocationOfAFunctionWhoseKeyIsMissingIsRefusedOnceEnforcementIsOn() {
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal(null, new AwsException("NotFoundException", "no key", 400))));

        assertTrue(authorizer.invocationRefusal(function(KEY)).isEmpty());

        when(enforcement.enforces()).thenReturn(true);
        AwsException refused = authorizer.invocationRefusal(function(KEY)).orElseThrow();

        assertEquals("KMSNotFoundException", refused.getErrorCode());
        assertEquals(502, refused.getHttpStatus());
        assertEquals("Lambda couldn't decrypt the environment variables because the AWS KMS key was not found. "
                + "Check the function's KMS key settings.", refused.getMessage());
    }

    @Test
    void anInvocationOfAFunctionWhoseKeyIsRefusedForItsKindAloneIsNotRefused() {
        when(enforcement.enforces()).thenReturn(true);
        when(kms.dataKeyRefusal(any(), any(), any())).thenReturn(Optional.of(
                new KeyRefusal(null, new AwsException("InvalidKeyUsageException", "wrong kind", 400))));

        assertTrue(authorizer.invocationRefusal(function(KEY)).isEmpty());
    }

    @Test
    void anInvocationOfAFunctionWhoseKeyIsUsableIsNotRefusedAndAsksNoPolicyOfAnyone() {
        assertTrue(authorizer.invocationRefusal(function(KEY)).isEmpty());

        verifyNoInteractions(forwarded);
    }

    private Set<String> actionsAsked() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Forwarded>> uses = ArgumentCaptor.forClass(List.class);
        verify(forwarded).decide(any(), uses.capture(), any(), any());
        return uses.getValue().stream().map(Forwarded::action).collect(Collectors.toSet());
    }

    private static LambdaFunction function(String key) {
        return function(key, FUNCTION);
    }

    private static LambdaFunction function(String key, String arn) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionArn(arn);
        fn.setKmsKeyArn(key);
        return fn;
    }
}
