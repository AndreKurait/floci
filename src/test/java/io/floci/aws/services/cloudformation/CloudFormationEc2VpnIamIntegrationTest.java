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

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack makes, changes and deletes a VPN connection and turns propagation on and off as its caller may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2VpnIamIntegrationTest extends CloudFormationEnforcementFixture {

    private Ec2Client ec2;
    private String gateway;

    @BeforeEach
    void aGateway() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        gateway = ec2.createVpnGateway(r -> r.type("ipsec.1")).vpnGateway().vpnGatewayId();
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void eachChangeOfAConnectionNeedsItsOwnRight() {
        String customer = customer("198.51.100.41");
        String other = customer("198.51.100.42");
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:ModifyVpnConnection", "ec2:ModifyVpnTunnelOptions")),
                connection(customer, "first.key_1"), "ec2:CreateVpnConnection", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:CreateVpnConnection")),
                connection(customer, "first.key_1"), "CREATE_COMPLETE");

        Map<String, String> moves = caller(STACKS_ONLY, allow("ec2:ModifyVpnConnection"));
        Map<String, String> tunes = caller(STACKS_ONLY, allow("ec2:ModifyVpnTunnelOptions"));
        updateRefused(moves, connection(customer, "second.key_2"), "ec2:ModifyVpnTunnelOptions");
        updateRefused(tunes, connection(other, "first.key_1"), "ec2:ModifyVpnConnection");
        updateRefused(tunes, connection(other, "second.key_2"), "ec2:ModifyVpnConnection");
        deploy("UpdateStack", moves, connection(other, "first.key_1"), "UPDATE_COMPLETE");
        deploy("UpdateStack", tunes, connection(other, "second.key_2"), "UPDATE_COMPLETE");

        deleteRefused(tunes, "ec2:DeleteVpnConnection");
        deleteStack(caller(STACKS_ONLY, allow("ec2:DeleteVpnConnection")));
    }

    /** Another caller may continue the rollback, for whom the right to move the connection is not enough. */
    @Test
    void theOptionsOfATunnelArePutBackOnlyByWhoMay() {
        String customer = customer("198.51.100.43");
        String tagged = connection(customer, "first.key_1").replace("\"Type\": \"ipsec.1\"",
                "\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}], \"Type\": \"ipsec.1\"");
        String tag = "ec2:CreateTags";
        String tune = "ec2:ModifyVpnTunnelOptions";
        deploy("CreateStack", root, tagged, "CREATE_COMPLETE");

        assertUndoRefused(caller(STACKS_ONLY, allow(tune, "ec2:DeleteTags")), connection(customer, "second.key_2"), tag);
        continueRollback(caller(STACKS_ONLY, allow(tag, "ec2:ModifyVpnConnection")), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + tune));
        continueRollback(caller(STACKS_ONLY, allow(tag, tune)), "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    @Test
    void propagationIsTurnedOnAndOffOnlyForTablesTheCallerMayChange() {
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.90.0.0/16")).vpc().vpcId();
        ec2.attachVpnGateway(r -> r.vpcId(vpc).vpnGatewayId(gateway));
        String one = ec2.createRouteTable(r -> r.vpcId(vpc)).routeTable().routeTableId();
        String two = ec2.createRouteTable(r -> r.vpcId(vpc)).routeTable().routeTableId();
        String enable = "ec2:EnableVgwRoutePropagation";
        String disable = "ec2:DisableVgwRoutePropagation";

        Map<String, String> onlyOne = caller(STACKS_ONLY, on(enable, one), on(disable, one));
        assertCreateRefused(onlyOne, propagation(one, two), enable, two);
        assertEquals(0, propagating(one));
        deleteStack(root);
        deploy("CreateStack", onlyOne, propagation(one), "CREATE_COMPLETE");
        updateRefused(onlyOne, propagation(one, two), enable);
        updateRefused(caller(STACKS_ONLY, on(enable, two)), propagation(two), disable);
        assertEquals(1, propagating(one));
        assertEquals(0, propagating(two));

        deleteRefused(caller(STACKS_ONLY, on(enable, one), on(disable, two)), disable);
        assertEquals(1, propagating(one));
        deleteStack(onlyOne);
        assertEquals(0, propagating(one));
    }

    private String customer(String address) {
        return ec2.createCustomerGateway(r -> r.type("ipsec.1").ipAddress(address)).customerGateway()
                .customerGatewayId();
    }

    private int propagating(String table) {
        return ec2.describeRouteTables(r -> r.routeTableIds(table)).routeTables().getFirst().propagatingVgws().size();
    }

    /** The right to {@code action} for the gateway with one route table: EC2 checks both. */
    private String on(String action, String table) {
        String arn = "arn:aws:ec2:us-east-1:" + account + ":";
        return statement("Allow", action, arn + "vpn-gateway/" + gateway) + ","
                + statement("Allow", action, arn + "route-table/" + table);
    }

    private String connection(String customer, String key) {
        return resource("AWS::EC2::VPNConnection", """
                "Type": "ipsec.1", "CustomerGatewayId": "%s", "VpnGatewayId": "%s",
                "VpnTunnelOptionsSpecifications": [{"PreSharedKey": "%s"}]""".formatted(customer, gateway, key));
    }

    private String propagation(String... tables) {
        return resource("AWS::EC2::VPNGatewayRoutePropagation", "\"VpnGatewayId\": \"" + gateway
                + "\", \"RouteTableIds\": [\"" + String.join("\", \"", tables) + "\"]");
    }

    private void updateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void deleteRefused(Map<String, String> caller, String action) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }
}
