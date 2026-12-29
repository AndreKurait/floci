package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Parameter;
import software.amazon.awssdk.services.cloudformation.model.StackInstance;
import software.amazon.awssdk.services.cloudformation.model.StackInstanceNotFoundException;
import software.amazon.awssdk.services.cloudformation.model.StackInstanceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperation;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationAction;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationStatus;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A stack set with instances in two Regions, of which one has a parameter value of its own, as AWS's public evaluation
 * suite deploys it.
 */
@QuarkusTest
class CloudFormationStackInstanceParameterOverridesIntegrationTest {

    private static final String ACCOUNT = "444444444406";
    private static final String FIRST = "us-east-1";
    private static final String SECOND = "us-west-2";
    private static final String TEMPLATE = """
            {"Parameters":{"Note":{"Type":"String","Default":"by-default"},
                           "Word":{"Type":"String","Default":"unsaid","NoEcho":true}},
             "Resources":{"Param":{"Type":"AWS::SSM::Parameter","Properties":{"Name":"%s","Type":"String",
              "Value":{"Fn::Sub":"${Note} ${Word}"}}}}}""";

    /** Closes a template after a nested stack without a template, which waits for the stack set. */
    private static final String FAILS_AFTER_THE_SET = """
            ,"Broken":{"Type":"AWS::CloudFormation::Stack","DependsOn":"Set","Properties":{}}}}""";

    private final String name = "overrides-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient cloudFormation;

    @BeforeEach
    void createStackSet() {
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), "444444444405", Region.of(FIRST));
        cloudFormation.createStackSet(request -> request.stackSetName(name).templateBody(TEMPLATE.formatted(name)));
        cloudFormation.createStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT).regions(FIRST));
    }

    @AfterEach
    void deleteStackSet() {
        cloudFormation.deleteStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT)
                .regions(FIRST, SECOND).retainStacks(false));
        cloudFormation.deleteStackSet(request -> request.stackSetName(name));
        cloudFormation.close();
    }

    @Test
    void anInstanceCreatedWithAnOverrideKeepsItThroughAnUpdateOfTheStackSet() {
        cloudFormation.createStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT).regions(SECOND)
                .parameterOverrides(parameter("Note", "own")));

        assertEquals("by-default unsaid", value(FIRST));
        assertEquals("own unsaid", value(SECOND));
        assertEquals(List.of(), instance(FIRST).parameterOverrides());
        assertEquals(List.of(parameter("Note", "own").toBuilder().usePreviousValue(false).build()),
                instance(SECOND).parameterOverrides());

        cloudFormation.updateStackSet(request -> request.stackSetName(name).usePreviousTemplate(true)
                .parameters(parameter("Note", "changed"), parameter("Word", "said")));

        assertEquals("changed said", value(FIRST));
        assertEquals("own said", value(SECOND));
    }

    @Test
    void anUpdateOfAnInstanceSetsAnOverrideAndAnEmptyListTakesItBack() {
        String stack = instance(FIRST).stackId();

        update(parameter("Note", "own"), parameter("Word", "hidden"));

        assertEquals("own hidden", value(FIRST));
        assertEquals(List.of("Note own", "Word ****"), instance(FIRST).parameterOverrides().stream()
                .map(parameter -> parameter.parameterKey() + " " + parameter.parameterValue()).toList());

        update(Parameter.builder().parameterKey("Word").usePreviousValue(true).build());
        assertEquals("by-default hidden", value(FIRST));

        update();

        assertEquals("by-default unsaid", value(FIRST));
        assertEquals(List.of(), instance(FIRST).parameterOverrides());
        assertEquals(stack, instance(FIRST).stackId());
        assertEquals(StackInstanceStatus.CURRENT, instance(FIRST).status());
    }

    @Test
    void anInstanceThatIsNotThereIsNotFound() {
        assertEquals("No Stack Instance found in region " + SECOND, assertThrows(StackInstanceNotFoundException.class,
                () -> cloudFormation.updateStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT)
                        .regions(SECOND).parameterOverrides(List.of()))).awsErrorDetails().errorMessage());
    }

    @Test
    void aStackGivesItsInstancesOverridesAndItsRollbackGivesThemBack() {
        String stack = name + "-stack";
        CfnStackWaits.createStack(cloudFormation, stack, stackSet(stack, "own", "", "made"), "CREATE_COMPLETE");
        assertEquals("own unsaid", value(FIRST, stack));
        assertEquals("by-default unsaid", value(SECOND, stack));

        CfnStackWaits.updateStack(cloudFormation, stack, stackSet(stack, "other", "second", "made"), "UPDATE_COMPLETE");
        assertEquals("other unsaid", value(FIRST, stack));
        assertEquals("second unsaid", value(SECOND, stack));

        for (String description : List.of("made", "changed too")) {
            String template = stackSet(stack, "", "third", description);
            CfnStackWaits.updateStack(cloudFormation, stack, template.substring(0, template.length() - 2)
                    + FAILS_AFTER_THE_SET, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals("other unsaid", value(FIRST, stack));
            assertEquals("second unsaid", value(SECOND, stack));
        }

        CfnStackWaits.updateStack(cloudFormation, stack, stackSet(stack, "", "second", "made"), "UPDATE_COMPLETE");
        assertEquals("by-default unsaid", value(FIRST, stack));
        assertEquals("second unsaid", value(SECOND, stack));
        CfnStackWaits.deleteStack(cloudFormation, stack);
    }

    /** A stack set of {@code set} with an instance in each Region, whose notes are its own where they are given. */
    private static String stackSet(String set, String first, String second, String description) {
        return """
                {"Resources":{"Set":{"Type":"AWS::CloudFormation::StackSet","Properties":{"StackSetName":"%s",
                 "PermissionModel":"SELF_MANAGED","Description":"%s","TemplateBody":%s,
                 "StackInstancesGroup":[%s,%s]}}}}""".formatted(set, description,
                JacksonConfig.jsonMapper().writeValueAsString(TEMPLATE.formatted(set)), group(FIRST, first),
                group(SECOND, second));
    }

    private static String group(String region, String note) {
        return """
                {"DeploymentTargets":{"Accounts":["%s"]},"Regions":["%s"]%s}""".formatted(ACCOUNT, region,
                note.isEmpty() ? "" : ",\"ParameterOverrides\":[{\"ParameterKey\":\"Note\",\"ParameterValue\":\""
                        + note + "\"}]");
    }

    private void update(Parameter... overrides) {
        String id = cloudFormation.updateStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT)
                .regions(FIRST).parameterOverrides(List.of(overrides))).operationId();
        StackSetOperation operation = cloudFormation.describeStackSetOperation(request -> request.stackSetName(name)
                .operationId(id)).stackSetOperation();
        assertEquals(StackSetOperationStatus.SUCCEEDED, operation.status());
        assertEquals(StackSetOperationAction.UPDATE, operation.action());
    }

    private static Parameter parameter(String key, String value) {
        return Parameter.builder().parameterKey(key).parameterValue(value).build();
    }

    private StackInstance instance(String region) {
        return cloudFormation.describeStackInstance(request -> request.stackSetName(name)
                .stackInstanceAccount(ACCOUNT).stackInstanceRegion(region)).stackInstance();
    }

    private String value(String region) {
        return value(region, name);
    }

    private static String value(String region, String parameter) {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.of(region))) {
            return ssm.getParameter(request -> request.name(parameter)).parameter().value();
        }
    }
}
