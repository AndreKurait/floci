package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.QueryDefinition;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Saved CloudWatch Logs Insights queries in a stack, read through the AWS SDK. */
@QuarkusTest
class CloudFormationLogsQueryDefinitionIntegrationTest {

    private final String stackName = "cfn-query-definition-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private CloudWatchLogsClient logs;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        logs.close();
        cfn.close();
    }

    @Test
    void aQueryIsSavedChangedAndRemovedWithTheStack() {
        String before = "\"QueryString\": \"fields {{field}}\", \"LogGroupNames\": [\"/one\", \"/two\"],"
                + "\"Parameters\": [{\"Name\": \"field\", \"DefaultValue\": \"@message\", \"Description\": \"what\"}]";
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template(before, ""), "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "Ref");
        assertEquals(id, CfnStackWaits.output(stack, "Id"));
        QueryDefinition made = saved().getFirst();
        assertEquals(id, made.queryDefinitionId());
        assertEquals("fields {{field}}", made.queryString());
        assertEquals("CWLI", made.queryLanguageAsString());
        assertEquals(List.of("/one", "/two"), made.logGroupNames());
        assertEquals("@message", made.parameters().getFirst().defaultValue());
        assertEquals("what", made.parameters().getFirst().description());

        String after = "\"QueryString\": \"SELECT 1\", \"QueryLanguage\": \"SQL\"";
        CfnStackWaits.updateStack(cfn, stackName, template(after, CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(made), saved().stream()
                .map(one -> one.toBuilder().lastModified(made.lastModified()).build()).toList());

        CfnStackWaits.updateStack(cfn, stackName, template(after, ""), "UPDATE_COMPLETE");
        QueryDefinition updated = saved().getFirst();
        assertEquals(id, updated.queryDefinitionId());
        assertEquals("SELECT 1", updated.queryString());
        assertEquals("SQL", updated.queryLanguageAsString());
        assertEquals(List.of(), updated.logGroupNames());
        assertEquals(List.of(), updated.parameters());

        CfnStackWaits.deleteStack(cfn, stackName);
        assertEquals(List.of(), saved());
    }

    @Test
    void theRequestIsCheckedAsOneMadeDirectly() {
        CfnStackWaits.createStack(cfn, stackName, template("\"QueryString\": \"\"", ""), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString("'queryString'"));
        assertEquals(List.of(), saved());
        CfnStackWaits.deleteStack(cfn, stackName);
    }

    private List<QueryDefinition> saved() {
        return logs.describeQueryDefinitions(request -> request.queryDefinitionNamePrefix(stackName))
                .queryDefinitions();
    }

    private String template(String properties, String more) {
        return """
                {"Resources": {"It": {"Type": "AWS::Logs::QueryDefinition",
                    "Properties": {"Name": {"Ref": "AWS::StackName"}, %s}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "It"}},
                    "Id": {"Value": {"Fn::GetAtt": ["It", "QueryDefinitionId"]}}}}""".formatted(properties, more);
    }
}
