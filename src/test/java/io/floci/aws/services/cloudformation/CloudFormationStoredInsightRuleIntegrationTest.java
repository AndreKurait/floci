package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.InsightRule;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tests' configuration names the schema {@code ExampleServiceRule}, which Floci stores without evaluating it. */
@QuarkusTest
class CloudFormationStoredInsightRuleIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-stored-rule");

    @Test
    void aStackKeepsARuleOfASchemaTheConfigurationNames() {
        stack.create("""
                {"Resources": {"SlowClients": {"Type": "AWS::CloudWatch::InsightRule", "Properties": {
                  "RuleName": "%s", "RuleState": "ENABLED",
                  "RuleBody": "{\\"Schema\\": {\\"Name\\": \\"ExampleServiceRule\\", \\"Version\\": 1}, \\"AggregateOn\\": \\"Sum\\"}"}}}}
                """.formatted(stack.name()));

        List<InsightRule> rules = stack.client(CloudWatchClient.builder()).describeInsightRules(request -> request.maxResults(500))
                .insightRules().stream().filter(rule -> rule.name().equals(stack.name())).toList();

        assertEquals(List.of("ExampleServiceRule/1"), rules.stream().map(InsightRule::schema).toList());
        assertEquals("ENABLED", rules.getFirst().state());
    }
}
