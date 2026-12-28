package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;

/** A stack whose template reads parameters that a test moves, and what it kept of the values they had. */
abstract class CloudFormationMovedParameterFixture {

    static final String REGION = "us-east-1";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-moved-parameter");

    @Inject
    CloudFormationService cloudFormationService;

    private final Map<String, String> parameters = new HashMap<>();

    String stored(String parameter) {
        return ssm().getParameter(request -> request.name(parameter)).parameter().value();
    }

    Map<String, String> keptValues() {
        return cloudFormationService.describeStacks(stack.name(), REGION).getFirst().ssmReferenceValuesSnapshot();
    }

    void put(String parameter, String value) {
        parameters.put(parameter, value);
        ssm().putParameter(request -> request.name(name(parameter)).value(value).type(ParameterType.STRING)
                .overwrite(true));
    }

    @AfterEach
    void deleteParameters() {
        parameters.keySet().forEach(parameter -> ssm().deleteParameter(request -> request.name(name(parameter))));
    }

    String reference(String parameter) {
        return "{{resolve:ssm:" + name(parameter) + "}}";
    }

    private String name(String parameter) {
        return "/" + stack.name() + "/" + parameter;
    }

    /** The {@code values} as {@link #keptValues} has them. */
    Map<String, String> byReference(Map<String, String> values) {
        return values.entrySet().stream()
                .collect(Collectors.toMap(value -> reference(value.getKey()), Map.Entry::getValue));
    }

    String physicalId(String logicalId) {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
    }

    String displayName(Stack created) {
        return stack.client(SnsClient.builder()).getTopicAttributes(request -> request
                .topicArn(output(created, "Topic"))).attributes().get("DisplayName");
    }

    private SsmClient ssm() {
        return stack.client(SsmClient.builder());
    }
}
