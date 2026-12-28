package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.CheckDecision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.SessionParameterReader.ParameterValue;
import io.floci.aws.services.ssm.SsmSecureStringReads.Stored;
import io.floci.aws.services.ssm.SsmService.SecretRead;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A parameter is read for a session as ssm:GetParameters of it, and a SecureString's plaintext or a secret
 * reference's secret with what reading that value takes, the reader the same one that makes a direct read.
 */
class SessionParameterReaderTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String NAME = "/app/db/password";
    private static final String PARAMETER_ARN = "arn:aws:ssm:" + REGION + ":" + ACCOUNT + ":parameter" + NAME;
    private static final String SESSION_ARN = "arn:aws:sts::" + ACCOUNT + ":assumed-role/stack/AWSCloudFormation";
    private static final String REFUSAL = "User: " + SESSION_ARN + " is not authorized to perform: ssm:GetParameters "
            + "on resource: " + PARAMETER_ARN + " because no identity-based policy allows the ssm:GetParameters action";

    private final SsmService ssm = mock(SsmService.class);
    private final SsmSecureStringReads secureStrings = mock(SsmSecureStringReads.class);
    private final SecretKeyAuthorizer secretKeys = mock(SecretKeyAuthorizer.class);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final IamEnforcementFilter filter = mock(IamEnforcementFilter.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final SessionParameterReader reader = new SessionParameterReader(ssm, secureStrings, secretKeys,
            roleAccess, filter, regions);
    private final CallerContext policies = CallerContext.of(List.of("{\"Statement\":[]}"));
    private final CallerArns arns = CallerArns.accountRoot(SESSION_ARN, ACCOUNT);
    private final Caller.Session session = new Caller.Session(policies, arns);

    @BeforeEach
    void setUp() {
        when(filter.enforces()).thenReturn(true);
        when(regions.partitionForRegion(REGION)).thenReturn("aws");
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(roleAccess.requestRefusalAs(eq("ssm:GetParameters"), any(SentRequest.class), eq("aws"), eq(REGION),
                eq(ACCOUNT), any(CheckDecision.class), any())).thenAnswer(invocation -> invocation
                        .<CheckDecision>getArgument(5)
                        .refusal(new RequestChecks.Check("ssm:GetParameters", PARAMETER_ARN, Map.of()), Map.of()));
        when(roleAccess.sessionRefusal(any(), any(), eq("ssm:GetParameters"), eq(PARAMETER_ARN), eq(REGION), any(),
                any())).thenReturn(Optional.empty());
        when(ssm.secretRead(anyString(), anyString())).thenReturn(Optional.empty());
    }

    private static Parameter parameter(String type, String value) {
        Parameter parameter = new Parameter(NAME, value, type);
        parameter.setArn(PARAMETER_ARN);
        return parameter;
    }

    private void refuseTheSession() {
        when(roleAccess.sessionRefusal(any(), any(), eq("ssm:GetParameters"), eq(PARAMETER_ARN), eq(REGION), any(),
                any())).thenReturn(Optional.of(REFUSAL));
    }

    @Test
    void withEnforcementOffAValueIsReadAsStoredAndNothingIsChecked() {
        when(filter.enforces()).thenReturn(false);
        when(ssm.getParameter(NAME, REGION)).thenReturn(parameter("SecureString", "plain"));
        when(ssm.getParameter(NAME, false, REGION)).thenReturn(parameter("String", "stored"));

        assertEquals(new ParameterValue("SecureString", "plain"), reader.read(null, NAME, true, REGION));
        assertEquals(new ParameterValue("String", "stored"), reader.read(null, NAME, false, REGION));

        verifyNoInteractions(roleAccess, secureStrings, secretKeys);
    }

    @Test
    void withEnforcementOffAVersionIsReadAsStored() {
        when(filter.enforces()).thenReturn(false);
        when(ssm.getParameterHistory(NAME, REGION)).thenReturn(List.of(version(1, "String", "old"),
                version(2, "String", "new")));

        assertEquals(new ParameterValue("String", "old"), reader.readVersion(null, NAME, 1, true, REGION));

        verifyNoInteractions(roleAccess, secureStrings, secretKeys);
    }

    @Test
    void aReadWithNoCallerIsRefusedBeforeAnythingIsRead() {
        for (Caller.Session none : new Caller.Session[] {null, new Caller.Session(null, arns),
                new Caller.Session(policies, null)}) {
            AwsException refused = assertThrows(AwsException.class, () -> reader.read(none, NAME, true, REGION));
            assertEquals("AccessDeniedException", refused.getErrorCode());
            assertEquals("The request names no caller.", refused.getMessage());
            assertThrows(AwsException.class, () -> reader.readVersion(none, NAME, 1, true, REGION));
        }

        verifyNoInteractions(ssm, secureStrings, secretKeys);
    }

    @Test
    void aSessionTheParameterRefusesGetsAccessDeniedAndTheParameterIsNeverRead() {
        refuseTheSession();

        AwsException refused = assertThrows(AwsException.class, () -> reader.read(session, NAME, true, REGION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(REFUSAL, refused.getMessage());
        assertThrows(AwsException.class, () -> reader.readVersion(session, NAME, 1, true, REGION));
        verify(ssm, never()).getParameter(anyString(), anyBoolean(), anyString());
        verify(ssm, never()).getParameter(anyString(), anyString());
        verify(ssm, never()).getParameterHistory(anyString(), anyString());
        verifyNoInteractions(secureStrings, secretKeys);
    }

    @Test
    void theCheckIsGetParametersWithTheNameAndWhetherItDecrypts() {
        when(ssm.getParameter(NAME, true, REGION)).thenReturn(parameter("String", "value"));

        reader.read(session, NAME, true, REGION);

        ArgumentCaptor<SentRequest> sent = ArgumentCaptor.forClass(SentRequest.class);
        verify(roleAccess).requestRefusalAs(eq("ssm:GetParameters"), sent.capture(), eq("aws"), eq(REGION),
                eq(ACCOUNT), any(CheckDecision.class), any());
        JsonNode body = sent.getValue().body();
        assertEquals(NAME, body.path("Names").path(0).asString());
        assertEquals(true, body.path("WithDecryption").asBoolean());
        verify(roleAccess).sessionRefusal(eq(policies), eq(arns), eq("ssm:GetParameters"), eq(PARAMETER_ARN),
                eq(REGION), any(), eq(body));
    }

    @Test
    void aStringParameterAnAllowedSessionReadsIsReadAsStored() {
        when(ssm.getParameter(NAME, true, REGION)).thenReturn(parameter("String", "value"));

        assertEquals(new ParameterValue("String", "value"), reader.read(session, NAME, true, REGION));

        verifyNoInteractions(secureStrings, secretKeys);
    }

    @Test
    void aSecureStringIsDecryptedForTheSessionByTheKeyThatEncryptedIt() {
        Parameter stored = parameter("SecureString", "ciphertext");
        stored.setEncryptedValue("ciphertext");
        when(ssm.getParameter(NAME, true, REGION)).thenReturn(stored);
        when(secureStrings.plaintext(eq("GetParameters"), any(JsonNode.class), eq(session), any(Stored.class),
                eq(REGION))).thenReturn("plaintext");

        assertEquals(new ParameterValue("SecureString", "plaintext"), reader.read(session, NAME, true, REGION));

        ArgumentCaptor<Stored> value = ArgumentCaptor.forClass(Stored.class);
        verify(secureStrings).plaintext(eq("GetParameters"), any(JsonNode.class), eq(session), value.capture(),
                eq(REGION));
        assertEquals(PARAMETER_ARN, value.getValue().parameterArn());
    }

    @Test
    void aSecureStringTheKeyRefusesTheSessionIsNotAnswered() {
        Parameter stored = parameter("SecureString", "ciphertext");
        stored.setEncryptedValue("ciphertext");
        when(ssm.getParameter(NAME, true, REGION)).thenReturn(stored);
        when(secureStrings.plaintext(eq("GetParameters"), any(JsonNode.class), eq(session), any(Stored.class),
                eq(REGION))).thenThrow(new AwsException("AccessDeniedException", "kms:Decrypt refused", 400));

        AwsException refused = assertThrows(AwsException.class, () -> reader.read(session, NAME, true, REGION));

        assertEquals("kms:Decrypt refused", refused.getMessage());
    }

    @Test
    void withoutDecryptionASecureStringAnswersItsCiphertextAndNothingIsDecrypted() {
        Parameter stored = parameter("SecureString", "plain-in-memory");
        stored.setEncryptedValue("Y2lwaGVy");
        when(ssm.getParameter(NAME, false, REGION)).thenReturn(stored);

        assertEquals(new ParameterValue("SecureString", "Y2lwaGVy"), reader.read(session, NAME, false, REGION));

        verifyNoInteractions(secureStrings, secretKeys);
    }

    @Test
    void aReferenceToASecretIsReadWithTheSecretsOwnChecksForTheSession() {
        String reference = "/aws/reference/secretsmanager/db";
        when(ssm.secretRead(reference, REGION)).thenReturn(Optional.of(new SecretRead("db", "v1", "AWSCURRENT")));
        SecretVersion version = new SecretVersion();
        version.setSecretString("hunter2");
        when(secretKeys.getSecretValue(session, "db", "v1", "AWSCURRENT", REGION)).thenReturn(version);
        when(roleAccess.requestRefusalAs(eq("ssm:GetParameters"), any(SentRequest.class), eq("aws"), eq(REGION),
                eq(ACCOUNT), any(CheckDecision.class), any())).thenReturn(Optional.empty());

        assertEquals(new ParameterValue("SecureString", "hunter2"), reader.read(session, reference, true, REGION));

        verify(ssm, never()).getParameter(anyString(), anyBoolean(), anyString());
        verifyNoInteractions(secureStrings);
    }

    @Test
    void aSecretTheSessionMayNotReadIsRefusedAsAReadOfItIs() {
        String reference = "/aws/reference/secretsmanager/db";
        when(ssm.secretRead(reference, REGION)).thenReturn(Optional.of(new SecretRead("db", null, null)));
        when(secretKeys.getSecretValue(session, "db", null, null, REGION))
                .thenThrow(new AwsException("AccessDeniedException", "secretsmanager:GetSecretValue refused", 400));
        when(roleAccess.requestRefusalAs(eq("ssm:GetParameters"), any(SentRequest.class), eq("aws"), eq(REGION),
                eq(ACCOUNT), any(CheckDecision.class), any())).thenReturn(Optional.empty());

        AwsException refused = assertThrows(AwsException.class,
                () -> reader.read(session, reference, true, REGION));

        assertEquals("secretsmanager:GetSecretValue refused", refused.getMessage());
    }

    @Test
    void aVersionIsDecryptedForTheSessionAndAMissingOneIsNotFound() {
        ParameterHistory old = version(1, "SecureString", "ciphertext");
        old.setEncryptedValue("ciphertext");
        when(ssm.getParameterHistory(NAME, REGION)).thenReturn(List.of(old, version(2, "String", "new")));
        when(ssm.parameterArn(NAME, REGION)).thenReturn(PARAMETER_ARN);
        when(secureStrings.plaintext(eq("GetParameters"), any(JsonNode.class), eq(session), any(Stored.class),
                eq(REGION))).thenReturn("plaintext");

        assertEquals(new ParameterValue("SecureString", "plaintext"),
                reader.readVersion(session, NAME, 1, true, REGION));
        assertEquals(new ParameterValue("String", "new"), reader.readVersion(session, NAME, 2, true, REGION));
        AwsException missing = assertThrows(AwsException.class, () -> reader.readVersion(session, NAME, 9, true, REGION));

        assertEquals("ParameterVersionNotFound", missing.getErrorCode());
        assertEquals("Parameter version 9 not found.", missing.getMessage());
    }

    @Test
    void aVersionWithoutDecryptionAnswersItsCiphertext() {
        ParameterHistory old = version(1, "SecureString", "plain-in-memory");
        old.setEncryptedValue("Y2lwaGVy");
        when(ssm.getParameterHistory(NAME, REGION)).thenReturn(List.of(old));

        assertEquals(new ParameterValue("SecureString", "Y2lwaGVy"),
                reader.readVersion(session, NAME, 1, false, REGION));

        verifyNoInteractions(secureStrings);
    }

    private static ParameterHistory version(long number, String type, String value) {
        ParameterHistory version = new ParameterHistory();
        version.setVersion(number);
        version.setType(type);
        version.setValue(value);
        return version;
    }
}
