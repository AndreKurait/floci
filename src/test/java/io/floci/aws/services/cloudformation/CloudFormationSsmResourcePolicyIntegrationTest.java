package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.ParameterResourcePolicy;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack's policies of Systems Manager parameters and of the OpsItem group. */
@QuarkusTest
class CloudFormationSsmResourcePolicyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:ssm:us-east-1:000000000000:";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ssm-policy");

    @Inject
    SsmService ssm;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPolicyFollowsTheTemplateAndRollsBack(boolean parameter) {
        String arn = parameter ? parameter() : ARN + "opsitemgroup/default";
        Stack created = stack.create(policy(arn, "ssm:GetParameter", ""));
        ParameterResourcePolicy first = held(arn);
        assertEquals(first.policyId() + "|" + arn, output(created, "Ref"));
        assertEquals(first.policyId(), output(created, "Id"));
        assertEquals(first.policyHash(), output(created, "Hash"));
        assertAllows(arn, "ssm:GetParameter");

        stack.update(policy(arn, "ssm:GetParameters", failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, held(arn));

        Stack updated = stack.update(policy(arn, "ssm:GetParameters", ""), "UPDATE_COMPLETE");
        assertAllows(arn, "ssm:GetParameters");
        assertEquals(output(created, "Ref"), output(updated, "Ref"));
        assertEquals(held(arn).policyHash(), output(updated, "Hash"));

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(), ssm.getResourcePolicies(arn, REGION));
    }

    @Test
    void aPolicyFromOutsideTheStackIsNeitherReplacedNorDeleted() {
        String arn = parameter();
        String own = "{\"Version\": \"2012-10-17\", \"Statement\": []}";
        ParameterResourcePolicy first = ssm.putResourcePolicy(arn, own, null, null, REGION);
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), stack.name(),
                policy(arn, "ssm:GetParameter", ""), "ROLLBACK_COMPLETE");
        assertEquals(first, held(arn));
        CfnStackWaits.deleteStack(stack.name());
        ssm.deleteResourcePolicy(arn, first.policyId(), first.policyHash(), REGION);

        stack.create(policy(arn, "ssm:GetParameter", ""));
        ssm.deleteResourcePolicy(arn, held(arn).policyId(), held(arn).policyHash(), REGION);
        ParameterResourcePolicy later = ssm.putResourcePolicy(arn, own, null, null, REGION);
        CfnStackWaits.deleteStack(stack.name());
        assertEquals(later, held(arn));
    }

    private String parameter() {
        ssm.putParameter("/" + stack.name(), "v", "String", null, true, null, null, null, "Advanced", null, REGION);
        return ARN + "parameter/" + stack.name();
    }

    private ParameterResourcePolicy held(String arn) {
        return ssm.getResourcePolicies(arn, REGION).getFirst();
    }

    private void assertAllows(String arn, String action) {
        assertEquals(action, JacksonConfig.jsonMapper().readTree(held(arn).policy()).path("Statement").path(0)
                .path("Action").asString());
    }

    private static String policy(String arn, String action, String more) {
        return """
                {"Resources": {"Policy": {"Type": "AWS::SSM::ResourcePolicy", "Properties": {"ResourceArn": "%s",
                  "Policy": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "%s",
                    "Principal": {"AWS": "arn:aws:iam::111122223333:root"}, "Resource": "*"}]}}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Policy"}},
                  "Id": {"Value": {"Fn::GetAtt": ["Policy", "PolicyId"]}},
                  "Hash": {"Value": {"Fn::GetAtt": ["Policy", "PolicyHash"]}}}}""".formatted(arn, action, more);
    }
}
