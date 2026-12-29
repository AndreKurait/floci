package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Parameter;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A parameter with {@code NoEcho} reaches the resources, and no description of the stack or stack set tells it. */
@QuarkusTest
class CloudFormationNoEchoParameterIntegrationTest {

    private static final String ACCOUNT = "444444444404";
    private static final String REGION = "us-east-1";
    private static final String TEMPLATE = """
            {"Parameters":{"Secret":{"Type":"String","NoEcho":true},"Name":{"Type":"String"},
              "Text":{"Type":"String","Default":"first"},"Defaulted":{"Type":"String","NoEcho":true,"Default":"d"}},
             "Resources":{"Param":{"Type":"AWS::SSM::Parameter","Properties":{"Name":{"Ref":"Name"},"Type":"String",
              "Value":{"Ref":"Secret"},"Description":{"Ref":"Text"}}}}}""";

    private final String name = "no-echo-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient cloudFormation;
    private SsmClient ssm;

    @BeforeEach
    void createClients() {
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(REGION));
        ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.of(REGION));
    }

    @AfterEach
    void closeClients() {
        cloudFormation.close();
        ssm.close();
    }

    @Test
    void aStackKeepsTheValueAndTellsItMasked() {
        cloudFormation.createStack(request -> request.stackName(name).templateBody(TEMPLATE)
                .parameters(parameter("Secret", "hunter2"), parameter("Name", name)));
        Stack created = CfnStackWaits.awaitStatus(cloudFormation, name, "CREATE_COMPLETE");

        assertEquals(Map.of("Secret", "****", "Name", name, "Text", "first", "Defaulted", "****"),
                values(created.parameters()));
        assertEquals("hunter2", ssm.getParameter(request -> request.name(name)).parameter().value());

        cloudFormation.updateStack(request -> request.stackName(name).usePreviousTemplate(true)
                .parameters(kept("Secret"), kept("Name"), parameter("Text", "second")));
        Stack updated = CfnStackWaits.awaitStatus(cloudFormation, name, "UPDATE_COMPLETE");

        assertEquals("****", values(updated.parameters()).get("Secret"));
        assertEquals("second", values(updated.parameters()).get("Text"));
        assertEquals("hunter2", ssm.getParameter(request -> request.name(name)).parameter().value());
        CfnStackWaits.deleteStack(cloudFormation, name);
    }

    @Test
    void aStackSetKeepsTheValueAndTellsItMasked() {
        cloudFormation.createStackSet(request -> request.stackSetName(name).templateBody(TEMPLATE)
                .parameters(parameter("Secret", "hunter2"), parameter("Name", name)));
        cloudFormation.updateStackSet(request -> request.stackSetName(name).usePreviousTemplate(true)
                .parameters(kept("Secret"), kept("Name"), parameter("Text", "second")));

        Map<String, String> told = values(cloudFormation.describeStackSet(request -> request.stackSetName(name))
                .stackSet().parameters());

        assertEquals("****", told.get("Secret"));
        assertEquals("second", told.get("Text"));
        cloudFormation.createStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT).regions(REGION));
        assertEquals("hunter2", ssm.getParameter(request -> request.name(name)).parameter().value());
        cloudFormation.deleteStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT).regions(REGION)
                .retainStacks(false));
        cloudFormation.deleteStackSet(request -> request.stackSetName(name));
    }

    private static Parameter parameter(String key, String value) {
        return Parameter.builder().parameterKey(key).parameterValue(value).build();
    }

    private static Parameter kept(String key) {
        return Parameter.builder().parameterKey(key).usePreviousValue(true).build();
    }

    private static Map<String, String> values(List<Parameter> parameters) {
        return parameters.stream().collect(Collectors.toMap(Parameter::parameterKey, Parameter::parameterValue));
    }
}
