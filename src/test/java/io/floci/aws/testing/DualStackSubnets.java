package io.floci.aws.testing;

/** Resources of a CloudFormation template that make two subnets with IPv4 and IPv6, in two Availability Zones. */
public final class DualStackSubnets {

    private DualStackSubnets() {
    }

    /** The members of {@code Resources} that make {@code SubnetA} and {@code SubnetB} in the VPC {@code Vpc}. */
    public static String resources() {
        return """
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.45.0.0/16"}},
                "Ipv6": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {"VpcId": {"Ref": "Vpc"},
                  "AmazonProvidedIpv6CidrBlock": true}},
                %s, %s""".formatted(subnet("SubnetA", "us-east-1a", 0), subnet("SubnetB", "us-east-1b", 1));
    }

    private static String subnet(String logicalId, String zone, int index) {
        return """
                "%s": {"Type": "AWS::EC2::Subnet", "DependsOn": "Ipv6", "Properties": {"VpcId": {"Ref": "Vpc"},
                  "AvailabilityZone": "%s", "CidrBlock": "10.45.%d.0/24", "Ipv6CidrBlock": {"Fn::Select": [%d,
                    {"Fn::Cidr": [{"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}, 4, "64"]}]}}}"""
                .formatted(logicalId, zone, index, index);
    }
}
