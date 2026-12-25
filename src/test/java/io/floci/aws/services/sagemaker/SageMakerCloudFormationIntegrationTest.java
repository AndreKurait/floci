package io.floci.aws.services.sagemaker;

import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.DescribeEndpointConfigResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeEndpointResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeModelResponse;
import software.amazon.awssdk.services.sagemaker.model.SageMakerException;
import software.amazon.awssdk.services.sagemaker.model.Tag;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** {@code AWS::SageMaker::Model}, {@code EndpointConfig} and {@code Endpoint}, with a stand-in for the containers. */
@QuarkusTest
class SageMakerCloudFormationIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/sagemaker";

    @InjectMock
    SageMakerEndpointManager containers;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sagemaker");

    @BeforeEach
    void startEveryEndpointButThoseOfABrokenConfiguration() {
        doAnswer(start -> {
            EndpointResource endpoint = start.getArgument(0);
            boolean broken = endpoint.endpointConfigName.endsWith("broken");
            endpoint.endpointStatus = broken ? "Failed" : "InService";
            endpoint.failureReason = broken ? "no such image" : null;
            start.<SageMakerService>getArgument(1).finalizeEndpointStart(endpoint);
            return null;
        }).when(containers).startEndpointAsync(any(), any());
    }

    @Test
    void anEndpointTakesItsNextConfigurationAndRollsBack() {
        Stack created = stack.create(template("one", ""));
        String name = stack.name();
        assertEquals("arn:aws:sagemaker:us-east-1:000000000000:endpoint/" + name, output(created, "Endpoint"));
        assertEquals(output(created, "Endpoint"), output(created, "EndpointArn"));
        assertEquals(output(created, "Model"), output(created, "ModelArn"));
        assertEquals(output(created, "Config"), output(created, "ConfigArn"));
        DescribeModelResponse model =
                client().describeModel(request -> request.modelName(output(created, "ModelName")));
        assertEquals(output(created, "Model"), model.modelArn());
        assertEquals(ROLE, model.executionRoleArn());
        assertEquals(true, model.enableNetworkIsolation());
        assertEquals("Direct", model.inferenceExecutionConfig().modeAsString());
        DescribeEndpointConfigResponse config = config(name + "-one");
        assertEquals(output(created, "Config"), config.endpointConfigArn());
        assertEquals("key-1", config.kmsKeyId());
        assertEquals("s3://captured", config.dataCaptureConfig().destinationS3Uri());
        assertEquals(output(created, "ModelName"), config.productionVariants().getFirst().modelName());
        assertRuns(name, "one");

        stack.update(template("two", CfnStackWaits.failingResourceAfter("Endpoint")), "UPDATE_ROLLBACK_COMPLETE");
        assertRuns(name, "one");
        assertThrows(SageMakerException.class, () -> config(name + "-two"));

        Stack updated = stack.update(template("two", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Model"), output(updated, "Model"));
        assertEquals(output(created, "Endpoint"), output(updated, "Endpoint"));
        assertRuns(name, "two");
        assertThrows(SageMakerException.class, () -> config(name + "-one"));

        stack.update(template("broken", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(name), containsString("did not start: no such image"));
        assertRuns(name, "two");

        CfnStackWaits.deleteStack(name);
        assertThrows(SageMakerException.class, () -> endpoint(name));
        assertThrows(SageMakerException.class, () -> config(name + "-two"));
        assertThrows(SageMakerException.class,
                () -> client().describeModel(request -> request.modelName(output(created, "ModelName"))));
    }

    private void assertRuns(String name, String step) {
        DescribeEndpointResponse endpoint = endpoint(name);
        assertEquals("InService", endpoint.endpointStatusAsString());
        assertEquals(name + "-" + step, endpoint.endpointConfigName());
        assertEquals(List.of(Tag.builder().key("Step").value(step).build()),
                StackTags.others(client().listTags(request -> request.resourceArn(endpoint.endpointArn())).tags(),
                        Tag::key));
    }

    private DescribeEndpointResponse endpoint(String name) {
        return client().describeEndpoint(request -> request.endpointName(name));
    }

    private DescribeEndpointConfigResponse config(String name) {
        return client().describeEndpointConfig(request -> request.endpointConfigName(name));
    }

    private SageMakerClient client() {
        return stack.client(SageMakerClient.builder());
    }

    private String template(String step, String more) {
        return """
                {"Resources": {
                  "Model": {"Type": "AWS::SageMaker::Model", "Properties": {"ExecutionRoleArn": "%1$s",
                    "PrimaryContainer": {"Image": "example/model:1"}, "EnableNetworkIsolation": true,
                    "InferenceExecutionConfig": {"Mode": "Direct"}, "Tags": [{"Key": "Step", "Value": "%3$s"}]}},
                  "Config": {"Type": "AWS::SageMaker::EndpointConfig", "Properties": {
                    "EndpointConfigName": "%2$s-%3$s", "KmsKeyId": "key-1",
                    "DataCaptureConfig": {"DestinationS3Uri": "s3://captured", "InitialSamplingPercentage": 10,
                      "CaptureOptions": [{"CaptureMode": "Input"}]},
                    "ProductionVariants": [{"VariantName": "All", "InitialInstanceCount": 1,
                      "InstanceType": "ml.t2.medium", "ModelName": {"Fn::GetAtt": ["Model", "ModelName"]}}]}},
                  "Endpoint": {"Type": "AWS::SageMaker::Endpoint", "Properties": {"EndpointName": "%2$s",
                    "EndpointConfigName": {"Fn::GetAtt": ["Config", "EndpointConfigName"]},
                    "Tags": [{"Key": "Step", "Value": "%3$s"}]}}%4$s},
                 "Outputs": {"Model": {"Value": {"Ref": "Model"}}, "Config": {"Value": {"Ref": "Config"}},
                  "Endpoint": {"Value": {"Ref": "Endpoint"}},
                  "ModelArn": {"Value": {"Fn::GetAtt": ["Model", "ModelArn"]}},
                  "ModelName": {"Value": {"Fn::GetAtt": ["Model", "ModelName"]}},
                  "ConfigArn": {"Value": {"Fn::GetAtt": ["Config", "EndpointConfigArn"]}},
                  "EndpointArn": {"Value": {"Fn::GetAtt": ["Endpoint", "EndpointArn"]}}}}"""
                .formatted(ROLE, stack.name(), step, more);
    }
}
