package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Vpc;
import software.amazon.awssdk.services.ec2.model.VpcCidrBlockAssociation;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

/**
 * An attribute the resource's schema types as an array reaches a template as a list: a custom resource receives it as
 * a JSON array, {@code Fn::Join} joins its members and {@code Fn::Select} takes one of them.
 *
 * <p>The ServiceToken Lambda and the Redshift Serverless containers are replaced, so no Docker is needed.
 */
@QuarkusTest
class CloudFormationListAttributesIntegrationTest {

    private static final String SERVICE_TOKEN = "arn:aws:lambda:us-east-1:000000000000:function:list-probe";
    private static final String ROLE = "arn:aws:iam::000000000000:role/list-attributes-";

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.71.0.0/16"}},
                "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {
                  "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.71.1.0/24", "AvailabilityZone": "us-east-1a"}},
                "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {
                  "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.71.2.0/24", "AvailabilityZone": "us-east-1b"}},
                "Endpoint": {"Type": "AWS::EC2::VPCEndpoint", "Properties": {
                  "VpcId": {"Ref": "Vpc"}, "VpcEndpointType": "Interface", "SubnetIds": [{"Ref": "SubnetA"}],
                  "ServiceName": "com.amazonaws.us-east-1.ecr.api"}},
                "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                  "GroupDescription": "workgroup", "VpcId": {"Ref": "Vpc"}}},
                "Targets": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "Properties": {
                  "VpcId": {"Ref": "Vpc"}, "Protocol": "HTTP", "Port": 80}},
                "Namespace": {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {
                  "NamespaceName": "%1$s", "LogExports": ["userlog", "connectionlog"],
                  "IamRoles": ["%2$sone", "%2$stwo"]}},
                "Workgroup": {"Type": "AWS::RedshiftServerless::Workgroup", "Properties": {
                  "WorkgroupName": "%1$s", "NamespaceName": {"Ref": "Namespace"},
                  "SecurityGroupIds": [{"Fn::GetAtt": ["Group", "GroupId"]}],
                  "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}],
                  "ConfigParameters": [{"ParameterKey": "datestyle", "ParameterValue": "ISO, MDY"}]}},
                "Probe": {"Type": "Custom::Lists", "Properties": {
                  "ServiceToken": "%3$s",
                  "SubnetIds": {"Fn::GetAtt": ["Workgroup", "Workgroup.SubnetIds"]},
                  "SecurityGroupIds": {"Fn::GetAtt": ["Workgroup", "Workgroup.SecurityGroupIds"]},
                  "ConfigParameters": {"Fn::GetAtt": ["Workgroup", "Workgroup.ConfigParameters"]},
                  "IamRoles": {"Fn::GetAtt": ["Namespace", "Namespace.IamRoles"]},
                  "LogExports": {"Fn::GetAtt": ["Namespace", "Namespace.LogExports"]},
                  "LoadBalancerArns": {"Fn::GetAtt": ["Targets", "LoadBalancerArns"]},
                  "CidrBlockAssociations": {"Fn::GetAtt": ["Vpc", "CidrBlockAssociations"]},
                  "Ipv6CidrBlocks": {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]},
                  "DnsEntries": {"Fn::GetAtt": ["Endpoint", "DnsEntries"]}}}
              },
              "Outputs": {
                "Vpc": {"Value": {"Ref": "Vpc"}},
                "SubnetA": {"Value": {"Ref": "SubnetA"}},
                "SubnetB": {"Value": {"Ref": "SubnetB"}},
                "Group": {"Value": {"Fn::GetAtt": ["Group", "GroupId"]}},
                "Joined": {"Value": {"Fn::Join": [";", {"Fn::GetAtt": ["Workgroup", "Workgroup.SubnetIds"]}]}},
                "Second": {"Value": {"Fn::Select": [1, {"Fn::GetAtt": ["Namespace", "Namespace.LogExports"]}]}},
                "NoBalancer": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Targets", "LoadBalancerArns"]}]}}
              }
            }
            """;

    @InjectMock
    LambdaService lambdaService;

    @InjectMock
    RedshiftServerlessRuntime runtime;

    private final String stackName = "cfn-lists-" + Long.toString(System.nanoTime(), 36);
    private CustomResourceProbe probe;
    private CloudFormationClient cfn;
    private Ec2Client ec2;

    @BeforeEach
    void setUp() {
        probe = CustomResourceProbe.stub(lambdaService, SERVICE_TOKEN, "list-probe");
        when(runtime.generatePassword()).thenReturn("Generated123");
        when(runtime.start(any(String.class), any(String.class), any(String.class), any(String.class),
                any(String.class), any(String.class), any(Endpoint.class), anyBoolean(), any(), any()))
                .thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 55432));
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void cleanUp() {
        try {
            CfnStackWaits.deleteStack(cfn, stackName);
        } finally {
            cfn.close();
            ec2.close();
        }
    }

    @Test
    void anArrayAttributeReachesTheTemplateAsAList() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, TEMPLATE.formatted(stackName, ROLE, SERVICE_TOKEN),
                "CREATE_COMPLETE");
        Map<String, String> outputs = stack.outputs().stream()
                .collect(Collectors.toMap(Output::outputKey, Output::outputValue));
        JsonNode received = probe.request("Create").path("ResourceProperties");

        assertEquals(List.of(outputs.get("SubnetA"), outputs.get("SubnetB")), strings(received, "SubnetIds"));
        assertEquals(List.of(outputs.get("Group")), strings(received, "SecurityGroupIds"));
        assertEquals(List.of(ROLE + "one", ROLE + "two"), strings(received, "IamRoles"));
        assertEquals(List.of("userlog", "connectionlog"), strings(received, "LogExports"));
        assertEquals(List.of(), strings(received, "LoadBalancerArns"));
        assertEquals("ISO, MDY", received.path("ConfigParameters").path(0).path("ParameterValue").asString());
        Vpc vpc = ec2.describeVpcs(request -> request.vpcIds(outputs.get("Vpc"))).vpcs().getFirst();
        assertEquals(vpc.cidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::associationId).toList(),
                strings(received, "CidrBlockAssociations"));
        assertEquals(List.of(), strings(received, "Ipv6CidrBlocks"));
        assertEquals(3, strings(received, "DnsEntries").size(), received::toString);

        assertEquals(outputs.get("SubnetA") + ";" + outputs.get("SubnetB"), outputs.get("Joined"));
        assertEquals("connectionlog", outputs.get("Second"));
        assertEquals("", outputs.get("NoBalancer"));
    }

    private static List<String> strings(JsonNode properties, String name) {
        JsonNode list = properties.path(name);
        assertTrue(list.isArray(), () -> name + " is no list: " + properties);
        return list.valueStream().map(JsonNode::asString).toList();
    }
}
