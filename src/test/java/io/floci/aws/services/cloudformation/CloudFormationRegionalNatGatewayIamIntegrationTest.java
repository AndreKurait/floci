package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AutoProvisionZonesState;
import software.amazon.awssdk.services.ec2.model.NatGateway;
import software.amazon.awssdk.services.ec2.model.NatGatewayAddress;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A regional NAT gateway in a stack, and the rights a caller needs on the Elastic IPs of its zones. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRegionalNatGatewayIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String GIVE = "ec2:AssociateNatGatewayAddress";
    private static final String TAKE = "ec2:DisassociateNatGatewayAddress";
    private static final String A = "us-east-1a";
    private static final String B = "us-east-1b";

    private Ec2Client ec2;
    private String vpc;
    private String first;
    private String second;

    @BeforeEach
    void aVpcAndTwoAddresses() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.9.0.0/16")).vpc().vpcId();
        String internet = ec2.createInternetGateway().internetGateway().internetGatewayId();
        ec2.attachInternetGateway(request -> request.vpcId(vpc).internetGatewayId(internet));
        first = ec2.allocateAddress(request -> request.domain("vpc")).allocationId();
        second = ec2.allocateAddress(request -> request.domain("vpc")).allocationId();
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void aNewGatewayIsCheckedOnTheElasticIpsOfEachZone() {
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*"),
                statement("Deny", "ec2:CreateNatGateway", elasticIp(second))),
                gateway(zone(A, first), zone(B, second)), "ec2:CreateNatGateway", second);
        assertEquals(List.of(), ec2.describeNatGateways().natGateways());
    }

    @Test
    void itsZonesChangeInPlaceForWhoMayGiveAndTakeTheirElasticIps() {
        deploy("CreateStack", root, gateway(zone(A, first)), "CREATE_COMPLETE");
        String id = nat().natGatewayId();

        assertUpdateRefused(gateway(zone(A, first), zone(B, second)), GIVE,
                allow(GIVE), statement("Deny", GIVE, elasticIp(second)));
        assertEquals(Map.of(first, A), held());
        deploy("UpdateStack", caller(STACKS_ONLY, allow(GIVE), statement("Deny", GIVE, elasticIp(first))),
                gateway(zone(A, first), zone(B, second)), "UPDATE_COMPLETE");
        assertEquals(Map.of(first, A, second, B), held());

        assertUpdateRefused(gateway(zone(B, second)), TAKE, allow(GIVE));
        assertEquals(Map.of(first, A, second, B), held());
        deploy("UpdateStack", caller(STACKS_ONLY, allow(TAKE)), gateway(zone(B, second)), "UPDATE_COMPLETE");
        assertEquals(Map.of(second, B), held());

        // Without zones it follows its VPC, which has no network interface.
        deploy("UpdateStack", caller(STACKS_ONLY, allow(TAKE)), gateway(), "UPDATE_COMPLETE");
        assertEquals(Map.of(), held());
        assertEquals(AutoProvisionZonesState.ENABLED, nat().autoProvisionZones());
        assertEquals(id, nat().natGatewayId());
    }

    @Test
    void aRollbackPutsTheZonesBackForWhoMay() {
        deploy("CreateStack", root, gateway(zone(A, first)), "CREATE_COMPLETE");

        assertUndoRefused(caller(STACKS_ONLY, allow(GIVE, TAKE), statement("Deny", GIVE, elasticIp(first))),
                gateway(zone(B, second)), GIVE);
        assertEquals(Map.of(second, B), held());
        continueRollback(caller(STACKS_ONLY, allow(GIVE, TAKE)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of(first, A), held());
    }

    @Test
    void aRollbackHasTheGatewayFollowItsVpcAgain() {
        ec2.createNetworkInterface(request -> request.subnetId(subnet()));
        deploy("CreateStack", root, gateway(), "CREATE_COMPLETE");
        assertEquals(List.of(A), List.copyOf(held().values()));

        deploy("UpdateStack", caller(STACKS_ONLY, allow(GIVE, TAKE)),
                failingAfter("Resource", gateway(zone(B, second))), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(A), List.copyOf(held().values()));
        assertEquals(AutoProvisionZonesState.ENABLED, nat().autoProvisionZones());
    }

    @Test
    void aStackOfItsOwnVpcReadsTheGatewaysAttributes() {
        deploy("CreateStack", root, """
                {"Resources": {
                  "Gateway": {"Type": "AWS::EC2::NatGateway", "Properties": {
                    "AvailabilityMode": "regional", "VpcId": {"Ref": "Vpc"}}},
                  "Attachment": {"Type": "AWS::EC2::VPCGatewayAttachment", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "InternetGatewayId": {"Ref": "Internet"}}},
                  "Internet": {"Type": "AWS::EC2::InternetGateway"},
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.8.0.0/16"}}},
                 "Outputs": {
                  "Zones": {"Value": {"Fn::GetAtt": ["Gateway", "AutoProvisionZones"]}},
                  "Ips": {"Value": {"Fn::GetAtt": ["Gateway", "AutoScalingIps"]}},
                  "Table": {"Value": {"Fn::GetAtt": ["Gateway", "RouteTableId"]}}}}
                """, "CREATE_COMPLETE");
        assertEquals("enabled", output("Zones"));
        assertEquals("enabled", output("Ips"));
        String table = output("Table");
        assertEquals(nat().routeTableId(), table);
        assertTrue(ec2.describeRouteTables(request -> request.routeTableIds(table)).routeTables().getFirst().routes()
                .stream().anyMatch(route -> "0.0.0.0/0".equals(route.destinationCidrBlock())
                        && route.gatewayId().startsWith("igw-")));
        deleteStack(root);
        assertEquals(List.of(), ec2.describeNatGateways().natGateways());
    }

    @Test
    void aVpcWithoutAnInternetGatewayFailsTheResourceAndLeavesNothing() {
        String bare = ec2.createVpc(request -> request.cidrBlock("10.10.0.0/16")).vpc().vpcId();
        send("CreateStack", root, gateway(zone(A, first)).replace(vpc, bare), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Network " + bare + " has no Internet gateway attached"));
        assertEquals(List.of(), ec2.describeNatGateways().natGateways());
        ec2.deleteVpc(request -> request.vpcId(bare));
    }

    @Test
    void anotherModeReplacesTheGateway() {
        String subnet = subnet();
        deploy("CreateStack", root, resource("AWS::EC2::NatGateway", "\"SubnetId\":\"" + subnet
                + "\",\"AllocationId\":\"" + first + "\""), "CREATE_COMPLETE");
        String zonal = nat().natGatewayId();
        deploy("UpdateStack", root, gateway(zone(A, second)), "UPDATE_COMPLETE");
        assertNotEquals(zonal, nat().natGatewayId());
        assertEquals(Map.of(second, A), held());
    }

    private void assertUpdateRefused(String template, String action, String... statements) {
        String[] all = Arrays.copyOf(statements, statements.length + 1);
        all[statements.length] = STACKS_ONLY;
        send("UpdateStack", caller(all), template, null);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private String gateway(String... zones) {
        return resource("AWS::EC2::NatGateway", "\"AvailabilityMode\":\"regional\",\"VpcId\":\"" + vpc + "\""
                + (zones.length == 0 ? "" : ",\"AvailabilityZoneAddresses\":[" + String.join(",", zones) + "]"));
    }

    private static String zone(String zone, String allocation) {
        return "{\"AvailabilityZone\":\"" + zone + "\",\"AllocationIds\":[\"" + allocation + "\"]}";
    }

    private String elasticIp(String allocation) {
        return "arn:aws:ec2:us-east-1:" + account + ":elastic-ip/" + allocation;
    }

    private String output(String key) {
        return CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), key);
    }

    private String subnet() {
        return ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.9.1.0/24").availabilityZone(A)).subnet()
                .subnetId();
    }

    private NatGateway nat() {
        return ec2.describeNatGateways().natGateways().getFirst();
    }

    private Map<String, String> held() {
        return nat().natGatewayAddresses().stream()
                .collect(Collectors.toMap(NatGatewayAddress::allocationId, NatGatewayAddress::availabilityZone));
    }
}
