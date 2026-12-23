package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LambdaInvocationRequestChecksTest {

    private final ResourceArnBuilder builder = new ResourceArnBuilder();

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "handler|arn:aws:lambda:us-east-1:111122223333:function:handler:live",
            "222233334444:function:handler|arn:aws:lambda:us-east-1:222233334444:function:handler:live",
            "handler:live|arn:aws:lambda:us-east-1:111122223333:function:handler:live",
            "arn:aws:lambda:eu-west-1:222233334444:function:handler|arn:aws:lambda:eu-west-1:222233334444:function:handler:live",
            "arn:aws:lambda:eu-west-1:222233334444:function:handler:live|arn:aws:lambda:eu-west-1:222233334444:function:handler:live",
            "arn:aws-cn:lambda:cn-north-1:222233334444:function:handler|arn:aws-cn:lambda:cn-north-1:222233334444:function:handler:live"
    })
    void invocationChecksUseTheEffectiveAliasWithoutChangingTheRequest(String name, String expected) {
        for (String operation : List.of("lambda:Invoke", "lambda:InvokeWithResponseStream")) {
            ObjectNode request = JacksonConfig.jsonMapper().createObjectNode()
                    .put("FunctionName", name).put("Qualifier", "live");
            ObjectNode original = request.deepCopy();

            List<RequestChecks.Check> checks = builder.requestChecks(
                    operation, request, "aws", "us-east-1", "111122223333", new PassedRoleLookups(null, List.of()));

            assertEquals(List.of(expected), checks.stream().map(RequestChecks.Check::resource).toList());
            assertEquals(List.of("lambda:InvokeFunction"),
                    checks.stream().map(RequestChecks.Check::action).toList());
            assertEquals(original, request);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "handler|arn:aws:lambda:us-east-1:111122223333:function:handler",
            "222233334444:function:handler|arn:aws:lambda:us-east-1:222233334444:function:handler",
            "handler:live|arn:aws:lambda:us-east-1:111122223333:function:handler:live",
            "arn:aws:lambda:eu-west-1:222233334444:function:handler|arn:aws:lambda:eu-west-1:222233334444:function:handler",
            "arn:aws:lambda:eu-west-1:222233334444:function:handler:live|arn:aws:lambda:eu-west-1:222233334444:function:handler:live",
            "arn:aws-cn:lambda:cn-north-1:222233334444:function:handler|arn:aws-cn:lambda:cn-north-1:222233334444:function:handler"
    })
    void invocationChecksUseTheTargetScopeWithoutASeparateQualifier(String name, String expected) {
        for (String operation : List.of("lambda:Invoke", "lambda:InvokeWithResponseStream")) {
            ObjectNode request = JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", name);
            ObjectNode original = request.deepCopy();

            List<RequestChecks.Check> checks = builder.requestChecks(
                    operation, request, "aws", "us-east-1", "111122223333", new PassedRoleLookups(null, List.of()));

            assertEquals(List.of(expected), checks.stream().map(RequestChecks.Check::resource).toList());
            assertEquals(original, request);
        }
    }

    @Test
    void unqualifiedInvocationsStayUnqualified() {
        for (String qualifier : new String[] {null, "", " "}) {
            ObjectNode request = JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", "handler");
            if (qualifier != null) {
                request.put("Qualifier", qualifier);
            }

            List<RequestChecks.Check> checks = builder.requestChecks(
                    "lambda:Invoke", request, "aws", "us-east-1", "111122223333",
                            new PassedRoleLookups(null, List.of()));

            assertEquals(List.of("arn:aws:lambda:us-east-1:111122223333:function:handler"),
                    checks.stream().map(RequestChecks.Check::resource).toList());
        }
    }

    @Test
    void conflictingQualifiersAreRejectedBeforeAnInvocationCanBeAuthorized() {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode()
                .put("FunctionName", "handler:live").put("Qualifier", "other");

        AwsException failure = assertThrows(AwsException.class, () -> builder.requestChecks(
                "lambda:Invoke", request, "aws", "us-east-1", "111122223333", new PassedRoleLookups(null, List.of())));

        assertEquals("InvalidParameterValueException", failure.getErrorCode());
    }
}
