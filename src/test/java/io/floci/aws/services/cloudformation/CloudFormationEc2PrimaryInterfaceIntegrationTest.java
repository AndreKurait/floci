package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@QuarkusTest
class CloudFormationEc2PrimaryInterfaceIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String AUTH = auth("test", REGION, "cloudformation");

    @Inject
    Ec2Service ec2;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void conditionalPrimaryInterfaceResolvesItsParameterAndReplacesAChangedSubnet() {
        List<Subnet> subnets = ec2.describeSubnets(REGION, List.of(), Map.of());
        String firstSubnet = subnets.get(1).getSubnetId();
        String secondSubnet = subnets.get(2).getSubnetId();
        String stack = create(template(firstSubnet, true));
        String previous = instanceId(stack);
        assertEquals(firstSubnet, instance(previous).getSubnetId());

        cfn("UpdateStack", stack).header("Authorization", AUTH)
                .formParam("TemplateBody", template(secondSubnet, true))
                .formParam("Parameters.member.1.ParameterKey", "Subnet")
                .formParam("Parameters.member.1.ParameterValue", secondSubnet)
                .when().post("/").then().statusCode(200);
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
        String current = instanceId(stack);
        assertNotEquals(previous, current);
        assertEquals(secondSubnet, instance(current).getSubnetId());
        assertEquals("terminated", instance(previous).getState().getName());
    }

    @Test
    void noValueRemovesTheInterfaceAndKeepsAnInstanceLevelSubnetValid() {
        String subnet = ec2.describeSubnets(REGION, List.of(), Map.of()).get(1).getSubnetId();
        String stack = create(template(subnet, false));

        assertEquals(subnet, instance(instanceId(stack)).getSubnetId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"NetworkInterfaces\":{\"Ref\":\"AWS::NoValue\"}"})
    void removingThePrimaryInterfaceReplacesTheInstance(String removedInterface) {
        String subnet = ec2.describeSubnets(REGION, List.of(), Map.of()).get(1).getSubnetId();
        String stack = create(template(subnet, true));
        String previous = instanceId(stack);

        cfn("UpdateStack", stack).header("Authorization", AUTH).formParam("TemplateBody", """
                {"Resources":{"Server":{"Type":"AWS::EC2::Instance","Properties":{
                  "ImageId":"ami-12345678"%s
                }}},
                 "Outputs":{"InstanceId":{"Value":{"Ref":"Server"}}}}
                """.formatted(removedInterface)).when().post("/").then().statusCode(200);

        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
        assertNotEquals(previous, instanceId(stack));
        assertEquals("terminated", instance(previous).getState().getName());
    }

    @Test
    void primaryInterfaceGroupsApplyInTheirVpcAndReplaceOnAParameterChange() {
        String body = """
                {"Parameters":{"Group":{"Type":"String","Default":"A"}},
                 "Conditions":{"UseA":{"Fn::Equals":[{"Ref":"Group"},"A"]}},
                 "Resources":{
                   "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.226.0.0/16"}},
                   "Subnet":{"Type":"AWS::EC2::Subnet","Properties":{
                     "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.226.1.0/24"}},
                   "GroupA":{"Type":"AWS::EC2::SecurityGroup","Properties":{
                     "VpcId":{"Ref":"Vpc"},"GroupDescription":"first primary interface group"}},
                   "GroupB":{"Type":"AWS::EC2::SecurityGroup","Properties":{
                     "VpcId":{"Ref":"Vpc"},"GroupDescription":"replacement primary interface group"}},
                   "Server":{"Type":"AWS::EC2::Instance","Properties":{
                     "ImageId":"ami-12345678","NetworkInterfaces":[{
                       "DeviceIndex":0,"SubnetId":{"Ref":"Subnet"},"AssociatePublicIpAddress":false,
                       "GroupSet":[{"Fn::If":["UseA",{"Ref":"GroupA"},{"Ref":"GroupB"}]}]
                     }]}}
                 },
                 "Outputs":{"InstanceId":{"Value":{"Ref":"Server"}},
                            "GroupA":{"Value":{"Ref":"GroupA"}},"GroupB":{"Value":{"Ref":"GroupB"}},
                            "VpcId":{"Value":{"Ref":"Vpc"}}}}
                """;
        String stack = create(body);
        Map<String, String> outputs = outputs(stack);
        String previous = instanceId(stack);
        assertEquals(outputs.get("VpcId"), instance(previous).getVpcId());
        assertEquals(List.of(outputs.get("GroupA")), instance(previous).getSecurityGroups().stream()
                .map(group -> group.getGroupId()).toList());

        cfn("UpdateStack", stack).header("Authorization", AUTH).formParam("TemplateBody", body)
                .formParam("Parameters.member.1.ParameterKey", "Group")
                .formParam("Parameters.member.1.ParameterValue", "B")
                .when().post("/").then().statusCode(200);

        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
        String current = instanceId(stack);
        assertNotEquals(previous, current);
        assertEquals(List.of(outputs.get("GroupB")), instance(current).getSecurityGroups().stream()
                .map(group -> group.getGroupId()).toList());
        assertEquals(outputs.get("VpcId"), instance(current).getVpcId());
        assertEquals("terminated", instance(previous).getState().getName());
    }

    @Test
    void mixedSubnetDeclarationFailsWithoutCreatingAnInstance() {
        String subnet = ec2.describeSubnets(REGION, List.of(), Map.of()).getFirst().getSubnetId();
        List<String> before = instanceIds();
        String stack = create("""
                {"Resources":{"Server":{"Type":"AWS::EC2::Instance","Properties":{
                  "ImageId":"ami-12345678","SubnetId":"%1$s",
                  "NetworkInterfaces":[{"DeviceIndex":0,"SubnetId":"%1$s"}]
                }}}}
                """.formatted(subnet), "ROLLBACK_COMPLETE");

        assertEquals(before, instanceIds());
        assertEquals("Network interfaces and an instance-level subnet ID may not be specified on the same request",
                CfnStackWaits.failedResourceReason(stack, AUTH));
    }

    /** RunInstances places a launch that gives no interface of its own on its launch template's primary one. */
    @ParameterizedTest
    @ValueSource(strings = {"", ",\"Version\":\"$Default\"", ",\"Version\":\"$Latest\"", ",\"Version\":\"1\"",
            ",\"Version\":{\"Fn::GetAtt\":[\"Template\",\"LatestVersionNumber\"]}"})
    void anInstanceIsPlacedOnItsLaunchTemplatesInterface(String version) {
        String stack = create(onTemplate("""
                {"DeviceIndex":0,"SubnetId":{"Ref":"Subnet"},"Groups":[{"Ref":"Group"}],
                 "AssociatePublicIpAddress":false,"PrivateIpAddress":"10.227.1.20"}""", version, ""));

        Instance placed = instance(instanceId(stack));
        assertEquals(outputs(stack).get("Subnet"), placed.getSubnetId());
        assertEquals("10.227.1.20", placed.getPrivateIpAddress());
        assertEquals(List.of(outputs(stack).get("Group")), placed.getSecurityGroups().stream()
                .map(group -> group.getGroupId()).toList());
    }

    /** An interface that exists already is the instance's own, whether its template or the instance names it. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInstanceRunsOnTheExistingInterfaceItIsGiven(boolean byTemplate) {
        String given = "{\"DeviceIndex\":0,\"NetworkInterfaceId\":{\"Ref\":\"Card\"}}";
        String stack = create(onTemplate(byTemplate ? given : "", "", byTemplate ? ""
                : ",\"NetworkInterfaces\":[" + given + "]"));

        Instance placed = instance(instanceId(stack));
        assertEquals(List.of(outputs(stack).get("Card")), placed.getNetworkInterfaces().stream()
                .map(attached -> attached.getNetworkInterfaceId()).toList());
        assertEquals(outputs(stack).get("Subnet"), placed.getSubnetId());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "SubnetId":{"Ref":"Subnet"}      | subnet ID
            "PrivateIpAddress":"10.227.1.21" | private IP address
            """)
    void anInstancePlacedBesideItsLaunchTemplatesInterfaceIsRefused(String property, String named) {
        List<String> before = instanceIds();
        String stack = create(onTemplate("{\"DeviceIndex\":0,\"SubnetId\":{\"Ref\":\"Subnet\"}}", "", "," + property),
                "ROLLBACK_COMPLETE");

        assertEquals(before, instanceIds());
        assertEquals("Network interfaces and an instance-level " + named + " may not be specified on the same request",
                CfnStackWaits.failedResourceReason(stack, AUTH));
    }

    /** A stack whose instance names a launch template with {@code networkInterface}, at {@code version} of it. */
    private static String onTemplate(String networkInterface, String version, String properties) {
        return """
                {"Resources":{
                   "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.227.0.0/16"}},
                   "Subnet":{"Type":"AWS::EC2::Subnet","Properties":{
                     "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.227.1.0/24"}},
                   "Group":{"Type":"AWS::EC2::SecurityGroup","Properties":{
                     "VpcId":{"Ref":"Vpc"},"GroupDescription":"the launch template's"}},
                   "Card":{"Type":"AWS::EC2::NetworkInterface","Properties":{"SubnetId":{"Ref":"Subnet"}}},
                   "Template":{"Type":"AWS::EC2::LaunchTemplate","Properties":{"LaunchTemplateData":{
                     "ImageId":"ami-12345678","InstanceType":"t3.micro","NetworkInterfaces":[%s]}}},
                   "Server":{"Type":"AWS::EC2::Instance","Properties":{
                     "LaunchTemplate":{"LaunchTemplateId":{"Ref":"Template"}%s}%s}}
                 },
                 "Outputs":{"InstanceId":{"Value":{"Ref":"Server"}},"Subnet":{"Value":{"Ref":"Subnet"}},
                            "Group":{"Value":{"Fn::GetAtt":["Group","GroupId"]}},"Card":{"Value":{"Ref":"Card"}}}}
                """.formatted(networkInterface, version, properties);
    }

    private String create(String template) {
        return create(template, "CREATE_COMPLETE");
    }

    private String create(String template, String expectedStatus) {
        String stack = "primary-interface-" + Long.toString(System.nanoTime(), 36);
        cfn("CreateStack", stack).header("Authorization", AUTH).formParam("TemplateBody", template)
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> {
            cfn("DeleteStack", stack).header("Authorization", AUTH).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack, AUTH);
        });
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack, AUTH);
        assertEquals(expectedStatus, state.status(), state.reason());
        return stack;
    }

    private String instanceId(String stack) {
        return outputs(stack).get("InstanceId");
    }

    private Map<String, String> outputs(String stack) {
        String xml = cfn("DescribeStacks", stack).header("Authorization", AUTH)
                .when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
    }

    private Instance instance(String id) {
        return ec2.describeInstances(REGION, List.of(id), Map.of()).getFirst().getInstances().getFirst();
    }

    private List<String> instanceIds() {
        return ec2.describeInstances(REGION, List.of(), Map.of()).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .map(Instance::getInstanceId).sorted().toList();
    }

    private static String template(String subnet, boolean useInterface) {
        return """
                {"Parameters":{"Subnet":{"Type":"String","Default":"%s"},
                               "Pinned":{"Type":"String","Default":"%s"}},
                 "Conditions":{"UseInterface":{"Fn::Equals":[{"Ref":"Pinned"},"true"]},
                               "Unused":{"Fn::Equals":["yes","no"]}},
                 "Resources":{"Server":{"Type":"AWS::EC2::Instance","Properties":{
                   "ImageId":"ami-12345678","InstanceType":"t3.micro",
                   "SubnetId":{"Fn::If":["UseInterface",{"Ref":"AWS::NoValue"},{"Ref":"Subnet"}]},
                   "NetworkInterfaces":{"Fn::If":["UseInterface",[
                     {"DeviceIndex":0,"SubnetId":{"Ref":"Subnet"},"AssociatePublicIpAddress":false},
                     {"Fn::If":["Unused",{"DeviceIndex":1},{"Ref":"AWS::NoValue"}]}
                   ],{"Ref":"AWS::NoValue"}]}
                 }}},
                 "Outputs":{"InstanceId":{"Value":{"Ref":"Server"}}}}
                """.formatted(subnet, useInterface);
    }
}
