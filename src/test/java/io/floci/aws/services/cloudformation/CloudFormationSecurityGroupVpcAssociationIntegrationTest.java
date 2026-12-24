package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroupVpcAssociation;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::EC2::SecurityGroupVpcAssociation}: a group of one VPC on an interface in another. */
@QuarkusTest
class CloudFormationSecurityGroupVpcAssociationIntegrationTest {

    /** A resource made after the association that fails. */
    private static final String FAILING = """
            ,"Later":{"Type":"AWS::EC2::SubnetCidrBlock","DependsOn":"Card","Properties":{
              "SubnetId":"subnet-00000000","Ipv6CidrBlock":"2001:db8::/64"}}
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-group-vpc");

    @Test
    void theGroupMovesToAnotherVpcWithTheInterfaceThatHasIt() {
        Map<String, String> made = outputs(stack.create(template("Left", "")));
        String group = made.get("Group");
        assertEquals(group + "|" + made.get("Left"), made.get("Ref"));
        assertEquals("associated", made.get("State"));
        assertEquals(made.get("Account"), made.get("Owner"));
        assertEquals(List.of(made.get("Left")), vpcsOf(group));

        stack.update(template("Right", FAILING), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(made.get("Left")), vpcsOf(group));

        Map<String, String> moved = outputs(stack.update(template("Right", ""), "UPDATE_COMPLETE"));
        assertEquals(group + "|" + made.get("Right"), moved.get("Ref"));
        assertEquals(List.of(made.get("Right")), vpcsOf(group));
    }

    private List<String> vpcsOf(String group) {
        return stack.client(Ec2Client.builder()).describeSecurityGroupVpcAssociations(request -> request
                        .filters(filter -> filter.name("group-id").values(group))).securityGroupVpcAssociations()
                .stream().map(SecurityGroupVpcAssociation::vpcId).toList();
    }

    private static Map<String, String> outputs(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static String template(String vpc, String more) {
        return """
                {"Resources":{
                  "Home":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.45.0.0/16"}},
                  "Left":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.46.0.0/16"}},
                  "Right":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.47.0.0/16"}},
                  "InLeft":{"Type":"AWS::EC2::Subnet","Properties":{
                    "VpcId":{"Ref":"Left"},"CidrBlock":"10.46.1.0/24"}},
                  "InRight":{"Type":"AWS::EC2::Subnet","Properties":{
                    "VpcId":{"Ref":"Right"},"CidrBlock":"10.47.1.0/24"}},
                  "Group":{"Type":"AWS::EC2::SecurityGroup","Properties":{
                    "VpcId":{"Ref":"Home"},"GroupDescription":"shared"}},
                  "Link":{"Type":"AWS::EC2::SecurityGroupVpcAssociation","Properties":{
                    "GroupId":{"Fn::GetAtt":["Group","GroupId"]},"VpcId":{"Ref":"%s"}}},
                  "Card":{"Type":"AWS::EC2::NetworkInterface","DependsOn":"Link","Properties":{
                    "SubnetId":{"Ref":"In%s"},"GroupSet":[{"Fn::GetAtt":["Group","GroupId"]}]}}%s},
                 "Outputs":{
                  "Group":{"Value":{"Fn::GetAtt":["Group","GroupId"]}},"Left":{"Value":{"Ref":"Left"}},
                  "Right":{"Value":{"Ref":"Right"}},"Ref":{"Value":{"Ref":"Link"}},
                  "State":{"Value":{"Fn::GetAtt":["Link","State"]}},"Account":{"Value":{"Ref":"AWS::AccountId"}},
                  "Owner":{"Value":{"Fn::GetAtt":["Link","VpcOwnerId"]}}}}
                """.formatted(vpc, vpc, more);
    }
}
