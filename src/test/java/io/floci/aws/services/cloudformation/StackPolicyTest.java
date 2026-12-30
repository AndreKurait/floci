package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.StackPolicy.Action;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a stack policy says of an update, by the CloudFormation User Guide's page on stack policies. */
class StackPolicyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ALLOW_ALL = """
            {"Effect": "Allow", "Action": "Update:*", "Principal": "*", "Resource": "*"}""";
    private static final String NOT_ALLOWED = "Action not allowed by stack policy";
    private static final String QUEUE = "AWS::SQS::Queue";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDenyStatementOverridesAnAllowStatementWhateverTheirOrder(boolean denyFirst) {
        String deny = """
                {"Effect": "Deny", "Action": "Update:Replace", "Principal": "*",
                 "Resource": "LogicalResourceId/Kept"}""";
        StackPolicy policy = policy(denyFirst ? deny + "," + ALLOW_ALL : ALLOW_ALL + "," + deny);

        assertEquals(Optional.of("Action denied by stack policy: Statement [#1] does not allow [Update:Replace] for "
                + "resource [LogicalResourceId/Kept];"), policy.refusal(Action.REPLACE, "Kept", QUEUE));
        assertEquals(Optional.empty(), policy.refusal(Action.MODIFY, "Kept", QUEUE));
        assertEquals(Optional.empty(), policy.refusal(Action.DELETE, "Kept", QUEUE));
        assertEquals(Optional.empty(), policy.refusal(Action.REPLACE, "Other", QUEUE));
    }

    /** The refusal quotes the statement as it is written, not what the update asked for. */
    @Test
    void theRefusalQuotesTheStatement() {
        StackPolicy policy = policy(ALLOW_ALL + """
                , {"Effect": "Deny", "Action": ["Update:Replace", "Update:Delete"], "Principal": "*",
                   "Resource": "*"}""");

        assertEquals(Optional.of("Action denied by stack policy: Statement [#1] does not allow [Update:Replace, "
                + "Update:Delete] for resource [*];"), policy.refusal(Action.DELETE, "Any", QUEUE));
    }

    @Test
    void whatNoStatementAllowsIsRefused() {
        StackPolicy policy = policy("""
                {"Effect": "Allow", "Action": "Update:Modify", "Principal": "*",
                 "Resource": "LogicalResourceId/Free*"}""");

        assertEquals(Optional.empty(), policy.refusal(Action.MODIFY, "FreeQueue", QUEUE));
        assertEquals(Optional.of(NOT_ALLOWED), policy.refusal(Action.REPLACE, "FreeQueue", QUEUE));
        assertEquals(Optional.of(NOT_ALLOWED), policy.refusal(Action.MODIFY, "freeQueue", QUEUE));
        assertEquals(Optional.of(NOT_ALLOWED), policy.refusal(Action.MODIFY, "Other", QUEUE));
        assertEquals(Optional.of(NOT_ALLOWED),
                new StackPolicy(MAPPER.readTree("{}")).refusal(Action.MODIFY, "Any", QUEUE));
    }

    @Test
    void notActionAllowsEveryOtherAction() {
        StackPolicy policy = policy("""
                {"Effect": "Allow", "NotAction": "Update:Delete", "Principal": "*", "Resource": "*"}""");

        assertEquals(Optional.empty(), policy.refusal(Action.MODIFY, "Any", QUEUE));
        assertEquals(Optional.empty(), policy.refusal(Action.REPLACE, "Any", QUEUE));
        assertEquals(Optional.of(NOT_ALLOWED), policy.refusal(Action.DELETE, "Any", QUEUE));
    }

    /**
     * "A default denial blocks an update only when both evaluations result in a denied status", so an Allow statement
     * leaving a logical ID out does not protect it. A Deny statement with NotResource leaves it out of the denial.
     */
    @Test
    void notResourceProtectsNothingFromAnAllowStatement() {
        String notResource = """
                "Action": "Update:*", "Principal": "*", "NotResource": "LogicalResourceId/Kept"}""";

        assertEquals(Optional.empty(),
                policy("{\"Effect\": \"Allow\", " + notResource).refusal(Action.DELETE, "Kept", QUEUE));
        StackPolicy deny = policy(ALLOW_ALL + ", {\"Effect\": \"Deny\", " + notResource);
        assertEquals(Optional.empty(), deny.refusal(Action.DELETE, "Kept", QUEUE));
        assertEquals(Optional.of("Action denied by stack policy: Statement [#1] does not allow [Update:*] for "
                + "resource [LogicalResourceId/Other];"), deny.refusal(Action.DELETE, "Other", QUEUE));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            StringEquals | "AWS::SQS::Queue"                       | true
            StringEquals | ["AWS::SNS::Topic", "AWS::SQS::Queue"]  | true
            StringEquals | "AWS::SQS::*"                           | false
            StringEquals | "AWS::SNS::Topic"                       | false
            StringLike   | "AWS::SQS::*"                           | true
            StringLike   | ["AWS::EC2::*", "AWS::SNS::*"]          | false
            """)
    void aConditionNamesTheResourceTypes(String operator, String types, boolean holds) {
        String statement = """
                "Action": "Update:*", "Principal": "*", "Resource": "*", "Condition": {"%s": {"ResourceType": %s}}}"""
                .formatted(operator, types);

        assertEquals(holds, policy(ALLOW_ALL + ", {\"Effect\": \"Deny\", " + statement)
                .refusal(Action.MODIFY, "Any", QUEUE).isPresent());
        assertEquals(holds, policy("{\"Effect\": \"Allow\", " + statement)
                .refusal(Action.MODIFY, "Any", QUEUE).isEmpty());
    }

    /** A condition the guide does not name is not read as one that lets the update through. */
    @ParameterizedTest
    @ValueSource(strings = {
        "{\"StringNotEquals\": {\"ResourceType\": \"AWS::SNS::Topic\"}}",
        "{\"StringEquals\": {\"aws:username\": \"someone\"}}",
        "{\"StringEquals\": \"AWS::SQS::Queue\"}",
        "\"AWS::SQS::Queue\""
    })
    void aConditionThatCannotBeReadAllowsNothing(String condition) {
        String statement = """
                "Action": "Update:*", "Principal": "*", "Resource": "*", "Condition": %s}""".formatted(condition);

        assertEquals(Optional.of(NOT_ALLOWED), policy("{\"Effect\": \"Allow\", " + statement)
                .refusal(Action.MODIFY, "Any", QUEUE));
        assertTrue(policy(ALLOW_ALL + ", {\"Effect\": \"Deny\", " + statement)
                .refusal(Action.MODIFY, "Any", QUEUE).isPresent());
    }

    @Test
    void aLogicalIdTheTemplateLacksIsNamed() {
        StackPolicy policy = policy(ALLOW_ALL + """
                , {"Effect": "Deny", "Action": "Update:*", "Principal": "*",
                   "Resource": ["LogicalResourceId/Critical*", "LogicalResourceId/Kept"]}""");

        assertEquals(Optional.empty(), policy.unknownLogicalId(MAPPER.readTree("{\"Kept\": {}}")));
        assertEquals(Optional.of("Unknown logical id 'LogicalResourceId/Kept' in statement {} - stack policies can "
                + "only be applied to logical ids referenced in the template"),
                policy.unknownLogicalId(MAPPER.readTree("{\"Other\": {}}")));
    }

    private static StackPolicy policy(String statements) {
        return new StackPolicy(MAPPER.readTree("{\"Statement\": [" + statements + "]}"));
    }
}
