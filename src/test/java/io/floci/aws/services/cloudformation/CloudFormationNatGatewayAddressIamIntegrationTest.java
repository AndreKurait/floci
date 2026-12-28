package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.NatGatewayAddress;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The rights a caller needs on the Elastic IPs that a stack gives a NAT gateway beside its first. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationNatGatewayAddressIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String GIVE = "ec2:AssociateNatGatewayAddress";
    private static final String TAKE = "ec2:DisassociateNatGatewayAddress";

    private Ec2Client ec2;
    private String subnet;
    private String first;
    private String second;

    @BeforeEach
    void aSubnetAndTwoAddresses() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.9.0.0/16")).vpc().vpcId();
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.9.1.0/24")).subnet().subnetId();
        first = ec2.allocateAddress(request -> request.domain("vpc")).allocationId();
        second = ec2.allocateAddress(request -> request.domain("vpc")).allocationId();
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void aNewGatewayIsCheckedOnEachOfItsElasticIps() {
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*"),
                statement("Deny", "ec2:CreateNatGateway", elasticIp(second))), gateway(second),
                "ec2:CreateNatGateway", second);
        assertEquals(List.of(), secondaries());
    }

    @Test
    void anElasticIpIsAddedAndTakenOnlyByWhoMay() {
        deploy("CreateStack", root, gateway(), "CREATE_COMPLETE");

        assertUpdateRefused(gateway(second), GIVE, allow("ec2:AssignPrivateNatGatewayAddress"));
        assertUpdateRefused(gateway(second), GIVE, allow(GIVE), statement("Deny", GIVE, elasticIp(second)));
        assertEquals(List.of(), secondaries());
        deploy("UpdateStack", caller(STACKS_ONLY, allow(GIVE), statement("Deny", GIVE, elasticIp(first))),
                gateway(second), "UPDATE_COMPLETE");
        assertEquals(List.of(second), secondaries());

        assertUpdateRefused(gateway(), TAKE, allow(GIVE));
        assertEquals(List.of(second), secondaries());
        deploy("UpdateStack", caller(STACKS_ONLY, allow(TAKE)), gateway(), "UPDATE_COMPLETE");
        assertEquals(List.of(), secondaries());
    }

    @Test
    void anElasticIpThatWasAddedIsTakenBackOnlyByWhoMay() {
        deploy("CreateStack", root, gateway(), "CREATE_COMPLETE");

        assertUndoRefused(caller(STACKS_ONLY, allow(GIVE)), gateway(second), TAKE);
        assertEquals(List.of(second), secondaries());
        continueRollback(caller(STACKS_ONLY, allow(TAKE)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(), secondaries());
    }

    private void assertUpdateRefused(String template, String action, String... statements) {
        String[] all = Arrays.copyOf(statements, statements.length + 1);
        all[statements.length] = STACKS_ONLY;
        send("UpdateStack", caller(all), template, null);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private String gateway(String... secondaryAllocations) {
        return resource("AWS::EC2::NatGateway", "\"SubnetId\":\"" + subnet + "\",\"AllocationId\":\"" + first
                + "\",\"SecondaryAllocationIds\":[" + Arrays.stream(secondaryAllocations).map(id -> "\"" + id + "\"")
                        .collect(Collectors.joining(",")) + "]");
    }

    private String elasticIp(String allocation) {
        return "arn:aws:ec2:us-east-1:" + account + ":elastic-ip/" + allocation;
    }

    private List<String> secondaries() {
        return ec2.describeNatGateways().natGateways().stream()
                .flatMap(gateway -> gateway.natGatewayAddresses().stream())
                .filter(address -> !Boolean.TRUE.equals(address.isPrimary())).map(NatGatewayAddress::allocationId)
                .toList();
    }
}
