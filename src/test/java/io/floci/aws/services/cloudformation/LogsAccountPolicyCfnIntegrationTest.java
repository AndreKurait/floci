package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.AccountPolicy;
import software.amazon.awssdk.services.cloudwatchlogs.model.PolicyType;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack's {@code AWS::Logs::AccountPolicy} through CloudWatch Logs' own operations. */
@QuarkusTest
class LogsAccountPolicyCfnIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-logs-account-policy");

    @Test
    void thePolicyIsMadeChangedReplacedPutBackAndRemovedWithTheStack() {
        assertHeld(stack.create(template("old", "RequestId", "")), "old", "RequestId");

        assertHeld(stack.update(template("old", "SessionId", ""), "UPDATE_COMPLETE"), "old", "SessionId");

        String failing = CfnStackWaits.failingResourceAfter("Policy");
        assertHeld(stack.update(template("old", "RequestId", failing), "UPDATE_ROLLBACK_COMPLETE"), "old", "SessionId");
        assertHeld(stack.update(template("new", "RequestId", failing), "UPDATE_ROLLBACK_COMPLETE"), "old", "SessionId");

        assertHeld(stack.update(template("new", "SessionId", ""), "UPDATE_COMPLETE"), "new", "SessionId");

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(), policies());
    }

    /** The stack's outputs and the account name one policy, on {@code field}. */
    private void assertHeld(Stack held, String name, String field) {
        assertEquals(ACCOUNT + "|FIELD_INDEX_POLICY|" + stack.name() + "-" + name, output(held, "PolicyRef"));
        assertEquals(ACCOUNT, output(held, "AccountId"));
        List<AccountPolicy> policies = policies();
        assertEquals(List.of(stack.name() + "-" + name), policies.stream().map(AccountPolicy::policyName).toList());
        AccountPolicy policy = policies.getFirst();
        assertEquals("{\"Fields\":[\"" + field + "\"]}", policy.policyDocument());
        assertEquals("LogGroupNamePrefix = \"" + stack.name() + "\"", policy.selectionCriteria());
        assertEquals("ALL", policy.scopeAsString());
    }

    private List<AccountPolicy> policies() {
        return stack.client(CloudWatchLogsClient.builder())
                .describeAccountPolicies(request -> request.policyType(PolicyType.FIELD_INDEX_POLICY))
                .accountPolicies().stream().filter(policy -> policy.policyName().startsWith(stack.name())).toList();
    }

    private String template(String name, String field, String more) {
        return """
                {
                  "Resources":{
                    "Policy":{"Type":"AWS::Logs::AccountPolicy","Properties":{
                      "PolicyName":"%1$s-%2$s","PolicyType":"FIELD_INDEX_POLICY","Scope":"ALL",
                      "PolicyDocument":"{\\"Fields\\":[\\"%3$s\\"]}",
                      "SelectionCriteria":"LogGroupNamePrefix = \\"%1$s\\""}}%4$s
                  },
                  "Outputs":{
                    "PolicyRef":{"Value":{"Ref":"Policy"}},
                    "AccountId":{"Value":{"Fn::GetAtt":["Policy","AccountId"]}}
                  }
                }
                """.formatted(stack.name(), name, field, more);
    }
}
