package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RedshiftServerlessRuntimeMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.VpcCidrBlockAssociation;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AvailabilityZone;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Fn::GetAtt} of a list attribute, as of a target group and of the Redshift Serverless types, through stacks
 * created with the AWS SDK: a custom resource receives an array, {@code Fn::Join}, {@code Fn::Select} and a list
 * property of another resource read its members, and a stack output refuses it.
 *
 * <p>The ServiceToken Lambda and the Redshift Serverless containers are mocked, so the class runs without Docker.
 */
@QuarkusTest
class CloudFormationListAttributesIntegrationTest {

    private static final String SERVICE_TOKEN = "arn:aws:lambda:us-east-1:000000000000:function:list-attributes-probe";
    private static final String ROLE_A = "arn:aws:iam::000000000000:role/a";
    private static final String ROLE_B = "arn:aws:iam::000000000000:role/b";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-list-attributes");

    @InjectMock
    LambdaService lambdaService;

    @InjectMock
    RedshiftServerlessRuntime runtime;

    private CustomResourceProbe probe;

    @BeforeEach
    void stubRuntimes() {
        probe = CustomResourceProbe.stub(lambdaService, SERVICE_TOKEN, "list-attributes-probe");
        RedshiftServerlessRuntimeMocks.startWithoutDocker(runtime);
    }

    @Test
    void listAttributesReachOtherResourcesAsLists() {
        Stack created = stack.create(template(30));

        List<String> subnets = List.of(output(created, "SubnetA"), output(created, "SubnetB"));
        JsonNode received = probe.request("Create").path("ResourceProperties");
        assertEquals(mapper.createArrayNode(), received.path("LoadBalancerArns"));
        assertEquals(mapper.createArrayNode(), received.path("SecurityGroupIds"));
        assertEquals(mapper.valueToTree(List.of("userlog")), received.path("LogExports"));
        assertEquals(mapper.valueToTree(List.of(ROLE_A, ROLE_B)), received.path("IamRoles"));
        assertEquals(mapper.valueToTree(subnets), received.path("SubnetIds"));
        assertEquals(ROLE_A + "|" + ROLE_B, output(created, "JoinedRoles"));
        assertEquals(ROLE_B, output(created, "SecondRole"));

        String loadBalancer = output(created, "Alb");
        Set<String> balanced = stack.client(ElasticLoadBalancingV2Client.builder())
                .describeLoadBalancers(request -> request.loadBalancerArns(loadBalancer))
                .loadBalancers().getFirst().availabilityZones().stream()
                .map(AvailabilityZone::subnetId).collect(Collectors.toSet());
        assertEquals(Set.copyOf(subnets), balanced);

        // The listener forwards to the group by now, so an update of the group reads its load balancer.
        stack.update(template(20), "UPDATE_COMPLETE");

        assertEquals(mapper.valueToTree(List.of(loadBalancer)),
                probe.request("Update").path("ResourceProperties").path("LoadBalancerArns"));
    }

    @Test
    void listAttributesOfANetworkReachACustomResourceAsLists() {
        Stack created = stack.create("""
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.71.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.71.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "Endpoint": {"Type": "AWS::EC2::VPCEndpoint", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "VpcEndpointType": "Interface", "SubnetIds": [{"Ref": "Subnet"}],
                    "ServiceName": "com.amazonaws.us-east-1.ecr.api"}},
                  "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                    "GroupDescription": "workgroup", "VpcId": {"Ref": "Vpc"}}},
                  "Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "Protocol": "HTTP", "Port": 80}},
                  "Ns": {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {"NamespaceName": "%1$s"}},
                  "Wg": {"Type": "AWS::RedshiftServerless::Workgroup", "Properties": {
                    "WorkgroupName": "%1$s", "NamespaceName": {"Ref": "Ns"},
                    "SecurityGroupIds": [{"Fn::GetAtt": ["Group", "GroupId"]}],
                    "ConfigParameters": [{"ParameterKey": "datestyle", "ParameterValue": "ISO, MDY"}]}},
                  "Probe": {"Type": "Custom::Probe", "Properties": {"ServiceToken": "%2$s",
                    "SecurityGroupIds": {"Fn::GetAtt": ["Wg", "Workgroup.SecurityGroupIds"]},
                    "ConfigParameters": {"Fn::GetAtt": ["Wg", "Workgroup.ConfigParameters"]},
                    "CidrBlockAssociations": {"Fn::GetAtt": ["Vpc", "CidrBlockAssociations"]},
                    "Ipv6CidrBlocks": {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]},
                    "DnsEntries": {"Fn::GetAtt": ["Endpoint", "DnsEntries"]}}}
                }, "Outputs": {
                  "Vpc": {"Value": {"Ref": "Vpc"}},
                  "Group": {"Value": {"Fn::GetAtt": ["Group", "GroupId"]}},
                  "NoBalancer": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Tg", "LoadBalancerArns"]}]}}
                }}
                """.formatted(stack.name(), SERVICE_TOKEN));

        JsonNode received = probe.request("Create").path("ResourceProperties");
        String vpcId = output(created, "Vpc");
        List<String> associations = stack.client(Ec2Client.builder()).describeVpcs(request -> request.vpcIds(vpcId))
                .vpcs().getFirst().cidrBlockAssociationSet().stream()
                .map(VpcCidrBlockAssociation::associationId).toList();
        assertEquals(mapper.valueToTree(List.of(output(created, "Group"))), received.path("SecurityGroupIds"));
        assertEquals("ISO, MDY", received.path("ConfigParameters").path(0).path("ParameterValue").asString());
        assertEquals(mapper.valueToTree(associations), received.path("CidrBlockAssociations"));
        assertEquals(mapper.createArrayNode(), received.path("Ipv6CidrBlocks"));
        assertTrue(received.path("DnsEntries").isArray(), received::toString);
        assertEquals(3, received.path("DnsEntries").size(), received::toString);
        assertEquals("", output(created, "NoBalancer"));
    }

