package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnReadAccess;
import io.floci.aws.services.ssm.SessionParameterReader.ParameterValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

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

    @Test
    void aGoneParameterOfTheDeployedTemplateHasTheValueThatWasKept() {
        when(reads.parameter("/app/name", true, REGION))
                .thenThrow(new AwsException("ParameterNotFound", "gone", 400));
        when(reads.parameterVersion("/app/name", 2, REGION))
                .thenThrow(new AwsException("ParameterVersionNotFound", "gone", 400));
        when(reads.parameter("/app/other", true, REGION)).thenReturn(new ParameterValue("String", "now"));
        Map<String, String> kept = Map.of("{{resolve:ssm:/app/name}}", "a$1", "{{resolve:ssm:/app/name:2}}", "second",
                "{{resolve:ssm:/app/other}}", "then");

        assertEquals("a$1-second-now", references.resolveDeployed(
                "{{resolve:ssm:/app/name}}-{{resolve:ssm:/app/name:2}}-{{resolve:ssm:/app/other}}", REGION, kept));
    }

    @Test
    void aGoneParameterForWhichNothingWasKeptFails() {
        when(reads.parameter("/app/name", true, REGION))
                .thenThrow(new AwsException("ParameterNotFound", "gone", 400));
        String reference = "{{resolve:ssm:/app/name}}";

        assertEquals("ParameterNotFound", assertThrows(AwsException.class,
                () -> references.resolveDeployed(reference, REGION, Map.of())).getErrorCode());
        assertEquals("ParameterNotFound", assertThrows(AwsException.class,
                () -> references.resolveDynamicReferences(reference, REGION, false)).getErrorCode());
    }

    /** A kept value is no way round a policy that denies the parameter, nor round what else refuses the read. */
    @ParameterizedTest
    @ValueSource(strings = {"AccessDeniedException", "InvalidKeyId", "ThrottlingException"})
    void aRefusedReadOfTheDeployedTemplateIsNotAnsweredWithTheKeptValue(String code) {
        String reference = "{{resolve:ssm:/app/name}}";
        when(reads.parameter("/app/name", true, REGION)).thenThrow(new AwsException(code, "refused", 400));

        assertEquals(code, assertThrows(AwsException.class,
                () -> references.resolveDeployed(reference, REGION, Map.of(reference, "then"))).getErrorCode());
    }

    @Test
    void nothingKeptAnswersForASecretReference() {
        String secure = "{{resolve:ssm-secure:/app/password}}";
        String secret = "{{resolve:secretsmanager:db:SecretString}}";
        when(reads.secretString("db", null, null, REGION))
                .thenThrow(new AwsException("ParameterNotFound", "gone", 400));
        Map<String, String> kept = Map.of(secure, "one", secret, "two");

        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> references.resolveDeployed(secure, REGION, kept)).getErrorCode());
        assertThrows(AwsException.class, () -> references.resolveDeployed(secret, REGION, kept));
    }

    /** The parameter is not read, so what it is by now, another type or one the reader may not read, is no matter. */
    @Test
    void aRollbackHasWhatWasKeptAlsoOfAParameterThatIsThere() {
        when(reads.parameter("/app/other", true, REGION)).thenReturn(new ParameterValue("String", "now"));
        Map<String, String> kept = Map.of("{{resolve:ssm:/app/name}}", "a$1", "{{resolve:ssm:/app/name:2}}", "second");

        assertEquals("a$1-second-now", references.resolveAsDeployed(
                "{{resolve:ssm:/app/name}}-{{resolve:ssm:/app/name:2}}-{{resolve:ssm:/app/other}}", REGION, false,
                kept));

        verify(reads).parameter("/app/other", true, REGION);
        verifyNoMoreInteractions(reads);
    }

    @Test
    void aRollbackReadsASecretAsEver() {
        String secure = "{{resolve:ssm-secure:/app/password}}";
        String secret = "{{resolve:secretsmanager:db:SecretString}}";
        when(reads.secretString("db", null, null, REGION)).thenReturn("live");
        when(reads.parameter("/app/password", true, REGION)).thenReturn(new ParameterValue("SecureString", "live-too"));
        Map<String, String> kept = Map.of(secure, "one", secret, "two");

        assertEquals("live-too live", references.resolveAsDeployed(secure + " " + secret, REGION, true, kept));
        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> references.resolveAsDeployed(secure, REGION, false, kept)).getErrorCode());
    }

    @Test
    void aTextHoldsOnlyWhatWasKept() {
        String kept = "{{resolve:ssm:/app/name}}";
        Map<String, String> values = Map.of(kept, "then");

        assertTrue(CfnDynamicReferences.holdsOnlyKept("no reference", Map.of()));
        assertTrue(CfnDynamicReferences.holdsOnlyKept(kept + " and " + kept, values));
        for (String other : List.of("{{resolve:ssm:/app/name:2}}", "{{resolve:ssm-secure:/app/name}}",
                "{{resolve:secretsmanager:db:SecretString}}", "{{resolve:ssm:/app/name")) {
            assertFalse(CfnDynamicReferences.holdsOnlyKept(kept + other, values), other);
        }
    }

    @Test
    void onlyThePlainParametersOfAValueAreToBeKept() {
        when(reads.parameter("/app/name", true, REGION)).thenReturn(new ParameterValue("StringList", "a,b"));
        when(reads.parameterVersion("/app/name", 2, REGION)).thenReturn(new ParameterValue("String", "second"));
        when(reads.parameter("/app/secured", true, REGION)).thenReturn(new ParameterValue("SecureString", "secret-1"));
        when(reads.parameter("/app/denied", true, REGION))
                .thenThrow(new AwsException("AccessDeniedException", "refused", 400));

        assertEquals(Map.of("{{resolve:ssm:/app/name}}", "a,b", "{{resolve:ssm:/app/name:2}}", "second"),
                references.plainParameters("x {{resolve:ssm:/app/name}} {{resolve:ssm:/app/name:2}}"
                        + " {{resolve:ssm:/app/secured}} {{resolve:ssm:/app/denied}}"
                        + " {{resolve:ssm-secure:/app/password}} {{resolve:secretsmanager:db:SecretString}}", REGION));

        // Neither secret was even read.
        verify(reads).parameter("/app/name", true, REGION);
        verify(reads).parameterVersion("/app/name", 2, REGION);
        verify(reads).parameter("/app/secured", true, REGION);
        verify(reads).parameter("/app/denied", true, REGION);
        verifyNoMoreInteractions(reads);
    }
}
