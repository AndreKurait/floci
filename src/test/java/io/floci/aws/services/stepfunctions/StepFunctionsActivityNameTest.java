package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The names an activity refuses, the same set the CloudFormation provisioner's refusal test pinned (a1c0e23f):
 * a reserved character, whitespace or a control character, a noncharacter or an unpaired surrogate, an empty name,
 * and one over 80 characters (a ValidationException, as AWS answers it). The service refuses them, so a stack create
 * or update does too.
 */
class StepFunctionsActivityNameTest {

    @ParameterizedTest
    @ValueSource(strings = {"bad:name", "bad/name", "bad name", "bad\tname", "bad?name", "bad#name", "bad{name",
            "bad\u007Fname", "bad\uFFFEname", "bad\uFFFFname", "bad\uD800name", "bad\uDBFF\uDFFFname", "", " "})
    void aNameWithAForbiddenCharacterOrNoTextIsRefused(String name) {
        AwsException failure = assertThrows(AwsException.class, () -> StepFunctionsService.validateActivityName(name));
        assertEquals("InvalidName", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals("Invalid Name: '" + name + "'", failure.getMessage());
    }

    /** Measured on AWS (us-east-1): the same text for a space and for a reserved character. */
    @Test
    void theRefusalTextIsTheOneAwsAnswers() {
        assertEquals("Invalid Name: 'floci ref bad'", assertThrows(AwsException.class,
                () -> StepFunctionsService.validateActivityName("floci ref bad")).getMessage());
        assertEquals("Invalid Name: 'floci-ref<bad'", assertThrows(AwsException.class,
                () -> StepFunctionsService.validateActivityName("floci-ref<bad")).getMessage());
    }

    /** Measured on AWS (us-east-1): 81 characters is a ValidationException that names the length constraint. */
    @Test
    void aNameOver80CharactersIsAValidationExceptionNamingTheLengthConstraint() {
        String name = "x".repeat(81);
        AwsException failure = assertThrows(AwsException.class, () -> StepFunctionsService.validateActivityName(name));
        assertEquals("ValidationException", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals("1 validation error detected: Value '" + name + "' at 'name' failed to satisfy constraint: "
                + "Member must have length less than or equal to 80", failure.getMessage());
    }

    @Test
    void aMissingNameIsRefusedAndTheLimitItselfIsAccepted() {
        assertEquals("InvalidName", assertThrows(AwsException.class,
                () -> StepFunctionsService.validateActivityName(null)).getErrorCode());
        assertDoesNotThrow(() -> StepFunctionsService.validateActivityName("x".repeat(80)));
        assertDoesNotThrow(() -> StepFunctionsService.validateActivityName("Good-name_1.2"));
    }
}
