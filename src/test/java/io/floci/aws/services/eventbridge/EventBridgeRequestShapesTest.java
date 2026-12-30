package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class EventBridgeRequestShapesTest {

    private static final ObjectMapper JSON = JacksonConfig.capitalizedNamesMapper();
    private static final String FAILED = "' failed to satisfy constraint: Member must ";

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "'Arn':'b','Id':'a b' | 'a b' | id | satisfy regular expression pattern: [\\.\\-_A-Za-z0-9]+",
            "'Id':'a' | null | arn | not be null",
            "'Arn':'b' | null | id | not be null",
            "'Id':'a','Arn':'b','EcsParameters':{'TaskCount':1} | null | ecsParameters.taskDefinitionArn | not be null",
            "'Id':'a','Arn':'b','EcsParameters':{'TaskDefinitionArn':''} | '' | ecsParameters.taskDefinitionArn "
                    + "| have length greater than or equal to 1",
            "'Id':'a','Arn':'b','EcsParameters':{'TaskDefinitionArn':'t','LaunchType':'fargate'} | 'fargate' "
                    + "| ecsParameters.launchType | satisfy enum value set: [FARGATE, EXTERNAL, EC2]",
            "'Id':'a','Arn':'b','EcsParameters':{'TaskDefinitionArn':'t','PropagateTags':''} | '' "
                    + "| ecsParameters.propagateTags | satisfy enum value set: [TASK_DEFINITION]",
            "'Id':'a','Arn':'b','EcsParameters':{'TaskDefinitionArn':'t','NetworkConfiguration':"
                    + "{'awsvpcConfiguration':{}}} | null "
                    + "| ecsParameters.networkConfiguration.awsvpcConfiguration.subnets | not be null",
            "'Id':'a','Arn':'b','EcsParameters':{'TaskDefinitionArn':'t','NetworkConfiguration':"
                    + "{'awsvpcConfiguration':{'Subnets':[],'AssignPublicIp':''}}} | '' "
                    + "| ecsParameters.networkConfiguration.awsvpcConfiguration.assignPublicIp "
                    + "| satisfy enum value set: [ENABLED, DISABLED]",
            "'Id':'a','Arn':'b','EcsParameters':{'TaskDefinitionArn':'t','PlacementStrategy':[{'type':'pack'}]} "
                    + "| 'pack' | ecsParameters.placementStrategy.1.member.type "
                    + "| satisfy enum value set: [binpack, random, spread]",
            "'Id':'a','Arn':'b','BatchParameters':{'JobDefinition':'d'} | null | batchParameters.jobName "
                    + "| not be null",
            "'Id':'a','Arn':'b','KinesisParameters':{} | null | kinesisParameters.partitionKeyPath | not be null",
            "'Id':'a','Arn':'b','RetryPolicy':{'MaximumRetryAttempts':-1} | '-1' | retryPolicy.maximumRetryAttempts "
                    + "| have value greater than or equal to 0"
    })
    void aViolationNamesTheMemberItsValueAndTheRule(String target, String value, String member, String rule) {
        assertRefused(target, "1 validation error detected: Value " + value + " at 'targets.1.member." + member
                + FAILED + rule);
    }

    @Test
    void theViolationsOfAllTargetsAreAnsweredTogether() {
        assertRefused("'Id':'','Arn':'b'},{'Id':'c','Arn':''", "3 validation errors detected: "
                + "Value '' at 'targets.1.member.id" + FAILED
                + "satisfy regular expression pattern: [\\.\\-_A-Za-z0-9]+; "
                + "Value '' at 'targets.1.member.id" + FAILED + "have length greater than or equal to 1; "
                + "Value '' at 'targets.2.member.arn" + FAILED + "have length greater than or equal to 1");
    }

    @Test
    void anEmptyListOfTargetsIsRefused() {
        AwsRefusals.assertRefused("ValidationException", 400, "1 validation error detected: Value '[]' at 'targets"
                + FAILED + "have length greater than or equal to 1",
                () -> EventBridgeRequestShapes.requireTargets(List.of()));
    }

    @Test
    void theStatementsAndTheOperationOfATargetAreNotQuoted() {
        assertRefused("'Id':'a','Arn':'b','RedshiftDataParameters':{'Database':'d','Sqls':['']}",
                "1 validation error detected: Value at 'targets.1.member.redshiftDataParameters.sqls" + FAILED
                        + "satisfy constraint: [Member must have length less than or equal to 100000, "
                        + "Member must have length greater than or equal to 1]");
        assertRefused("'Id':'a','Arn':'b','AppSyncParameters':{'GraphQLOperation':''}",
                "1 validation error detected: Value at 'targets.1.member.appSyncParameters.graphQLOperation" + FAILED
                        + "have length greater than or equal to 1");
    }

    /** AWS holds the header's key to the model and not its value, and names a lower bound of 0. */
    @Test
    void theValueOfATargetsHeaderIsNotChecked() {
        String target = "'Id':'a','Arn':'b','HttpParameters':{'%s':{'%s':'%s'}}";
        String value = "v".repeat(513);
        String rule = "satisfy constraint: [Member must have length less than or equal to 512, Member must have "
                + "length greater than or equal to 0, Member must satisfy regular expression pattern: ";
        String http = "' at 'targets.1.member.httpParameters.";

        assertDoesNotThrow(() -> require(target.formatted("HeaderParameters", "X-Team", value)));
        assertDoesNotThrow(() -> require(target.formatted("HeaderParameters", "X-Team", "a\\u0007")));
        assertRefused(target.formatted("HeaderParameters", "X:Team", "a"), "1 validation error detected: "
                + "Value '{X:Team=a}" + http + "headerParameters' failed to satisfy constraint: Map keys must "
                + rule + "^[!#$%&'*+-.^_`|~0-9a-zA-Z]+$]");
        assertRefused(target.formatted("QueryStringParameters", "team", value), "1 validation error detected: "
                + "Value '{team=" + value + "}" + http + "queryStringParameters' failed to satisfy constraint: "
                + "Map value must " + rule + "[^\\x00-\\x09\\x0B\\x0C\\x0E-\\x1F\\x7F]+]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "'RoleArn':'arn:aws:iam::000000000000:role/r','Input':''",
            "'InputTransformer':{'InputPathsMap':{},'InputTemplate':'<a>'}",
            "'SqsParameters':{},'KinesisParameters':{'PartitionKeyPath':''}",
            "'EcsParameters':{'TaskDefinitionArn':'t','Tags':[{'Key':'k','Value':''}],'CapacityProviderStrategy':"
                    + "[{'capacityProvider':'FARGATE_SPOT','weight':0,'base':0}]}",
            "'EcsParameters':{'TaskDefinitionArn':'t','NetworkConfiguration':{'awsvpcConfiguration':{'Subnets':[]}}}",
            "'HttpParameters':{'PathParameterValues':['*'],'QueryStringParameters':{'a':'b\\nc'}}"
    })
    void aTargetWithinTheModelPasses(String members) {
        assertDoesNotThrow(() -> require("'Id':'a','Arn':'b'," + members));
    }

    private static void assertRefused(String target, String message) {
        AwsRefusals.assertRefused("ValidationException", 400, message, () -> require(target));
    }

    private static void require(String target) {
        EventBridgeRequestShapes.requireTargets(targets(target));
    }

    private static List<Target> targets(String members) {
        return List.of(JSON.readValue("[{" + members.replace('\'', '"') + "}]", Target[].class));
    }
}
