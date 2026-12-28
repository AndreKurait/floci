package io.floci.aws.services.elasticbeanstalk;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Configuration templates and what an application, a version and an environment have besides their names. */
@QuarkusTest
class ElasticBeanstalkConfigurationIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260615/us-east-1/elasticbeanstalk/aws4_request";
    private static final String STACK = "64bit Amazon Linux 2023 v4.4.0 running Corretto 21";
    private static final String ROLE = "arn:aws:iam::000000000000:role/eb-service";
    private static final String ARN = "arn:aws:elasticbeanstalk:us-east-1:000000000000:";

    @Test
    void anEnvironmentTakesItsTemplatesSettings() {
        String app = uniqueName("eb-");
        call("CreateApplication", Map.of("ApplicationName", app));
        XmlPath created = call("CreateConfigurationTemplate", options(Map.of("ApplicationName", app,
                "TemplateName", "small", "Description", "one", "SolutionStackName", STACK), "SIZE=1", "ZONE=a"));
        assertEquals(List.of(STACK), texts(created, "SolutionStackName"));
        assertEquals(List.of("small"), call("DescribeApplications", Map.of("ApplicationNames.member.1", app))
                .getList("**.find { it.name() == 'ConfigurationTemplates' }.member"));

        call("CreateConfigurationTemplate", options(Map.of("ApplicationName", app, "TemplateName", "large",
                "SourceConfiguration.TemplateName", "small"), "SIZE=9"));
        assertEquals(Map.of("SIZE", "9", "ZONE", "a"), settings(app, "TemplateName", "large"));

        call("CreateEnvironment", options(Map.of("ApplicationName", app, "EnvironmentName", app,
                "TemplateName", "small", "Tier.Name", "Worker"), "ZONE=b"));
        assertEquals(Map.of("SIZE", "1", "ZONE", "b"), settings(app, "EnvironmentName", app));
        assertEquals(List.of(STACK, "Worker", "SQS/HTTP"), environment(app, "SolutionStackName", "Name", "Type"));

        call("UpdateConfigurationTemplate", options(Map.of("ApplicationName", app, "TemplateName", "small",
                "Description", "", "OptionsToRemove.member.1.Namespace", "test",
                "OptionsToRemove.member.1.OptionName", "ZONE"), "SIZE=2"));
        assertEquals(Map.of("SIZE", "2"), settings(app, "TemplateName", "small"));
        assertEquals(Map.of("SIZE", "1", "ZONE", "b"), settings(app, "EnvironmentName", app));
        call("UpdateEnvironment", Map.of("EnvironmentName", app, "TemplateName", "large"));
        assertEquals(Map.of("SIZE", "9", "ZONE", "a"), settings(app, "EnvironmentName", app));
        assertEquals("InvalidParameterValue", refusal("UpdateEnvironment",
                Map.of("EnvironmentName", app, "TemplateName", "none")));
        assertEquals("InvalidParameterValue", refusal("UpdateEnvironment",
                Map.of("EnvironmentName", app, "Tier.Name", "WebServer")));

        call("DeleteConfigurationTemplate", Map.of("ApplicationName", app, "TemplateName", "large"));
        assertEquals("InvalidParameterValue", refusal("DescribeConfigurationSettings",
                Map.of("ApplicationName", app, "TemplateName", "large")));
        call("DeleteApplication", Map.of("ApplicationName", app, "TerminateEnvByForce", "true"));
        call("CreateApplication", Map.of("ApplicationName", app));
        assertEquals("InvalidParameterValue", refusal("DescribeConfigurationSettings",
                Map.of("ApplicationName", app, "TemplateName", "small")));
        // The name of the terminated environment is free again.
        call("CreateEnvironment", Map.of("ApplicationName", app, "EnvironmentName", app));
        assertEquals(List.of("Ready", "WebServer"), environment(app, "Status", "Name"));
        call("DeleteApplication", Map.of("ApplicationName", app, "TerminateEnvByForce", "true"));
    }

    @Test
    void aTemplateNeedsAPlatformAndAFreeName() {
        String app = uniqueName("eb-");
        call("CreateApplication", Map.of("ApplicationName", app));
        assertEquals("InvalidParameterValue", refusal("CreateConfigurationTemplate",
                Map.of("ApplicationName", app, "TemplateName", "small")));
        assertEquals("InvalidParameterCombination", refusal("CreateConfigurationTemplate",
                Map.of("ApplicationName", app, "TemplateName", "small", "SolutionStackName", STACK,
                        "PlatformArn", "arn:aws:elasticbeanstalk:::x")));
        assertEquals("InvalidParameterValue", refusal("CreateConfigurationTemplate", Map.of("ApplicationName", app,
                "TemplateName", "small", "SolutionStackName", STACK, "SourceConfiguration.TemplateName", "none")));
        call("CreateConfigurationTemplate",
                Map.of("ApplicationName", app, "TemplateName", "small", "SolutionStackName", STACK));
        assertEquals("InvalidParameterValue", refusal("CreateConfigurationTemplate",
                Map.of("ApplicationName", app, "TemplateName", "small", "SolutionStackName", STACK)));
        call("DeleteApplication", Map.of("ApplicationName", app));
    }

    @Test
    void tagsLifecycleAndOperationsRoleAreKept() {
        String app = uniqueName("eb-");
        String rule = "ResourceLifecycleConfig.VersionLifecycleConfig.MaxCountRule.";
        call("CreateApplication", Map.of("ApplicationName", app, "ResourceLifecycleConfig.ServiceRole", ROLE,
                rule + "Enabled", "true", rule + "MaxCount", "3"));
        XmlPath lifecycle = call("UpdateApplicationResourceLifecycle", Map.of("ApplicationName", app,
                rule + "Enabled", "false", rule + "MaxCount", "5"));
        assertEquals(List.of(ROLE, "false", "5"), texts(lifecycle, "ServiceRole", "Enabled", "MaxCount"));

        call("CreateApplicationVersion", Map.of("ApplicationName", app, "VersionLabel", "v1", "Description", "one"));
        XmlPath version = call("UpdateApplicationVersion",
                Map.of("ApplicationName", app, "VersionLabel", "v1", "Description", "two"));
        String versionArn = ARN + "applicationversion/" + app + "/v1";
        assertEquals(List.of(versionArn, "two"), texts(version, "ApplicationVersionArn", "Description"));

        call("CreateEnvironment", Map.of("ApplicationName", app, "EnvironmentName", app, "OperationsRole", "first"));
        assertEquals(List.of("first"), environment(app, "OperationsRole"));
        call("AssociateEnvironmentOperationsRole", Map.of("EnvironmentName", app, "OperationsRole", "second"));
        assertEquals(List.of("second"), environment(app, "OperationsRole"));
        call("DisassociateEnvironmentOperationsRole", Map.of("EnvironmentName", app));
        assertEquals(List.of(""), environment(app, "OperationsRole"));

        for (String arn : List.of(ARN + "application/" + app, versionArn, ARN + "environment/" + app + "/" + app)) {
            call("UpdateTagsForResource", Map.of("ResourceArn", arn,
                    "TagsToAdd.member.1.Key", "team", "TagsToAdd.member.1.Value", "web",
                    "TagsToAdd.member.2.Key", "stage", "TagsToAdd.member.2.Value", "x"));
            call("UpdateTagsForResource", Map.of("ResourceArn", arn, "TagsToRemove.member.1", "stage"));
            assertEquals(List.of("team", "web"),
                    texts(call("ListTagsForResource", Map.of("ResourceArn", arn)), "Key", "Value"), arn);
        }
        assertEquals("ResourceNotFoundException", refusal("ListTagsForResource",
                Map.of("ResourceArn", ARN + "application/none")));
        call("DeleteApplication", Map.of("ApplicationName", app, "TerminateEnvByForce", "true"));
    }

    /** {@code request} with an option of the namespace {@code test} for each {@code NAME=value}. */
    private static Map<String, String> options(Map<String, String> request, String... options) {
        Map<String, String> all = new TreeMap<>(request);
        for (int i = 0; i < options.length; i++) {
            String[] option = options[i].split("=", 2);
            String prefix = "OptionSettings.member." + (i + 1) + ".";
            all.put(prefix + "Namespace", "test");
            all.put(prefix + "OptionName", option[0]);
            all.put(prefix + "Value", option[1]);
        }
        return all;
    }

    private static Map<String, String> settings(String app, String kind, String name) {
        XmlPath found = call("DescribeConfigurationSettings", Map.of("ApplicationName", app, kind, name));
        List<String> names = found.getList("**.findAll { it.name() == 'OptionName' }");
        List<String> values = found.getList("**.findAll { it.name() == 'Value' }");
        Map<String, String> settings = new TreeMap<>();
        for (int i = 0; i < names.size(); i++) {
            settings.put(names.get(i), values.get(i));
        }
        return settings;
    }

    private static List<String> environment(String name, String... elements) {
        return texts(call("DescribeEnvironments", Map.of("EnvironmentNames.member.1", name)), elements);
    }

    private static List<String> texts(XmlPath answer, String... elements) {
        return Stream.of(elements).map(element -> String.join(",",
                answer.getList("**.findAll { it.name() == '" + element + "' }", String.class))).toList();
    }

    private static XmlPath call(String action, Map<String, String> parameters) {
        return request(action, parameters).post("/").then().statusCode(200).extract().xmlPath();
    }

    private static String refusal(String action, Map<String, String> parameters) {
        return request(action, parameters).post("/").then().statusCode(400).extract().xmlPath()
                .getString("ErrorResponse.Error.Code");
    }

    private static RequestSpecification request(String action, Map<String, String> parameters) {
        return given().header("Authorization", AUTH).formParam("Action", action).formParams(parameters);
    }
}
