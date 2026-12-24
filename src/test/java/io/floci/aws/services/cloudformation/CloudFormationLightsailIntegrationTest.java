package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.lightsail.LightsailService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Lightsail instances, disks, static IPs and key pairs that stacks make. */
@QuarkusTest
class CloudFormationLightsailIntegrationTest {

    private static final String ACCOUNT = "639485271607";
    private static final String REGION = Region.US_EAST_1.id();
    private static final String SERVER = """
            {"Resources": {
              "Pair": {"Type": "AWS::Lightsail::KeyPair", "Properties": {"KeyPairName": "%1$s", "Tags": [%2$s]}},
              "Red": {"Type": "AWS::Lightsail::Disk", "Properties": {"DiskName": "%1$s-red", "SizeInGb": 16,
                "Tags": [%2$s]}},
              "Blue": {"Type": "AWS::Lightsail::Disk", "Properties": {"DiskName": "%1$s-blue", "SizeInGb": 32}},
              "Web": {"Type": "AWS::Lightsail::Instance", "Properties": {"InstanceName": "%1$s",
                "BlueprintId": "ubuntu_24_04", "BundleId": "nano_3_0", "KeyPairName": {"Ref": "Pair"},
                "Networking": {"Ports": [{"FromPort": %3$d, "ToPort": %3$d, "Protocol": "tcp",
                  "Cidrs": ["10.0.0.0/8"]}]},
                "Hardware": {"Disks": [{"DiskName": {"Ref": "%4$s"}, "Path": "/dev/xvdf"}]}, "Tags": [%2$s]}},
              "Ip": {"Type": "AWS::Lightsail::StaticIp", "DependsOn": "Web", "Properties": {%5$s
                "StaticIpName": "%1$s-ip"}}%6$s},
             "Outputs": {"Ref": {"Value": {"Ref": "Web"}}, "Arn": {"Value": {"Fn::GetAtt": ["Web", "InstanceArn"]}},
              "Zone": {"Value": {"Fn::GetAtt": ["Web", "Location.AvailabilityZone"]}},
              "Address": {"Value": {"Fn::GetAtt": ["Ip", "IpAddress"]}},
              "Pair": {"Value": {"Fn::GetAtt": ["Pair", "KeyPairArn"]}},
              "Disk": {"Value": {"Fn::GetAtt": ["Red", "DiskArn"]}}}}""";
    private static final String ALONE = """
            {"Resources": {"Web": {"Type": "AWS::Lightsail::Instance", "Properties": {"InstanceName": "%s",
              "BlueprintId": "ubuntu_24_04", "BundleId": "%s"%s}}}}""";

    @Inject
    LightsailService lightsail;

    private final String stack = "light-" + UUID.randomUUID().toString().substring(0, 8);

    @Test
    void aServerFollowsTheTemplate() {
        String attached = "\"AttachedTo\": {\"Ref\": \"Web\"},";
        String first = SERVER.formatted(stack, step("one"), 80, "Red", attached, "");
        try (CloudFormationClient cfn = cfn()) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, first, "CREATE_COMPLETE");
                assertEquals(stack, output(created, "Ref"));
                assertEquals("us-east-1a", output(created, "Zone"));
                assertEquals(text(instance(), "arn"), output(created, "Arn"));
                assertEquals(stack, text(instance(), "sshKeyName"));
                assertServer(created, "one", 80, "red", true);

                Stack undone = CfnStackWaits.updateStack(cfn, stack, SERVER.formatted(stack, step("two"), 443, "Blue",
                        "", failingResourceAfter("Ip")), "UPDATE_ROLLBACK_COMPLETE");
                assertServer(undone, "one", 80, "red", true);

                Stack updated = CfnStackWaits.updateStack(cfn, stack,
                        SERVER.formatted(stack, step("two"), 443, "Blue", "", ""), "UPDATE_COMPLETE");
                assertEquals(output(created, "Arn"), output(updated, "Arn"));
                assertServer(updated, "two", 443, "blue", false);

                CfnStackWaits.createStack(cfn, stack + "-2", ALONE.formatted(stack, "nano_3_0", ""),
                        "ROLLBACK_COMPLETE");
                CfnStackWaits.deleteStack(cfn, stack + "-2");
                assertServer(updated, "two", 443, "blue", false);
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
        assertThrows(AwsException.class, this::instance);
        assertTrue(callIn(() -> lightsail.getActiveNames(REGION)).path("activeNames").valueStream()
                .noneMatch(name -> name.stringValue().startsWith(stack)));
    }

    private void assertServer(Stack made, String step, int port, String disk, boolean attached) {
        JsonNode instance = instance();
        assertEquals(1, instance.at("/networking/ports").size());
        assertEquals(port, instance.at("/networking/ports/0/fromPort").intValue());
        assertEquals("10.0.0.0/8", instance.at("/networking/ports/0/cidrs/0").stringValue());
        assertEquals(attached, instance.path("isStaticIp").booleanValue());
        assertEquals(attached, output(made, "Address").equals(text(instance, "publicIpAddress")));
        for (String name : new String[] {"red", "blue"}) {
            JsonNode held = callIn(() -> lightsail.getDisk(REGION, stack + "-" + name)).path("disk");
            assertEquals(disk.equals(name) ? stack : null, text(held, "attachedTo"));
        }
        for (String arn : new String[] {"Arn", "Pair", "Disk"}) {
            assertEquals(Map.of("step", step), callIn(() -> lightsail.storedTags(output(made, arn))));
        }
    }

    @Test
    void anotherBundleNeedsAnotherName() {
        try (CloudFormationClient cfn = cfn()) {
            try {
                CfnStackWaits.createStack(cfn, stack, ALONE.formatted(stack, "nano_3_0", ""), "CREATE_COMPLETE");
                CfnStackWaits.updateStack(cfn, stack, ALONE.formatted(stack, "micro_3_0", ""),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals("nano_3_0", text(instance(), "bundleId"));
                CfnStackWaits.updateStack(cfn, stack, ALONE.formatted(stack + "-2", "micro_3_0", ""),
                        "UPDATE_COMPLETE");
                assertThrows(AwsException.class, this::instance);
                assertEquals("micro_3_0", text(callIn(() -> lightsail.getInstance(REGION, stack + "-2"))
                        .path("instance"), "bundleId"));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void anInstanceWhoseDiskIsMissingLeavesNothing() {
        String disk = ", \"Hardware\": {\"Disks\": [{\"DiskName\": \"%s-none\", \"Path\": \"/dev/xvdf\"}]}"
                .formatted(stack);
        try (CloudFormationClient cfn = cfn()) {
            CfnStackWaits.createStack(cfn, stack, ALONE.formatted(stack, "nano_3_0", disk), "ROLLBACK_COMPLETE");
            assertFalse(callIn(() -> lightsail.findArn(REGION, "Instance", stack)).isPresent());
            CfnStackWaits.deleteStack(cfn, stack);
        }
    }

    private JsonNode instance() {
        return callIn(() -> lightsail.getInstance(REGION, stack)).path("instance");
    }

    private static String step(String step) {
        return "{\"Key\": \"step\", \"Value\": \"" + step + "\"}";
    }

    private static String text(JsonNode node, String name) {
        return node.path(name).stringValue(null);
    }

    private static <T> T callIn(Supplier<T> read) {
        return RequestScopes.callAs(ACCOUNT, REGION, read::get);
    }

    private static CloudFormationClient cfn() {
        return AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }
}
