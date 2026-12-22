package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnReadAccess;
import io.floci.aws.services.ssm.SessionParameterReader.ParameterValue;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Every secret and parameter a dynamic reference names is read through {@link CfnReadAccess}, and only through it. */
class CfnDynamicReferencesTest {

    private static final String REGION = "us-east-1";

    private final CfnReadAccess reads = mock(CfnReadAccess.class);
    private final CfnDynamicReferences references = new CfnDynamicReferences(reads, JacksonConfig.jsonMapper());

    @Test
    void aSecretIsReadThroughTheReadAccessWithTheVersionAndStageTheReferenceNames() {
        when(reads.secretString("db", null, "AWSPREVIOUS", REGION)).thenReturn("{\"password\":\"hunter2\"}");

        assertEquals("hunter2", references.resolveDynamicReferences(
                "{{resolve:secretsmanager:db:SecretString:password:AWSPREVIOUS}}", REGION, false));

        verify(reads).secretString("db", null, "AWSPREVIOUS", REGION);
        verifyNoMoreInteractions(reads);
    }

    @Test
    void aSecretNamedByArnIsReadInTheRegionOfItsArn() {
        String arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:db-AbCdEf";
        when(reads.secretString(arn, null, null, "eu-west-1")).thenReturn("whole");

        assertEquals("whole", references.resolveDynamicReferences(
                "{{resolve:secretsmanager:" + arn + ":SecretString}}", REGION, false));
    }

    @Test
    void aRefusedReadIsNotAnsweredAndIsNotRetried() {
        when(reads.secretString(anyString(), isNull(), isNull(), anyString()))
                .thenThrow(new AwsException("AccessDeniedException", "refused", 400));

        AwsException refused = assertThrows(AwsException.class, () -> references.resolveDynamicReferences(
                "{{resolve:secretsmanager:db:SecretString}}", REGION, false));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        verify(reads).secretString("db", null, null, REGION);
        verifyNoMoreInteractions(reads);
    }

    @Test
    void anSsmParameterIsReadThroughTheReadAccess() {
        when(reads.parameter("/app/name", true, REGION)).thenReturn(new ParameterValue("String", "value"));

        assertEquals("value", references.resolveDynamicReferences("{{resolve:ssm:/app/name}}", REGION, false));
    }

    @Test
    void anSsmSecureParameterIsReadThroughTheReadAccessWhereTheTargetAllowsIt() {
        when(reads.parameter("/app/password", true, REGION)).thenReturn(new ParameterValue("SecureString", "pw"));

        assertEquals("pw", references.resolveDynamicReferences("{{resolve:ssm-secure:/app/password}}", REGION, true));
    }

    @Test
    void anSsmSecureReferenceWhereTheTargetDoesNotAllowItReadsNothing() {
        assertThrows(AwsException.class,
                () -> references.resolveDynamicReferences("{{resolve:ssm-secure:/app/password}}", REGION, false));

        verifyNoMoreInteractions(reads);
    }

    /** A SecureString is no value for {{resolve:ssm}}: it is refused, and what it decrypted to is in no message. */
    @Test
    void aSecureStringUnderSsmIsRefusedWithoutItsValueInTheMessage() {
        when(reads.parameter("/app/password", true, REGION))
                .thenReturn(new ParameterValue("SecureString", "plaintext-secret"));

        AwsException refused = assertThrows(AwsException.class,
                () -> references.resolveDynamicReferences("{{resolve:ssm:/app/password}}", REGION, true));

        assertEquals("ValidationError", refused.getErrorCode());
        assertFalse(refused.getMessage().contains("plaintext-secret"), refused.getMessage());
    }

    @Test
    void aVersionedParameterIsReadByVersionThroughTheReadAccess() {
        when(reads.parameterVersion("/app/name", 2, REGION)).thenReturn(new ParameterValue("String", "old"));

        assertEquals("old", references.resolveDynamicReferences("{{resolve:ssm:/app/name:2}}", REGION, false));

        verify(reads).parameterVersion("/app/name", 2, REGION);
        verifyNoMoreInteractions(reads);
    }

    @Test
    void aRefusedParameterReadIsNotAnswered() {
        when(reads.parameter(anyString(), anyBoolean(), anyString()))
                .thenThrow(new AwsException("AccessDeniedException", "refused", 400));
        when(reads.parameterVersion(anyString(), anyLong(), anyString()))
                .thenThrow(new AwsException("AccessDeniedException", "refused", 400));

        assertThrows(AwsException.class,
                () -> references.resolveDynamicReferences("{{resolve:ssm:/app/name}}", REGION, false));
        assertThrows(AwsException.class,
                () -> references.resolveDynamicReferences("{{resolve:ssm:/app/name:3}}", REGION, false));
    }

    @Test
    void aStringWithNoReferenceReadsNothing() {
        assertTrue(CfnDynamicReferences.holdsDynamicReference("a {{resolve:ssm:/p}} b"));
        assertEquals("plain", references.resolveDynamicReferences("plain", REGION, false));

        verifyNoMoreInteractions(reads);
    }
}
