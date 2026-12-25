package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.lightsail.LightsailService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Each step a stack takes with a Lightsail instance or static IP needs the right to that very step. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLightsailIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";
    private static final String PORTS = ", \"Networking\": {\"Ports\": [{\"FromPort\": %d, \"ToPort\": %1$d, "
            + "\"Protocol\": \"tcp\"}]}";
    private static final String DISKS = ", \"Hardware\": {\"Disks\": [{\"DiskName\": {\"Ref\": \"Disk\"}, "
            + "\"Path\": \"/dev/xvdf\"}]}";

    @Inject
    LightsailService lightsail;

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

    /** All of them are asked for before the first, so a rollback that is refused one leaves the instance as it is. */
    @Test
    void aRollbackPutsPortsAndDisksBackOnlyByWhoMay() {
        deploy("CreateStack", root, instance(PORTS.formatted(80) + DISKS), "CREATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow("lightsail:PutInstancePublicPorts", "lightsail:DetachDisk")),
                instance(PORTS.formatted(443)), "lightsail:AttachDisk");
        assertInstance(443, null);
        continueRollback(caller(STACKS_ONLY, allow("lightsail:AttachDisk")), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: lightsail:PutInstancePublicPorts"));
        assertInstance(443, null);
        continueRollback(caller(STACKS_ONLY, allow("lightsail:AttachDisk", "lightsail:PutInstancePublicPorts")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertInstance(80, "i-" + suffix);

        deploy("UpdateStack", root, instance(PORTS.formatted(80)), "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow("lightsail:AttachDisk")), instance(PORTS.formatted(80) + DISKS),
                "lightsail:DetachDisk");
        assertInstance(80, "i-" + suffix);
        continueRollback(caller(STACKS_ONLY, allow("lightsail:DetachDisk")), "UPDATE_ROLLBACK_COMPLETE");
        assertInstance(80, null);
        deleteStack(root);
    }

    @Test
    void aRollbackMovesAStaticIpBackOnlyByWhoMay() {
        deploy("CreateStack", root, ip(null), "CREATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow("lightsail:AttachStaticIp")), ip("Red"),
                "lightsail:DetachStaticIp");
        assertEquals("red-" + suffix, ipHolder());
        continueRollback(caller(STACKS_ONLY, allow("lightsail:DetachStaticIp")), "UPDATE_ROLLBACK_COMPLETE");
        assertNull(ipHolder());

        deploy("UpdateStack", root, ip("Red"), "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow("lightsail:DetachStaticIp")), ip(null),
                "lightsail:AttachStaticIp");
        assertNull(ipHolder());
        continueRollback(caller(STACKS_ONLY, allow("lightsail:AttachStaticIp")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("red-" + suffix, ipHolder());
        deleteStack(root);
    }

    @Test
    void theTagsOfAKeyPairNeedTheirOwnRight() {
        String type = "AWS::Lightsail::KeyPair";
        String pair = "\"KeyPairName\": \"k-" + suffix + "\", \"Tags\": [{\"Key\": \"%s\", \"Value\": \"1\"}]";
        assertCreateRefused(caller(STACKS_ONLY, allow("lightsail:CreateKeyPair")),
                resource(type, pair.formatted("one")), "lightsail:TagResource", ":KeyPair/*");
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

    /** The update goes through as far as a later resource, which fails it, and may not be undone. */
    private void assertUndoRefused(Map<String, String> caller, String template, String action) {
        String failing = template.replaceFirst("\\{\"Resources\": \\{", "{\"Resources\": {\"Later\": {\"Type\": "
                + "\"AWS::SNS::Topic\", \"DependsOn\": \"Resource\"}, ");
        deploy("UpdateStack", caller, failing, "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }

    private void continueRollback(Map<String, String> caller, String expectedStatus) {
        cfn("ContinueUpdateRollback", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, expectedStatus, root.get("Authorization"));
    }

    private void assertInstance(int port, String diskHolder) {
        RequestScopes.runAs(account, REGION, () -> {
            JsonNode ports = lightsail.getInstance(REGION, "i-" + suffix).at("/instance/networking/ports");
            assertEquals(port, ports.path(0).path("fromPort").intValue());
            assertEquals(diskHolder, lightsail.getDisk(REGION, "d-" + suffix).at("/disk/attachedTo").stringValue(null));
        });
    }

    private String ipHolder() {
        return RequestScopes.callAs(account, REGION, () -> lightsail.getStaticIp(REGION, "ip-" + suffix)
                .at("/staticIp/attachedTo").stringValue(null));
    }

    private void assertDeleteRefused(Map<String, String> caller) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
    }
}
