package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** In a stack {@code ${ Name }} is {@code ${Name}}: in values, in the resources' order and in an update's changes. */
@QuarkusTest
class CloudFormationSubSpacesIntegrationTest {

    private static final String TEMPLATE = """
            {"Parameters": {"Stage": {"Type": "String", "Default": "%s"}},
             "Resources": {
               "Address": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String",
                 "Value": {"Fn::Sub": "${ Stage }/${ Topic.TopicName }/${ AWS::Region }"}}},
               "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "sub-spaces"}}},
             "Outputs": {"Address": {"Value": {"Fn::GetAtt": ["Address", "Value"]}}}}
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sub-spaces");

    @Test
    void spacesAroundTheNameOfAVariableChangeNothing() {
        Stack created = stack.create(TEMPLATE.formatted("beta"));
        assertEquals("beta/sub-spaces/us-east-1", output(created, "Address"));

        Stack updated = stack.update(TEMPLATE.formatted("gamma"), "UPDATE_COMPLETE");
        assertEquals("gamma/sub-spaces/us-east-1", output(updated, "Address"));
    }
}
