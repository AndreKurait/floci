package io.floci.aws.services.sagemaker;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.DescribeNotebookInstanceResponse;
import software.amazon.awssdk.services.sagemaker.model.SageMakerException;
import software.amazon.awssdk.services.sagemaker.model.Tag;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SageMaker's notebook instances, lifecycle configurations, code repositories and model package groups in a stack. */
@QuarkusTest
class SageMakerNotebookCloudFormationIntegrationTest {

    private static final String ARN = "arn:aws:sagemaker:us-east-1:000000000000:";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-notebooks");

    @Test
    void aNotebookChangesWhereItIsRollsBackAndGoesWithItsStack() {
        Stack created = stack.create(template("ml.t3.medium", "one", ""));
        String name = output(created, "Name");
        assertEquals(ARN + "notebook-instance/" + name, output(created, "Notebook"));
        assertEquals(output(created, "Notebook"), output(created, "Arn"));
        assertTrue(name.startsWith(stack.name() + "-Notebook-"), name);
        DescribeNotebookInstanceResponse made = notebook(name);
        assertEquals("InService", made.notebookInstanceStatusAsString());
        assertEquals(stack.name() + "-code", made.defaultCodeRepository());
        assertEquals(stack.name() + "-hooks", made.notebookInstanceLifecycleConfigName());
        assertHas(created, "ml.t3.medium", "one");

        stack.update(template("ml.t3.large", "two", CfnStackWaits.failingResourceAfter("Notebook")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHas(created, "ml.t3.medium", "one");

        Stack updated = stack.update(template("ml.t3.large", "two", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Notebook"), output(updated, "Notebook"));
        assertHas(updated, "ml.t3.large", "two");

        // One that its user stopped is changed and stays stopped.
        client().stopNotebookInstance(r -> r.notebookInstanceName(name));
        stack.update(template("ml.t3.xlarge", "two", ""), "UPDATE_COMPLETE");
        assertEquals("ml.t3.xlarge", notebook(name).instanceTypeAsString());
        assertEquals("Stopped", notebook(name).notebookInstanceStatusAsString());

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(SageMakerException.class, () -> notebook(name));
        assertThrows(SageMakerException.class, () -> client().describeCodeRepository(r -> r
                .codeRepositoryName(stack.name() + "-code")));
        assertThrows(SageMakerException.class, () -> script(stack.name() + "-hooks"));
        assertThrows(SageMakerException.class, () -> client().describeModelPackageGroup(r -> r
                .modelPackageGroupName(stack.name() + "-models")));
    }

    private void assertHas(Stack current, String instanceType, String version) {
        DescribeNotebookInstanceResponse notebook = notebook(output(current, "Name"));
        assertEquals(instanceType, notebook.instanceTypeAsString());
        assertEquals("InService", notebook.notebookInstanceStatusAsString());
        assertEquals(version, script(stack.name() + "-hooks"));
        assertTrue(client().getModelPackageGroupPolicy(r -> r.modelPackageGroupName(stack.name() + "-models"))
                .resourcePolicy().contains("\"Sid\":\"" + version + "\""));
        for (String output : List.of("Notebook", "Hooks", "Code", "Models")) {
            assertEquals(List.of(Tag.builder().key("version").value(version).build()), client().listTags(r -> r
                    .resourceArn(output(current, output))).tags().stream()
                    .filter(tag -> !tag.key().startsWith("aws:")).toList(), output);
        }
    }

    private DescribeNotebookInstanceResponse notebook(String name) {
        return client().describeNotebookInstance(r -> r.notebookInstanceName(name));
    }

    private String script(String config) {
        return client().describeNotebookInstanceLifecycleConfig(r -> r.notebookInstanceLifecycleConfigName(config))
                .onStart().getFirst().content();
    }

    private SageMakerClient client() {
        return stack.client(SageMakerClient.builder());
    }

    /** A script is any text here, so the version stands for one. */
    private String template(String instanceType, String version, String more) {
        String tags = """
                "Tags": [{"Key": "version", "Value": "%s"}]""".formatted(version);
        return """
                {"Resources": {
                  "Hooks": {"Type": "AWS::SageMaker::NotebookInstanceLifecycleConfig", "Properties": {
                    "NotebookInstanceLifecycleConfigName": "%1$s-hooks", "OnStart": [{"Content": "%3$s"}], %4$s}},
                  "Code": {"Type": "AWS::SageMaker::CodeRepository", "Properties": {
                    "CodeRepositoryName": "%1$s-code",
                    "GitConfig": {"RepositoryUrl": "https://github.com/example/code.git"}, %4$s}},
                  "Models": {"Type": "AWS::SageMaker::ModelPackageGroup", "Properties": {
                    "ModelPackageGroupName": "%1$s-models", "ModelPackageGroupPolicy": {"Version": "2012-10-17",
                      "Statement": [{"Sid": "%3$s", "Effect": "Allow", "Principal": {"AWS": "123456789012"},
                        "Action": "sagemaker:DescribeModelPackageGroup", "Resource": "*"}]}, %4$s}},
                  "Notebook": {"Type": "AWS::SageMaker::NotebookInstance", "Properties": {
                    "InstanceType": "%2$s", "RoleArn": "arn:aws:iam::000000000000:role/notebooks",
                    "LifecycleConfigName": {"Fn::GetAtt": ["Hooks", "NotebookInstanceLifecycleConfigName"]},
                    "DefaultCodeRepository": {"Fn::GetAtt": ["Code", "CodeRepositoryName"]}, %4$s}}%5$s},
                 "Outputs": {
                  "Notebook": {"Value": {"Ref": "Notebook"}},
                  "Arn": {"Value": {"Fn::GetAtt": ["Notebook", "NotebookInstanceArn"]}},
                  "Name": {"Value": {"Fn::GetAtt": ["Notebook", "NotebookInstanceName"]}},
                  "Hooks": {"Value": {"Ref": "Hooks"}},
                  "Code": {"Value": {"Ref": "Code"}},
                  "Models": {"Value": {"Ref": "Models"}}}}"""
                .formatted(stack.name(), instanceType, version, tags, more);
    }
}