    @Test
    void aListAttributeIsNoStackOutput() {
        Stack refused = stack.create("""
                {"Resources": {
                  "Ns": {"Type": "AWS::RedshiftServerless::Namespace",
                    "Properties": {"NamespaceName": "%s", "IamRoles": ["%s"]}}
                }, "Outputs": {"Roles": {"Value": {"Fn::GetAtt": ["Ns", "Namespace.IamRoles"]}}}}
                """.formatted(stack.name(), ROLE_A), "ROLLBACK_COMPLETE");

        assertEquals("Template format error: Every Value member must be a string.", refused.stackStatusReason());
    }

    private String template(int healthCheckInterval) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.95.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.95.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.95.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Ns": {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {"NamespaceName": "%1$s",
                    "IamRoles": ["%2$s", "%3$s"], "LogExports": ["userlog"]}},
                  "Wg": {"Type": "AWS::RedshiftServerless::Workgroup", "Properties": {"WorkgroupName": "%1$s",
                    "NamespaceName": {"Ref": "Ns"}, "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Alb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {"Scheme": "internal",
                    "Subnets": {"Fn::GetAtt": ["Wg", "Workgroup.SubnetIds"]}}},
                  "Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "Protocol": "HTTP", "Port": 80, "HealthCheckIntervalSeconds": %4$d}},
                  "Listener": {"Type": "AWS::ElasticLoadBalancingV2::Listener", "Properties": {
                    "LoadBalancerArn": {"Ref": "Alb"}, "Protocol": "HTTP", "Port": 80,
                    "DefaultActions": [{"Type": "forward", "TargetGroupArn": {"Ref": "Tg"}}]}},
                  "Probe": {"Type": "Custom::Probe", "Properties": {"ServiceToken": "%5$s",
                    "LoadBalancerArns": {"Fn::GetAtt": ["Tg", "LoadBalancerArns"]},
                    "SecurityGroupIds": {"Fn::GetAtt": ["Wg", "Workgroup.SecurityGroupIds"]},
                    "SubnetIds": {"Fn::GetAtt": ["Wg", "Workgroup.SubnetIds"]},
                    "IamRoles": {"Fn::GetAtt": ["Ns", "Namespace.IamRoles"]},
                    "LogExports": {"Fn::GetAtt": ["Ns", "Namespace.LogExports"]}}}
                }, "Outputs": {
                  "SubnetA": {"Value": {"Ref": "SubnetA"}},
                  "SubnetB": {"Value": {"Ref": "SubnetB"}},
                  "Alb": {"Value": {"Ref": "Alb"}},
                  "JoinedRoles": {"Value": {"Fn::Join": ["|", {"Fn::GetAtt": ["Ns", "Namespace.IamRoles"]}]}},
                  "SecondRole": {"Value": {"Fn::Select": [1, {"Fn::GetAtt": ["Ns", "Namespace.IamRoles"]}]}}
                }}
                """.formatted(stack.name(), ROLE_A, ROLE_B, healthCheckInterval, SERVICE_TOKEN);
    }
}
