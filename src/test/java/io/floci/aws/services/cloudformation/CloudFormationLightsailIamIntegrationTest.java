package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** Each step a stack takes with a Lightsail instance or static IP needs the right to that very step. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLightsailIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PORTS = ", \"Networking\": {\"Ports\": [{\"FromPort\": %d, \"ToPort\": %1$d, "
            + "\"Protocol\": \"tcp\"}]}";
    private static final String DISKS = ", \"Hardware\": {\"Disks\": [{\"DiskName\": {\"Ref\": \"Disk\"}, "
            + "\"Path\": \"/dev/xvdf\"}]}";

    @Test
    void theRightToMakeAnInstanceIsNoneToOpenItsPortsOrGiveItADisk() {
        String[] makes = {"lightsail:CreateInstances", "lightsail:CreateDisk", "lightsail:DeleteDisk"};
        assertCreateRefused(caller(STACKS_ONLY, allow(makes), allow("lightsail:AttachDisk")),
                instance(PORTS.formatted(80)), "lightsail:PutInstancePublicPorts", "Instance/");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(makes), allow("lightsail:PutInstancePublicPorts")),
                instance(DISKS), "lightsail:AttachDisk", "Disk/");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(makes),
                        allow("lightsail:PutInstancePublicPorts", "lightsail:AttachDisk")),
                instance(PORTS.formatted(80) + DISKS), "CREATE_COMPLETE");

        assertUpdateRefused(caller(STACKS_ONLY, allow("lightsail:AttachDisk", "lightsail:DetachDisk")),
                instance(PORTS.formatted(443) + DISKS), "lightsail:PutInstancePublicPorts");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("lightsail:PutInstancePublicPorts")),
                instance(PORTS.formatted(443) + DISKS), "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("lightsail:PutInstancePublicPorts", "lightsail:AttachDisk")),
                instance(PORTS.formatted(443)), "lightsail:DetachDisk");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("lightsail:DetachDisk")), instance(PORTS.formatted(443)),
                "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("lightsail:DetachDisk")),
                instance(PORTS.formatted(443) + DISKS), "lightsail:AttachDisk");
        assertDeleteRefused(caller(STACKS_ONLY, allow("lightsail:DeleteDisk")));
        deleteStack(caller(STACKS_ONLY, allow("lightsail:DeleteInstance", "lightsail:DeleteDisk")));
    }

    @Test
    void aStaticIpIsMovedOnlyByWhoMayDetachAndAttachIt() {
        String makes = "lightsail:AllocateStaticIp";
        Map<String, String> creates = caller(STACKS_ONLY, allow(makes, "lightsail:CreateInstances",
                "lightsail:DeleteInstance"));
        assertCreateRefused(creates, ip("Red"), "lightsail:AttachStaticIp", "Instance/");
        deleteStack(root);
        deploy("CreateStack", creates, ip(null), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("lightsail:DetachStaticIp")), ip("Red"),
                "lightsail:AttachStaticIp");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("lightsail:AttachStaticIp")), ip("Red"), "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("lightsail:AttachStaticIp")), ip("Blue"),
                "lightsail:DetachStaticIp");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("lightsail:AttachStaticIp", "lightsail:DetachStaticIp")),
                ip("Blue"), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("lightsail:DetachStaticIp")), ip(null), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void theTagsOfAKeyPairNeedTheirOwnRight() {
        String type = "AWS::Lightsail::KeyPair";
        String pair = "\"KeyPairName\": \"k-" + suffix + "\", \"Tags\": [{\"Key\": \"%s\", \"Value\": \"1\"}]";
        assertCreateRefused(caller(STACKS_ONLY, allow("lightsail:CreateKeyPair")),
                resource(type, pair.formatted("one")), "lightsail:TagResource",
                "resource: arn:aws:lightsail:us-east-1:" + account + ":*");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("lightsail:CreateKeyPair", "lightsail:TagResource")),
                resource(type, pair.formatted("one")), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("lightsail:UntagResource")),
                resource(type, pair.formatted("two")), "lightsail:TagResource");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("lightsail:TagResource", "lightsail:UntagResource")),
                resource(type, pair.formatted("two")), "UPDATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, allow("lightsail:CreateKeyPair")));
        deleteStack(caller(STACKS_ONLY, allow("lightsail:DeleteKeyPair")));
    }

    private String instance(String more) {
        return """
                {"Resources": {"Disk": {"Type": "AWS::Lightsail::Disk", "Properties": {"DiskName": "d-%1$s",
                    "SizeInGb": 8}},
                  "Resource": {"Type": "AWS::Lightsail::Instance", "Properties": {"InstanceName": "i-%1$s",
                    "BlueprintId": "ubuntu_24_04", "BundleId": "nano_3_0"%2$s}}}}""".formatted(suffix, more);
    }

    private String ip(String target) {
        String attached = target == null ? "" : ", \"AttachedTo\": {\"Ref\": \"" + target + "\"}";
        String web = "{\"Type\": \"AWS::Lightsail::Instance\", \"Properties\": {\"InstanceName\": \"%s-" + suffix
                + "\", \"BlueprintId\": \"ubuntu_24_04\", \"BundleId\": \"nano_3_0\"}}";
        return "{\"Resources\": {\"Red\": " + web.formatted("red") + ", \"Blue\": " + web.formatted("blue")
                + ", \"Resource\": {\"Type\": \"AWS::Lightsail::StaticIp\", \"Properties\": {\"StaticIpName\": \"ip-"
                + suffix + "\"" + attached + "}}}}";
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void assertDeleteRefused(Map<String, String> caller) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
    }
}
