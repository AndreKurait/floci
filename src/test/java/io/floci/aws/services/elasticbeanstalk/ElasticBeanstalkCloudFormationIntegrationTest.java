package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplication;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplicationVersion;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ConfigurationOptionSetting;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** The {@code AWS::ElasticBeanstalk} types. */
@QuarkusTest
class ElasticBeanstalkCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    ElasticBeanstalkService beanstalk;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-eb");

    @Test
    void anApplicationAndItsEnvironmentChangeInPlaceAndRollBack() {
        Stack created = stack.create(template("one", """
                {"Namespace": "test", "OptionName": "GONE", "Value": "kept"},""", ""));
        for (String name : List.of("App", "Version", "Template")) {
            assertThat(output(created, name), startsWith(stack.name() + "-" + name + "-"));
        }
        assertEquals(output(created, "Version"), output(created, "VersionId"));
        assertEquals(output(created, "Template"), output(created, "TemplateName"));
        assertEquals(environment(created).getEndpointUrl(), output(created, "Url"));
        List<Object> one = List.of("one", 3, "one", "one", Map.of("SIZE", "one"), "one",
                Map.of("SIZE", "one", "MODE", "one", "GONE", "kept"), "role-one", Map.of("stage", "one"));
        assertEquals(one, state(created));

        stack.update(template("two", "", CfnStackWaits.failingResourceAfter("Env")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(one, state(created));

        Stack updated = stack.update(template("two", "", ""), "UPDATE_COMPLETE");
        for (String name : List.of("App", "Version", "Template", "Env")) {
            assertEquals(output(created, name), output(updated, name));
        }
        // AWS: "If you remove any options during a stack update, the removed options retain their current values."
        assertEquals(List.of("two", 7, "two", "two", Map.of("SIZE", "two"), "two",
                Map.of("SIZE", "one", "MODE", "two", "GONE", "kept"), "role-two", Map.of("stage", "two")),
                state(created));

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(), List.copyOf(beanstalk.describeApplications(REGION, List.of(output(created, "App")))));
        assertEquals(List.of(), environments(output(created, "Env"), false));
        assertEquals("Terminated", environments(output(created, "Env"), true).getFirst().getStatus());
    }

    /** The environment takes the other version first: one that an environment runs is not deleted. */
    @Test
    void aVersionMadeAnewLeavesNoneBehind() {
        Stack created = stack.create(template("one", "", ""));
        String app = output(created, "App");
        String first = output(created, "Version");
        assertEquals(List.of(first), versions(app));

        stack.update(template("one", "", CfnStackWaits.failingResourceAfter("Env")).replace("app.zip", "new.zip"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(first), versions(app));
        assertEquals(first, environment(created).getVersionLabel());

        Stack updated = stack.update(template("one", "", "").replace("app.zip", "new.zip"), "UPDATE_COMPLETE");
        assertNotEquals(first, output(updated, "Version"));
        assertEquals(List.of(output(updated, "Version")), versions(app));
        assertEquals(output(updated, "Version"), environment(updated).getVersionLabel());
    }

    @Test
    void anotherTemplateReplacesTheOptionsAndADroppedRoleIsTakenOff() {
        String app = stack.name();
        beanstalk.createApplication(REGION, app, null, Map.of());
        try {
            stack.create(environment(app, "small", ", \"OperationsRole\": \"role\"", ""));
            BeanstalkEnvironment small = environments(app, false).getFirst();
            assertEquals(Map.of("SIZE", "small"), options(small.getOptionSettings()));
            List<String> first = List.of(small.getOperationsRole(), small.getTemplateName(),
                    small.getSolutionStackName());

            String fails = CfnStackWaits.failingResourceAfter("Env");
            stack.update(environment(app, "large", "", fails), "UPDATE_ROLLBACK_COMPLETE");
            BeanstalkEnvironment restored = environments(app, false).getFirst();
            assertEquals(Map.of("SIZE", "small"), options(restored.getOptionSettings()));
            assertEquals(first, List.of(restored.getOperationsRole(), restored.getTemplateName(),
                    restored.getSolutionStackName()));

            stack.update(environment(app, "large", "", ""), "UPDATE_COMPLETE");
            BeanstalkEnvironment large = environments(app, false).getFirst();
            assertEquals(small.getEnvironmentId(), large.getEnvironmentId());
            assertEquals(Map.of("SIZE", "large"), options(large.getOptionSettings()));
            assertEquals("running large", large.getSolutionStackName());
            assertEquals(null, large.getOperationsRole());

            // A replaced environment is terminated only once its replacement is there.
            stack.update(environment(app, "large", ", \"CNAMEPrefix\": \"moved\"", "").replace(
                    "\"EnvironmentName\": \"" + app + "\",", ""), "UPDATE_COMPLETE");
            assertEquals(List.of(), environments(app, false));
        } finally {
            CfnStackWaits.deleteStack(stack.name());
            beanstalk.deleteApplication(REGION, app, true);
        }
    }

    @Test
    void aTakenNameAndAMissingVersionFailTheStack() {
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        String app = stack.name();
        beanstalk.createApplication(REGION, app, "mine", Map.of());
        beanstalk.createEnvironment(REGION, app, app, null, null,
                new EnvironmentRequest("mine", null, null, null, null, null, List.of(), List.of()), Map.of());
        try {
            String taken = """
                    {"Resources": {"App": {"Type": "AWS::ElasticBeanstalk::Application", "Properties": {
                      "ApplicationName": "%s"}}}}""".formatted(app);
            assertFails(stacks, taken, "already exists");
            assertFails(stacks, environment(app, "small", "", ""), "already exists");
            String missing = """
                    {"Resources": {"Env": {"Type": "AWS::ElasticBeanstalk::Environment", "Properties": {
                      "ApplicationName": "%s", "VersionLabel": "none"}}}}""".formatted(app);
            assertFails(stacks, missing, "No Application Version named none found");
            assertEquals(List.of("mine"), environments(app, false).stream()
                    .map(BeanstalkEnvironment::getDescription).toList());
            assertNotEquals(List.of(), List.copyOf(beanstalk.describeApplications(REGION, List.of(app))));
        } finally {
            beanstalk.deleteApplication(REGION, app, true);
        }
    }

    private void assertFails(CloudFormationClient stacks, String template, String reason) {
        String name = stack.name() + "-fails";
        CfnStackWaits.createStack(stacks, name, template, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(name), containsString(reason));
        CfnStackWaits.deleteStack(stacks, name);
    }

    private static String environment(String app, String size, String properties, String more) {
        return """
                {"Resources": {
                  "Small": {"Type": "AWS::ElasticBeanstalk::ConfigurationTemplate", "Properties": {
                    "ApplicationName": "%1$s", "SolutionStackName": "running small",
                    "OptionSettings": [{"Namespace": "test", "OptionName": "SIZE", "Value": "small"}]}},
                  "Large": {"Type": "AWS::ElasticBeanstalk::ConfigurationTemplate", "Properties": {
                    "ApplicationName": "%1$s", "SolutionStackName": "running large",
                    "OptionSettings": [{"Namespace": "test", "OptionName": "SIZE", "Value": "large"}]}},
                  "Env": {"Type": "AWS::ElasticBeanstalk::Environment", "Properties": {
                    "ApplicationName": "%1$s", "EnvironmentName": "%1$s",
                    "TemplateName": {"Ref": "%2$s"}%3$s}}%4$s}}"""
                .formatted(app, "small".equals(size) ? "Small" : "Large", properties, more);
    }

    private static String template(String stage, String option, String more) {
        return """
                {"Resources": {
                  "App": {"Type": "AWS::ElasticBeanstalk::Application", "Properties": {"Description": "%1$s",
                    "ResourceLifecycleConfig": {"ServiceRole": "arn:aws:iam::000000000000:role/eb",
                     "VersionLifecycleConfig": {
                      "MaxCountRule": {"Enabled": true, "MaxCount": %2$d}}}}},
                  "Version": {"Type": "AWS::ElasticBeanstalk::ApplicationVersion", "Properties": {
                    "ApplicationName": {"Ref": "App"}, "Description": "%1$s",
                    "SourceBundle": {"S3Bucket": "bucket", "S3Key": "app.zip"}}},
                  "Template": {"Type": "AWS::ElasticBeanstalk::ConfigurationTemplate", "Properties": {
                    "ApplicationName": {"Ref": "App"}, "Description": "%1$s", "SolutionStackName": "running small",
                    "OptionSettings": [{"Namespace": "test", "OptionName": "SIZE", "Value": "%1$s"}]}},
                  "Env": {"Type": "AWS::ElasticBeanstalk::Environment", "Properties": {
                    "ApplicationName": {"Ref": "App"}, "Description": "%1$s", "VersionLabel": {"Ref": "Version"},
                    "TemplateName": {"Ref": "Template"}, "OperationsRole": "role-%1$s",
                    "OptionSettings": [%3$s{"Namespace": "test", "OptionName": "MODE", "Value": "%1$s"}],
                    "Tags": [{"Key": "stage", "Value": "%1$s"}]}}%4$s},
                 "Outputs": {
                  "App": {"Value": {"Ref": "App"}}, "Version": {"Value": {"Ref": "Version"}},
                  "VersionId": {"Value": {"Fn::GetAtt": ["Version", "Id"]}},
                  "Template": {"Value": {"Ref": "Template"}},
                  "TemplateName": {"Value": {"Fn::GetAtt": ["Template", "TemplateName"]}},
                  "Env": {"Value": {"Ref": "Env"}}, "Url": {"Value": {"Fn::GetAtt": ["Env", "EndpointURL"]}}}}"""
                .formatted(stage, "one".equals(stage) ? 3 : 7, option, more);
    }

    /** What each resource of the stack has that its template sets. */
    private List<Object> state(Stack created) {
        String app = output(created, "App");
        BeanstalkApplication application = beanstalk.describeApplications(REGION, List.of(app)).iterator().next();
        BeanstalkApplicationVersion version = beanstalk.describeApplicationVersions(REGION, app,
                List.of(output(created, "Version"))).iterator().next();
        ConfigurationSettings template = beanstalk.describeConfigurationSettings(REGION, app, null,
                output(created, "Template"));
        BeanstalkEnvironment environment = environment(created);
        assertEquals(List.of(version.getVersionLabel(), template.templateName()),
                List.of(environment.getVersionLabel(), environment.getTemplateName()));
        return new ArrayList<>(Arrays.asList(application.getDescription(),
                application.getResourceLifecycle().maxCount().limit(), version.getDescription(),
                template.description(), options(template.optionSettings()), environment.getDescription(),
                options(environment.getOptionSettings()), environment.getOperationsRole(),
                StackTags.others(environment.getTags())));
    }

    private BeanstalkEnvironment environment(Stack created) {
        return environments(output(created, "Env"), false).getFirst();
    }

    private List<BeanstalkEnvironment> environments(String name, boolean terminated) {
        return List.copyOf(beanstalk.describeEnvironments(REGION, null, List.of(name), null, null, terminated));
    }

    private List<String> versions(String app) {
        return beanstalk.describeApplicationVersions(REGION, app, List.of()).stream()
                .map(BeanstalkApplicationVersion::getVersionLabel).toList();
    }

    private static Map<String, String> options(List<ConfigurationOptionSetting> settings) {
        Map<String, String> options = new TreeMap<>();
        settings.forEach(setting -> options.put(setting.getOptionName(), setting.getValue()));
        return options;
    }
}
