package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iot.model.IotPackage;
import io.floci.aws.services.iot.model.IotPackageVersion;
import io.floci.aws.services.iot.model.IotPackageVersion.S3Location;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::IoT::SoftwarePackage} and {@code AWS::IoT::SoftwarePackageVersion}. */
@QuarkusTest
class IotPackageCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    IotPackageService packages;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-iot-package");

    @Test
    void aPackageAndItsVersionChangeInPlaceAndRollBack() {
        Stack created = stack.create(template("\"VersionName\": \"1.0\",", "one", ""));
        String name = output(created, "Package");
        assertTrue(name.startsWith(stack.name() + "-Package-"), name);
        assertEquals(name + "|1.0", output(created, "Version"));
        assertEquals(version(name, "1.0").packageVersionArn(), output(created, "Arn"));
        assertEquals("DRAFT", output(created, "Status"));
        assertHas("one", name, "1.0");

        stack.update(template("\"VersionName\": \"1.0\",", "two", CfnStackWaits.failingResourceAfter("Version")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHas("one", name, "1.0");
        stack.update(template("\"VersionName\": \"1.0\",", "two", ""), "UPDATE_COMPLETE");
        assertHas("two", name, "1.0");

        String other = output(stack.update(template("", "two", ""), "UPDATE_COMPLETE"), "Version");
        String generated = other.substring(other.indexOf('|') + 1);
        assertTrue(generated.startsWith(stack.name() + "-Version-"), generated);
        assertHas("two", name, generated);
        assertThrows(AwsException.class, () -> version(name, "1.0"));

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(AwsException.class, () -> packages.getPackage(name, REGION));
    }

    @Test
    void aPackageOutsideTheStackIsNotTakenOver() {
        String name = stack.name();
        packages.createPackage(name, JsonNodeFactory.instance.objectNode().put("description", "mine"), REGION);
        String second = stack.name() + "-second";
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        CfnStackWaits.createStack(stacks, second, """
                {"Resources": {"Package": {"Type": "AWS::IoT::SoftwarePackage",
                  "Properties": {"PackageName": "%s"}}}}""".formatted(name), "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(stacks, second);
        assertEquals("mine", packages.getPackage(name, REGION).description());
        packages.deletePackage(name, REGION);
    }

    private IotPackageVersion version(String packageName, String name) {
        return packages.getPackageVersion(packageName, name, REGION);
    }

    private void assertHas(String value, String packageName, String versionName) {
        IotPackage made = packages.getPackage(packageName, REGION);
        assertEquals("package " + value, made.description());
        assertEquals(Map.of("Owner", value), made.tags());
        IotPackageVersion version = version(packageName, versionName);
        assertEquals("version " + value, version.description());
        assertEquals(Map.of("Board", value), version.attributes());
        assertEquals(new S3Location("images", value, "v1"), version.artifact());
        assertEquals("{\"step\": \"" + value + "\"}", version.recipe());
        assertEquals(Map.of("Owner", value), version.tags());
    }

    private static String template(String versionName, String value, String more) {
        return """
                {"Resources": {
                  "Package": {"Type": "AWS::IoT::SoftwarePackage", "Properties": {"Description": "package %2$s",
                    "Tags": [{"Key": "Owner", "Value": "%2$s"}]}},
                  "Version": {"Type": "AWS::IoT::SoftwarePackageVersion", "Properties": {%1$s
                    "PackageName": {"Ref": "Package"}, "Description": "version %2$s", "Attributes": {"Board": "%2$s"},
                    "Artifact": {"S3Location": {"Bucket": "images", "Key": "%2$s", "Version": "v1"}},
                    "Recipe": "{\\"step\\": \\"%2$s\\"}", "Tags": [{"Key": "Owner", "Value": "%2$s"}]}}%3$s},
                 "Outputs": {"Package": {"Value": {"Ref": "Package"}}, "Version": {"Value": {"Ref": "Version"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Version", "PackageVersionArn"]}},
                   "Status": {"Value": {"Fn::GetAtt": ["Version", "Status"]}}}}""".formatted(versionName, value, more);
    }
}
