package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.ResourceType;

import java.net.URI;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A VPC encryption control is made for a VPC the caller may use, and changed and deleted by the tags it has. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2VpcEncryptionControlIamIntegrationTest {

    private static final String REFUSED = "UnauthorizedOperation";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void eachControlIsCheckedByItsVpcAndItsTags() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String mine = admin.createVpc(r -> r.cidrBlock("10.52.0.0/16")).vpc().vpcId();
            String other = admin.createVpc(r -> r.cidrBlock("10.53.0.0/16")).vpc().vpcId();
            try {
                check(admin, mine, other);
            } finally {
                admin.deleteVpc(r -> r.vpcId(mine));
                admin.deleteVpc(r -> r.vpcId(other));
            }
        }
    }

    private void check(Ec2Client admin, String mine, String other) throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":["ec2:CreateVpcEncryptionControl",
                "ec2:GetVpcResourcesBlockingEncryptionEnforcement"],
                "Resource":["arn:aws:ec2:*:*:vpc/%s","arn:aws:ec2:*:*:vpc-encryption-control/*"]},
                {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"arn:aws:ec2:*:*:vpc-encryption-control/*",
                "Condition":{"StringEquals":{"ec2:CreateAction":"CreateVpcEncryptionControl"}}},
                {"Effect":"Allow","Action":["ec2:ModifyVpcEncryptionControl","ec2:DeleteVpcEncryptionControl"],
                "Resource":"arn:aws:ec2:*:*:vpc-encryption-control/*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"red"}}}]}
                """.formatted(mine);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "vpc-encryption-", "encryption", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            assertAwsError(REFUSED, 403, () -> caller.createVpcEncryptionControl(r -> r.vpcId(other)));
            String red = caller.createVpcEncryptionControl(r -> r.vpcId(mine).tagSpecifications(
                    t -> t.resourceType(ResourceType.VPC_ENCRYPTION_CONTROL).tags(tag -> tag.key("team").value("red"))))
                    .vpcEncryptionControl().vpcEncryptionControlId();
            String untagged = admin.createVpcEncryptionControl(r -> r.vpcId(other)).vpcEncryptionControl()
                    .vpcEncryptionControlId();

            assertEquals("enforce", caller.modifyVpcEncryptionControl(r -> r.vpcEncryptionControlId(red)
                    .mode("enforce")).vpcEncryptionControl().modeAsString());
            assertAwsError(REFUSED, 403, () -> caller.modifyVpcEncryptionControl(r -> r
                    .vpcEncryptionControlId(untagged).mode("enforce")));
            assertAwsError(REFUSED, 403, () -> caller.deleteVpcEncryptionControl(r -> r
                    .vpcEncryptionControlId(untagged)));
            assertEquals(0, caller.getVpcResourcesBlockingEncryptionEnforcement(r -> r.vpcId(mine))
                    .nonCompliantResources().size());
            assertAwsError(REFUSED, 403, () -> caller.getVpcResourcesBlockingEncryptionEnforcement(
                    r -> r.vpcId(other)));
            assertAwsError(REFUSED, 403, () -> caller.modifyAccountVpcEncryptionControl(
                    r -> r.mode("attempt-enforce")));
            caller.deleteVpcEncryptionControl(r -> r.vpcEncryptionControlId(red));
        }
    }
}
