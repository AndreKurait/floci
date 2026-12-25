package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ram.RamClient;

import static io.floci.aws.testing.EnforcementFixtures.statement;

/** With IAM enforcement on, a stack takes a block of another account's pool only for who may, on the owner's ARN. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationSharedPoolIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String OWNER = "868699990001";
    private static final String ALLOCATE = "ec2:AllocateIpamPoolCidr";

    private String pool;
    private String arn;

    @BeforeEach
    void aPoolSharedWithTheAccount() {
        try (Ec2Client owner = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1, baseUri);
                RamClient shares = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1, baseUri);
                RamClient accepts = AwsTestClients.create(RamClient.builder(), account, Region.US_EAST_1, baseUri)) {
            String scope = owner.createIpam(request -> request.operatingRegions(region -> region
                    .regionName("us-east-1"))).ipam().privateDefaultScopeId();
            pool = owner.createIpamPool(request -> request.ipamScopeId(scope).locale("us-east-1").addressFamily("ipv4"))
                    .ipamPool().ipamPoolId();
            owner.provisionIpamPoolCidr(request -> request.ipamPoolId(pool).cidr("10.92.0.0/16"));
            arn = AwsArnUtils.Arn.global("aws", "ec2", OWNER, "ipam-pool/" + pool).toString();
            String share = shares.createResourceShare(request -> request.name("pool-" + suffix).principals(account)
                    .resourceArns(arn).allowExternalPrincipals(true)).resourceShare().resourceShareArn();
            String invitation = accepts.getResourceShareInvitations(request -> request.resourceShareArns(share))
                    .resourceShareInvitations().getFirst().resourceShareInvitationArn();
            accepts.acceptResourceShareInvitation(request -> request.resourceShareInvitationArn(invitation));
        }
    }

    @Test
    void aDenyOnTheOwnersArnRefusesTheStacksAllocation() {
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*"), statement("Deny", ALLOCATE, arn)), allocation(),
                ALLOCATE, arn);
    }

    @Test
    void anAllowOnTheOwnersArnIsWhatTheStackNeeds() {
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:GetIpamPoolAllocations", "ec2:DescribeIpamPools"),
                statement("Allow", ALLOCATE, arn)), allocation(), "CREATE_COMPLETE");
    }

    @Test
    void aStacksRoleIsHeldToTheOwnersArnToo() {
        String role = serviceRole("shared-pool", allow("ec2:*") + "," + statement("Deny", ALLOCATE, arn));
        createAs(root, allocation(), role);
        CfnStackWaits.awaitStatus(stack, "ROLLBACK_COMPLETE", root.get("Authorization"));
    }

    private String allocation() {
        return resource("AWS::EC2::IPAMAllocation", "\"IpamPoolId\":\"" + pool + "\",\"NetmaskLength\":24");
    }
}
