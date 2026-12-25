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
import software.amazon.awssdk.services.ec2.model.ActiveInstance;
import software.amazon.awssdk.services.ec2.model.FleetData;
import software.amazon.awssdk.services.ec2.model.FleetStateCode;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An EC2 Fleet in a stack, and what its caller needs for it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2FleetIntegrationTest extends CloudFormationEnforcementFixture {

    /** A resource made after the fleet that a caller without a right to SNS is refused. */
    private static final String REFUSED = """
            ,"Refused":{"Type":"AWS::SNS::Topic","DependsOn":"Fleet"}""";
    private static final String SMALL = """
            "Context":"small","TargetCapacitySpecification":{"TotalTargetCapacity":1,
              "DefaultTargetCapacityType":"spot"}""";
    private static final String LARGE = """
            "Context":"large","ExcessCapacityTerminationPolicy":"no-termination",
            "TargetCapacitySpecification":{"TotalTargetCapacity":2,"DefaultTargetCapacityType":"spot"}""";

    private Ec2Client ec2;

    @BeforeEach
    void client() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    /** The instances use a security group of the stack, which can be deleted only once they have ended. */
    private static String template(String fleet, String type, String more) {
        return """
                {"Resources":{
                  "Group":{"Type":"AWS::EC2::SecurityGroup","Properties":{"GroupDescription":"fleet"}},
                  "Template":{"Type":"AWS::EC2::LaunchTemplate","Properties":{"LaunchTemplateData":{
                    "ImageId":"ami-12345678","InstanceType":"t3.micro",
                    "SecurityGroupIds":[{"Fn::GetAtt":["Group","GroupId"]}]}}},
                  "Fleet":{"Type":"AWS::EC2::EC2Fleet","Properties":{%s,
                    "LaunchTemplateConfigs":[{"LaunchTemplateSpecification":{"LaunchTemplateId":{"Ref":"Template"},
                      "Version":{"Fn::GetAtt":["Template","LatestVersionNumber"]}},
                      "Overrides":[{"InstanceType":"%s","AvailabilityZone":"us-east-1a"}]}],
                    "TagSpecifications":[{"ResourceType":"fleet","Tags":[{"Key":"team","Value":"blue"}]}]}}%s},
                 "Outputs":{"Ref":{"Value":{"Ref":"Fleet"}},"Id":{"Value":{"Fn::GetAtt":["Fleet","FleetId"]}}}}"""
                .formatted(fleet, type, more);
    }

    @Test
    void aFleetChangesItsCapacityInPlaceAndEndsItsInstances() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("ec2:*"));
        deploy("CreateStack", caller, template(SMALL, "t3.small", ""), "CREATE_COMPLETE");
        String fleet = output("Ref");
        assertTrue(fleet.startsWith("fleet-"), fleet);
        assertEquals(fleet, output("Id"));
        FleetData made = awaitCapacity(fleet, 1);
        assertEquals("maintain", made.typeAsString());
        assertEquals(List.of(Tag.builder().key("team").value("blue").build()), made.tags());
        assertEquals("t3.small", instances(fleet).getFirst().instanceType());

        deploy("UpdateStack", caller, template(LARGE, "t3.small", REFUSED), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(fleet, output("Ref"));
        FleetData back = awaitCapacity(fleet, 1);
        assertEquals(1, back.targetCapacitySpecification().spotTargetCapacity());
        assertEquals("termination", back.excessCapacityTerminationPolicyAsString());
        assertEquals("small", back.context());

        deploy("UpdateStack", caller, template(LARGE, "t3.small", ""), "UPDATE_COMPLETE");
        assertEquals(fleet, output("Ref"));
        FleetData larger = awaitCapacity(fleet, 2);
        assertEquals("no-termination", larger.excessCapacityTerminationPolicyAsString());
        assertEquals("large", larger.context());

        List<String> replaced = ids(fleet);
        deploy("UpdateStack", caller, template(LARGE, "t3.nano", ""), "UPDATE_COMPLETE");
        String other = output("Ref");
        assertNotEquals(fleet, other);
        assertEnded(fleet, replaced);
        awaitCapacity(other, 2);
        assertEquals("t3.nano", instances(other).getFirst().instanceType());

        List<String> last = ids(other);
        deleteStack(caller);
        assertEnded(other, last);
        assertTrue(ec2.describeSecurityGroups(all -> { }).securityGroups().stream()
                .noneMatch(group -> "fleet".equals(group.description())));
    }

    @Test
    void anInstantFleetLaunchesWithTheStackAndEndsWithIt() {
        String instant = """
                "Type":"instant","TargetCapacitySpecification":{"TotalTargetCapacity":2}""";
        deploy("CreateStack", root, template(instant, "t3.small", ""), "CREATE_COMPLETE");
        String fleet = output("Ref");
        List<String> instances = ec2.describeFleets(r -> r.fleetIds(fleet)).fleets().getFirst().instances().stream()
                .flatMap(set -> set.instanceIds().stream()).toList();
        assertEquals(2, instances.size());

        // It launched as the stack's caller, who ends its instances too.
        cfn("DeleteStack", caller(STACKS_ONLY, allow("ec2:*"), statement("Deny", "ec2:TerminateInstances", "*")))
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: ec2:TerminateInstances"));
        deleteStack(root);
        assertEnded(fleet, instances);
    }

    /** The volumes and network interfaces an instant fleet launches have the stack's tags and are checked with them. */
    @Test
    void anInstantFleetTagsWhatItLaunches() {
        String instant = template("""
                "Type":"instant","TargetCapacitySpecification":{"TotalTargetCapacity":1}""", "t3.small", "");
        Map<String, String> caller = caller(STACKS_ONLY, """
                {"Effect":"Allow","Action":"ec2:*","NotResource":"arn:aws:ec2:*:*:volume/*"}""", """
                {"Effect":"Allow","Action":"ec2:*","Resource":"arn:aws:ec2:*:*:volume/*",
                "Condition":{"StringEquals":{"aws:RequestTag/team":"volume"}}}""");
        assertCreateRefused(caller, instant, "ec2:RunInstances", "volume/");
        deleteStack(root);

        deploy("CreateStack", caller, tagging(instant, "fleet", "volume", "network-interface"), "CREATE_COMPLETE");
        String fleet = output("Ref");
        String instance = ec2.describeFleets(r -> r.fleetIds(fleet)).fleets().getFirst().instances().getFirst()
                .instanceIds().getFirst();
        assertEquals(List.of(tag("volume")), ec2.describeVolumes(r -> r.filters(f -> f
                .name("attachment.instance-id").values(instance))).volumes().getFirst().tags());
        assertEquals(List.of(tag("network-interface")), ec2.describeNetworkInterfaces(r -> r.filters(f -> f
                .name("attachment.instance-id").values(instance))).networkInterfaces().getFirst().tagSet());
        deleteStack(root);

        // As CreateFleet refuses them for a fleet of another type.
        deploy("CreateStack", root, tagging(template(SMALL, "t3.small", ""), "volume"), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Tag specification resource type 'volume' is not valid"));
    }

    /** {@code template} with a tag for each of {@code types} of resource, its value the type, for the fleet's own. */
    private static String tagging(String template, String... types) {
        return template.replace("""
                {"ResourceType":"fleet","Tags":[{"Key":"team","Value":"blue"}]}""", Stream.of(types).map(type -> """
                {"ResourceType":"%s","Tags":[{"Key":"team","Value":"%s"}]}""".formatted(type, type))
                .collect(Collectors.joining(",")));
    }

    private static Tag tag(String value) {
        return Tag.builder().key("team").value(value).build();
    }

    @Test
    void aFleetIsRefusedALaunchItsCallerMayNotMake() {
        String denied = """
                {"Effect":"Deny","Action":"ec2:CreateFleet","Resource":"arn:aws:ec2:*:*:instance/*",
                "Condition":{"StringEquals":{"ec2:InstanceType":"t3.large"}}}""";
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*"), denied), template(SMALL, "t3.large", ""),
                "ec2:CreateFleet", "instance/");
        assertTrue(ec2.describeFleets(all -> { }).fleets().isEmpty());
    }

    @Test
    void aChangeAndADeleteNeedTheRequestsTheyMake() {
        deploy("CreateStack", root, template(SMALL, "t3.small", ""), "CREATE_COMPLETE");
        String fleet = output("Ref");
        awaitCapacity(fleet, 1);
        Map<String, String> caller = caller(STACKS_ONLY, allow("ec2:*"), statement("Deny", "ec2:ModifyFleet", "*"),
                statement("Deny", "ec2:TerminateInstances", "*"));
        deploy("UpdateStack", caller, template(LARGE, "t3.small", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: ec2:ModifyFleet"));
        assertEquals(1, awaitCapacity(fleet, 1).targetCapacitySpecification().totalTargetCapacity());

        cfn("DeleteStack", caller(STACKS_ONLY, allow("ec2:*"), statement("Deny", "ec2:DeleteFleets", "*")))
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: ec2:DeleteFleets"));
        assertEquals(1, awaitCapacity(fleet, 1).fulfilledCapacity());

        // The fleet's own role ends its instances, whatever its caller may do with them.
        List<String> instances = ids(fleet);
        deleteStack(caller);
        assertEnded(fleet, instances);
    }

    private String output(String key) {
        return cfn("DescribeStacks", root).when().post("/").then().statusCode(200).extract().xmlPath()
                .getString("**.find { it.OutputKey == '" + key + "' }.OutputValue");
    }

    private FleetData awaitCapacity(String fleet, double units) {
        await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> {
            FleetData now = ec2.describeFleets(r -> r.fleetIds(fleet)).fleets().getFirst();
            assertEquals(units, now.fulfilledCapacity());
            assertEquals(FleetStateCode.ACTIVE, now.fleetState());
        });
        return ec2.describeFleets(r -> r.fleetIds(fleet)).fleets().getFirst();
    }

    private List<ActiveInstance> instances(String fleet) {
        return ec2.describeFleetInstances(r -> r.fleetId(fleet)).activeInstances();
    }

    private List<String> ids(String fleet) {
        return instances(fleet).stream().map(ActiveInstance::instanceId).toList();
    }

    private void assertEnded(String fleet, List<String> instances) {
        assertEquals(FleetStateCode.DELETED, ec2.describeFleets(r -> r.fleetIds(fleet)).fleets().getFirst()
                .fleetState());
        assertTrue(ec2.describeInstances(r -> r.instanceIds(instances)).reservations().stream()
                .flatMap(reservation -> reservation.instances().stream())
                .allMatch(instance -> instance.state().name() == InstanceStateName.TERMINATED));
    }
}
