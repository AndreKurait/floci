package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EventBridgeRequestShapesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FAILED = "' failed to satisfy constraint: Member must ";

    /** One violation each, worded as AWS words it for the operation. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "CreateEventBus | {'Name':'orders','LogConfig':{'Level':'WARN'}} | WARN | logConfig.level "
                    + "| satisfy enum value set: [TRACE, ERROR, INFO, OFF]",
            "CreateConnection | {'Name':'c','AuthorizationType':'BEARER','AuthParameters':{}} | BEARER "
                    + "| authorizationType | satisfy enum value set: [BASIC, OAUTH_CLIENT_CREDENTIALS, API_KEY]",
            "ListArchives | {'State':'ARCHIVED'} | ARCHIVED | state | satisfy enum value set: "
                    + "[CREATE_FAILED, ENABLED, UPDATING, UPDATE_FAILED, CREATING, DISABLED]",
            "PutRule | {'Name':'r','ScheduleExpression':'rate(1 day)','State':'enabled'} | enabled | state | satisfy "
                    + "enum value set: [ENABLED_WITH_ALL_CLOUDTRAIL_MANAGEMENT_EVENTS, ENABLED, DISABLED]",
            "DeleteConnection | {'Name':'orders#'} | orders# | name | satisfy regular expression pattern: "
                    + "[\\.\\-_A-Za-z0-9]+",
            "ListRules | {'Limit':101} | 101 | limit | have value less than or equal to 100",
            "RemoveTargets | {'Rule':'r','Ids':[]} | [] | ids | have length greater than or equal to 1",
            "PutTargets | {'Rule':'r','Targets':[{'Id':'a','Arn':'b','EcsParameters':"
                    + "{'TaskDefinitionArn':'t','LaunchType':'fargate'}}]} | fargate "
                    + "| targets.1.member.ecsParameters.launchType | satisfy enum value set: [FARGATE, EXTERNAL, EC2]",
            "RemoveTargets | {'Rule':'r','Ids':['a','b c']} | [a, b c] | ids | satisfy constraint: [Member must have "
                    + "length less than or equal to 64, Member must have length greater than or equal to 1, "
                    + "Member must satisfy regular expression pattern: [\\.\\-_A-Za-z0-9]+]"
    })
    void aViolationQuotesTheValueAndItsRule(String operation, String request, String value, String member,
                                            String rule) {
        assertRefused(operation, request,
                "1 validation error detected: Value '" + value + "' at '" + member + FAILED + rule);
    }

    @Test
    void aStringNamesItsPatternBeforeItsLength() {
        assertRefused("CancelReplay", "{'ReplayName':''}", "2 validation errors detected: "
                + "Value '' at 'replayName" + FAILED + "satisfy regular expression pattern: [\\.\\-_A-Za-z0-9]+; "
                + "Value '' at 'replayName" + FAILED + "have length greater than or equal to 1");
    }

    @Test
    void theViolationsOfSeveralMembersAreAnsweredTogether() {
        String name = "n".repeat(65);
        String description = "d".repeat(513);

        assertRefused("UpdateApiDestination", "{'Description':'" + description + "','Name':'" + name + "'}",
                "2 validation errors detected: Value '" + name + "' at 'name" + FAILED
                        + "have length less than or equal to 64; Value '" + description + "' at 'description" + FAILED
                        + "have length less than or equal to 512");
    }

    @Test
    void theParametersOfAConnectionAreQuotedWithoutTheirValues() {
        String parameter = "{'Key':'k','Value':'secret','IsValueSecret':false}";
        String quoted = "ConnectionBodyParameter(key=k, value=*** REDACTED ***, isValueSecret=false)";

        assertRefused("UpdateConnection", "{'Name':'c','AuthParameters':{'InvocationHttpParameters':{'BodyParameters':["
                        + String.join(",", Collections.nCopies(101, parameter)) + "]}}}",
                "1 validation error detected: Value '" + Collections.nCopies(101, quoted)
                        + "' at 'authParameters.invocationHttpParameters.bodyParameters" + FAILED
                        + "have length less than or equal to 100");
    }

    @Test
    void theStatementsOfATargetAreNotQuoted() {
        assertRefused("PutTargets", "{'Rule':'r','Targets':[{'Id':'a','Arn':'b','RedshiftDataParameters':"
                        + "{'Database':'d','Sqls':['']}}]}",
                "1 validation error detected: Value at 'targets.1.member.redshiftDataParameters.sqls" + FAILED
                        + "satisfy constraint: [Member must have length less than or equal to 100000, "
                        + "Member must have length greater than or equal to 1]");
    }

    @Test
    void theEntriesOfPutEventsAreQuotedAsTheServiceNamesTheirMembers() {
        String quoted = "PutEventsRequestEntry(time=null, source=a, resources=null, detailType=b, eventGroupId=null, "
                + "detail={}, eventBusName=null, traceHeader=null, kmsKeyIdentifier=null, internalMetadata=null)";

        assertRefused("PutEvents", "{'Entries':[" + String.join(",",
                        Collections.nCopies(11, "{'Source':'a','DetailType':'b','Detail':'{}'}")) + "]}",
                "1 validation error detected: Value '" + Collections.nCopies(11, quoted)
                        + "' at 'entries" + FAILED + "have length less than or equal to 10");
    }

    @Test
    void aRequiredMemberIsNamed() {
        assertRefused("PutTargets", "{'Rule':'r','Targets':[{'Arn':'b'}]}",
                "1 validation error detected: Value null at 'targets.1.member.id" + FAILED + "not be null");
        assertRefused("StartReplay", "{'ReplayName':'r','EventStartTime':1,'EventSourceArn':"
                        + "'arn:aws:events:us-east-1:000000000000:archive/a','Destination':{'Arn':'b'}}",
                "1 validation error detected: Value null at 'eventEndTime" + FAILED + "not be null");
    }

    /** AWS holds the header's key to the model and not its value, and names a lower bound of 0. */
    @Test
    void theValueOfATargetsHeaderIsNotChecked() {
        String target = "{'Rule':'r','Targets':[{'Id':'a','Arn':'b','HttpParameters':{'%s':{'%s':'%s'}}}]}";
        String value = "v".repeat(513);
        String rule = "satisfy constraint: [Member must have length less than or equal to 512, Member must have "
                + "length greater than or equal to 0, Member must satisfy regular expression pattern: ";
        String http = "' at 'targets.1.member.httpParameters.";

        assertDoesNotThrow(() -> check("PutTargets", target.formatted("HeaderParameters", "X-Team", value)));
        assertDoesNotThrow(() -> check("PutTargets", target.formatted("HeaderParameters", "X-Team", "a\\u0007")));
        assertRefused("PutTargets", target.formatted("HeaderParameters", "X:Team", "a"), "1 validation error detected: "
                + "Value '{X:Team=a}" + http + "headerParameters' failed to satisfy constraint: Map keys must "
                + rule + "^[!#$%&'*+-.^_`|~0-9a-zA-Z]+$]");
        assertRefused("PutTargets", target.formatted("QueryStringParameters", "team", value),
                "1 validation error detected: Value '{team=" + value + "}" + http + "queryStringParameters' failed to "
                        + "satisfy constraint: Map value must " + rule + "[^\\x00-\\x09\\x0B\\x0C\\x0E-\\x1F\\x7F]+]");
    }

    /** A number too wide for an integer is outside the range, not of another type. */
    @ParameterizedTest
    @CsvSource({"4294967297, less than or equal to 100", "-4294967297, greater than or equal to 1"})
    void aLimitWiderThanAnIntegerIsOutOfRange(String limit, String rule) {
        assertRefused("ListRules", "{'Limit':" + limit + "}",
                "1 validation error detected: Value '" + limit + "' at 'limit" + FAILED + "have value " + rule);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "ListRules | {'Limit':'10'} | STRING_VALUE can not be converted to an Integer",
            "ListRules | {'Limit':1.5} | NUMBER_VALUE can not be converted to an Integer",
            "ListRules | {'NamePrefix':5} | NUMBER_VALUE can not be converted to a String",
            "ListRules | {'NamePrefix':['a']} | Start of list found where not expected",
            "DeleteRule | {'Name':'r1','Force':'true'} | STRING_VALUE can not be converted to a Boolean",
            "PutTargets | {'Rule':'r1','Targets':{'Id':'1'}} | Start of structure or map found where not expected.",
            "PutTargets | {'Rule':'r1','Targets':'1'} | Expected list or null"})
    void aValueOfAnotherTypeIsASerializationException(String operation, String request, String message) {
        AwsException refused = refused(operation, request);
        assertEquals("SerializationException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "PutEvents | {'Entries':[{'Time':1700000000,'Detail':'{}'}]}",
            "PutEvents | {'Entries':[{'EventBusName':'arn:aws-us-gov:events:us-gov-west-1:000000000000:event-bus/a'}]}",
            "PutRule | {'Name':'r','EventBusName':'aws.partner/example.com/a','EventPattern':'{}'}",
            "TagResource | {'ResourceARN':'arn:aws:events:us-east-1:000000000000:rule/r','Tags':[]}",
            "UpdateApiDestination | {'Name':'d','InvocationEndpoint':'http://localhost/hook/*?a=b'}",
            "NoSuchOperation | {'Name':''}"
    })
    void aRequestWithinTheModelPasses(String operation, String request) {
        assertDoesNotThrow(() -> check(operation, request));
    }

    /** PutPartnerEvents has no use here, so PutEvents takes a partner's bus, but no other name with a slash. */
    @Test
    void aPartnerBusTakesEvents() {
        String entry = "{'Entries':[{'Source':'s','DetailType':'t','Detail':'{}','EventBusName':'%s'}]}";
        String bus = "aws.partner/example.com/orders";
        assertDoesNotThrow(() -> check("PutEvents", entry.formatted(bus)));
        assertDoesNotThrow(() -> check("PutEvents",
                entry.formatted("arn:aws:events:us-east-1:000000000000:event-bus/" + bus)));
        assertThrows(AwsException.class, () -> check("PutEvents", entry.formatted("orders/new")));
    }

    private static void check(String operation, String request) {
        EventBridgeRequestShapes.check(operation, JSON.readTree(request.replace('\'', '"')), (member, name) -> false);
    }

    private static void assertRefused(String operation, String request, String message) {
        AwsException refused = refused(operation, request);
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private static AwsException refused(String operation, String request) {
        return assertThrows(AwsException.class, () -> check(operation, request));
    }
}
