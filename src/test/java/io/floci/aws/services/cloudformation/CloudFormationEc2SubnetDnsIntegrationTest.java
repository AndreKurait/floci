package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code EnableDns64} and {@code PrivateDnsNameOptionsOnLaunch} of an {@code AWS::EC2::Subnet}
 * through the AWS SDK: a create applies them, an update changes them on the same subnet, and an
 * update that drops them leaves the subnet as it is.
 */
@QuarkusTest
class CloudFormationEc2SubnetDnsIntegrationTest {

    private final String stackName = "cfn-ec2-subnet-dns-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private String vpcId;
    private boolean stackLive;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
        vpcId = ec2.createVpc(request -> request.cidrBlock("10.44.0.0/16")).vpc().vpcId();
    }

    @AfterEach
    void cleanUp() {
        try {
            if (stackLive) {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
            ec2.deleteVpc(request -> request.vpcId(vpcId));
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void theDnsSettingsOfASubnetFollowTheTemplate() {
        stackLive = true;
        Stack created = CfnStackWaits.createStack(cfn, stackName, template("""
                ,
                        "EnableDns64": true,
                        "PrivateDnsNameOptionsOnLaunch": {
                            "HostnameType": "resource-name",
                            "EnableResourceNameDnsARecord": true,
                            "EnableResourceNameDnsAAAARecord": false}"""), "CREATE_COMPLETE");
        String subnetId = CfnStackWaits.output(created, "SubnetId");

        Subnet subnet = subnet(subnetId);
        assertTrue(subnet.enableDns64());
        assertEquals("resource-name", subnet.privateDnsNameOptionsOnLaunch().hostnameTypeAsString());
        assertTrue(subnet.privateDnsNameOptionsOnLaunch().enableResourceNameDnsARecord());
        assertFalse(subnet.privateDnsNameOptionsOnLaunch().enableResourceNameDnsAAAARecord());

        Stack changed = CfnStackWaits.updateStack(cfn, stackName, template("""
                ,
                        "EnableDns64": false,
                        "PrivateDnsNameOptionsOnLaunch": {"HostnameType": "ip-name"}"""), "UPDATE_COMPLETE");

        assertEquals(subnetId, CfnStackWaits.output(changed, "SubnetId"), "the subnet is updated in place");
        subnet = subnet(subnetId);
        assertFalse(subnet.enableDns64());
        assertEquals("ip-name", subnet.privateDnsNameOptionsOnLaunch().hostnameTypeAsString());
        assertTrue(subnet.privateDnsNameOptionsOnLaunch().enableResourceNameDnsARecord(),
                "a member the template does not name stays");

        CfnStackWaits.updateStack(cfn, stackName, template("\n"), "UPDATE_COMPLETE");

        subnet = subnet(subnetId);
        assertFalse(subnet.enableDns64());
        assertEquals("ip-name", subnet.privateDnsNameOptionsOnLaunch().hostnameTypeAsString());
        CfnStackWaits.deleteStack(cfn, stackName);
        stackLive = false;
    }

    private Subnet subnet(String subnetId) {
        return ec2.describeSubnets(request -> request.subnetIds(subnetId)).subnets().getFirst();
    }

    private String template(String moreProperties) {
        return """
                {
                  "Resources": {
                    "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                        "VpcId": "%1$s", "CidrBlock": "10.44.1.0/24"%2$s}}
                  },
                  "Outputs": {"SubnetId": {"Value": {"Ref": "Subnet"}}}
                }
                """.formatted(vpcId, moreProperties);
    }
}
