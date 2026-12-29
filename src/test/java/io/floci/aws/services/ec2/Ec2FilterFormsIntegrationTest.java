package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.testing.QueryRequests.request;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Filters as AWS's evaluation suite records them: names it takes, and what it refuses whatever the name. */
@QuarkusTest
class Ec2FilterFormsIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(415_800_000_000L);
    private static final String SUBNET_IDS = "DescribeSubnetsResponse.subnetSet.item.subnetId";

    private String account;
    private String vpc;
    private String subnet;

    @BeforeEach
    void aSubnetInAVpcOfItsOwn() {
        account = Long.toString(ACCOUNTS.incrementAndGet());
        vpc = ec2(account, "CreateVpc", "CidrBlock", "10.42.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        subnet = ec2(account, "CreateSubnet", "VpcId", vpc, "CidrBlock", "10.42.1.0/24")
                .getString("CreateSubnetResponse.subnet.subnetId");
    }

    @Test
    void aSubnetIsFoundByTheNamesOfItsMembers() {
        assertEquals(List.of(subnet), ec2(account, "DescribeSubnets", "Filter.1.Name", "vpcId", "Filter.1.Value.1", vpc,
                "Filter.2.Name", "mapPublicIpOnLaunch", "Filter.2.Value.1", "false").getList(SUBNET_IDS));
        assertEquals(List.of(), ec2(account, "DescribeSubnets", "Filter.1.Name", "vpcId", "Filter.1.Value.1", vpc,
                "Filter.2.Name", "mapPublicIpOnLaunch", "Filter.2.Value.1", "true").getList(SUBNET_IDS));
    }

    /** The filter the request leaves without a name would have narrowed the answer. */
    @ParameterizedTest
    @ValueSource(strings = {"DescribeVpcs", "DescribeInstances", "DescribeSubnets", "DescribeVolumes"})
    void aFilterWithoutANameIsRefused(String action) {
        assertRefused(action, Map.of("Filter.1.Value.1", vpc), "InvalidParameterValue", "The filter 'null' is invalid");
        assertRefused(action, Map.of("Filter.1.Name", "tag:team", "Filter.1.Value.1", "web", "Filter.2.Value.1", vpc),
                "InvalidParameterValue", "The filter 'null' is invalid");
    }

    @ParameterizedTest
    @CsvSource({"3", "7"})
    void aFilterAfterASkippedNumberCounts(int number) {
        assertEquals(List.of(), ec2(account, "DescribeSubnets", "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc,
                "Filter." + number + ".Name", "cidr-block", "Filter." + number + ".Value.1", "10.42.9.0/24")
                .getList(SUBNET_IDS));
    }

    @Test
    void aCallHasAtMost200FilterValues() {
        Map<String, String> asked = new LinkedHashMap<>(Map.of("Filter.1.Name", "vpc-id",
                "Filter.2.Name", "subnet-id", "Filter.2.Value.1", subnet));
        for (int i = 1; i <= 199; i++) {
            asked.put("Filter.1.Value." + i, i == 199 ? vpc : "vpc-%017x".formatted(i));
        }
        assertEquals(List.of(subnet), request(account, "ec2", "DescribeSubnets").formParams(asked).post("/")
                .then().statusCode(200).extract().xmlPath().getList(SUBNET_IDS));

        asked.put("Filter.1.Value.200", "vpc-%017x".formatted(200));
        assertRefused("DescribeSubnets", asked, "FilterLimitExceeded",
                "The maximum number of filter values specified on a single call is 200");
    }

    @Test
    void anInstanceOfAVpcHasNoGroupOfEc2Classic() {
        String group = ec2(account, "CreateSecurityGroup", "GroupName", "web", "GroupDescription", "web", "VpcId", vpc)
                .getString("CreateSecurityGroupResponse.groupId");
        String instance = ec2(account, "RunInstances", "ImageId", "ami-amazonlinux2023", "MinCount", "1", "MaxCount",
                "1", "SubnetId", subnet, "SecurityGroupId.1", group)
                .getString("RunInstancesResponse.instancesSet.item.instanceId");

        assertEquals(List.of(instance), instances("instance.group-id", group));
        assertEquals(List.of(), instances("group-id", group));
    }

    @Test
    void aFleetIsFoundByItsTag() {
        String template = ec2(account, "CreateLaunchTemplate", "LaunchTemplateName", "web",
                "LaunchTemplateData.ImageId", "ami-amazonlinux2023", "LaunchTemplateData.InstanceType", "t3.micro")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        String fleet = ec2(account, "CreateFleet", "Type", "maintain",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1",
                "TargetCapacitySpecification.TotalTargetCapacity", "0",
                "TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand",
                "TagSpecification.1.ResourceType", "fleet", "TagSpecification.1.Tag.1.Key", "team",
                "TagSpecification.1.Tag.1.Value", "web").getString("CreateFleetResponse.fleetId");

        assertEquals(List.of(fleet), fleets("tag:team", "web"));
        assertEquals(List.of(), fleets("tag:team", "data"));
        assertRefused("DescribeFleets", Map.of("Filter.1.Name", "tag-key", "Filter.1.Value.1", "team"),
                "InvalidParameterValue", "The filter 'tag-key' is invalid");
    }

    private List<String> instances(String filter, String value) {
        return ec2(account, "DescribeInstances", "Filter.1.Name", filter, "Filter.1.Value.1", value)
                .getList("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId");
    }

    private List<String> fleets(String filter, String value) {
        return ec2(account, "DescribeFleets", "Filter.1.Name", filter, "Filter.1.Value.1", value)
                .getList("DescribeFleetsResponse.fleetSet.item.fleetId");
    }

    private void assertRefused(String action, Map<String, String> asked, String code, String message) {
        XmlPath refused = request(account, "ec2", action).formParams(asked).post("/").then().statusCode(400)
                .extract().xmlPath();

        assertEquals(code, refused.getString("Response.Errors.Error.Code"));
        assertEquals(message, refused.getString("Response.Errors.Error.Message"));
    }
}
