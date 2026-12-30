package io.floci.aws.services.ec2;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.ResourceType;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A VPC encryption control is made for a VPC the caller may use, and changed and deleted by the tags it has. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2VpcEncryptionControlIamIntegrationTest extends Ec2IamFixture {

    @Test
    void eachControlIsCheckedByItsVpcAndItsTags() {
        String mine = admin.createVpc(r -> r.cidrBlock("10.52.0.0/16")).vpc().vpcId();
        String other = admin.createVpc(r -> r.cidrBlock("10.53.0.0/16")).vpc().vpcId();
        String controls = "vpc-encryption-control/*";
        Ec2Client caller = user(
                allow(each("ec2:CreateVpcEncryptionControl", "ec2:GetVpcResourcesBlockingEncryptionEnforcement"),
                        each("arn:aws:ec2:*:*:vpc/" + mine, "arn:aws:ec2:*:*:" + controls)),
                allow("ec2:CreateTags", controls, "StringEquals", "ec2:CreateAction", "CreateVpcEncryptionControl"),
                allow(each("ec2:ModifyVpcEncryptionControl", "ec2:DeleteVpcEncryptionControl"), controls,
                        "StringEquals", "aws:ResourceTag/team", "red"));

        refused(() -> caller.createVpcEncryptionControl(r -> r.vpcId(other)));
        String red = caller.createVpcEncryptionControl(r -> r.vpcId(mine).tagSpecifications(
                t -> t.resourceType(ResourceType.VPC_ENCRYPTION_CONTROL).tags(tag -> tag.key("team").value("red"))))
                .vpcEncryptionControl().vpcEncryptionControlId();
        String untagged = admin.createVpcEncryptionControl(r -> r.vpcId(other)).vpcEncryptionControl()
                .vpcEncryptionControlId();

        assertEquals("enforce", caller.modifyVpcEncryptionControl(r -> r.vpcEncryptionControlId(red)
                .mode("enforce")).vpcEncryptionControl().modeAsString());
        refused(() -> caller.modifyVpcEncryptionControl(r -> r.vpcEncryptionControlId(untagged).mode("enforce")));
        refused(() -> caller.deleteVpcEncryptionControl(r -> r.vpcEncryptionControlId(untagged)));
        assertEquals(0, caller.getVpcResourcesBlockingEncryptionEnforcement(r -> r.vpcId(mine))
                .nonCompliantResources().size());
        refused(() -> caller.getVpcResourcesBlockingEncryptionEnforcement(r -> r.vpcId(other)));
        refused(() -> caller.modifyAccountVpcEncryptionControl(r -> r.mode("attempt-enforce")));
        caller.deleteVpcEncryptionControl(r -> r.vpcEncryptionControlId(red));
    }
}
