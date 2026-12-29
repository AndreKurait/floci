package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The describe actions answer in pages of {@code MaxResults}, go on with {@code NextToken}, and refuse a page size
 * outside their range, a token they didn't issue and, where AWS does, a list of IDs with {@code MaxResults}.
 */
@QuarkusTest
class Ec2DescribePageIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726900000000L);
    private static final int MADE = 6;

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    @ParameterizedTest
    @CsvSource({
            "DescribeImages,imagesSet.item.imageId",
            "DescribeInternetGateways,internetGatewaySet.item.internetGatewayId",
            "DescribeLaunchTemplates,launchTemplates.item.launchTemplateId",
            "DescribeNatGateways,natGatewaySet.item.natGatewayId",
            "DescribeNetworkAcls,networkAclSet.item.networkAclId",
            "DescribeRouteTables,routeTableSet.item.routeTableId",
            "DescribeSecurityGroupRules,securityGroupRuleSet.item.securityGroupRuleId",
            "DescribeSecurityGroups,securityGroupInfo.item.groupId",
            "DescribeSnapshots,snapshotSet.item.snapshotId",
            "DescribeSubnets,subnetSet.item.subnetId",
            "DescribeVpcEndpoints,vpcEndpointSet.item.vpcEndpointId",
            "DescribeVpcs,vpcSet.item.vpcId"
    })
    void aTaggedListComesInPages(String action, String ids) {
        List<String> made = make(action);
        tag(made);
        assertPages(action, ids, made, "Filter.1.Name", "tag:paged", "Filter.1.Value.1", "yes");
    }

    /** DescribeInstanceStatus has no tag filter; the account's instances are the ones made here. */
    @Test
    void theStatusOfInstancesComesInPages() {
        String made = "RunInstancesResponse.instancesSet.item.instanceId";
        assertPages("DescribeInstanceStatus", "instanceStatusSet.item.instanceId",
                ec2(account, "RunInstances", "ImageId", "ami-0abcdef1234567890", "InstanceType", "t3.micro",
                        "MinCount", Integer.toString(MADE), "MaxCount", Integer.toString(MADE)).getList(made));
    }

    /** The answers AWS gives: Value (n), the name of the parameter and the wording differ per action. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeVpcs|4|InvalidParameterValue|Value ( 4 ) for parameter MaxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeVpcs|1001|InvalidParameterValue|Value ( 1001 ) for parameter MaxResults is invalid. "
                    + "Expecting a value smaller than or equal to 1000.",
            "DescribeSubnets|1001|InvalidParameterValue|Value ( 1001 ) for parameter MaxResults is invalid. "
                    + "Expecting a value smaller than or equal to 1000.",
            "DescribeInternetGateways|4|InvalidParameterValue|Value ( 4 ) for parameter MaxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeInternetGateways|1001|InvalidParameterValue|Value ( 1001 ) for parameter MaxResults is invalid. "
                    + "Expecting a value smaller than or equal to 1000.",
            "DescribeRouteTables|4|InvalidParameterValue|Value ( 4 ) for parameter MaxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeRouteTables|101|InvalidParameterValue|Value ( 101 ) for parameter MaxResults is invalid. "
                    + "Expecting a value smaller than or equal to 100.",
            "DescribeSecurityGroups|1001|InvalidParameterValue|Value ( 1001 ) for parameter maxResults is invalid. "
                    + "Expecting a value smaller than 1000.",
            "DescribeSecurityGroupRules|4|InvalidParameterValue|Value ( 4 ) for parameter maxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeNatGateways|1001|InvalidParameter|1 validation error detected: Value '1001' at 'maxResults' "
                    + "failed to satisfy constraint: Member must have value less than or equal to 1000",
            "DescribeLaunchTemplates|201|InvalidParameterValue|Maximum results allowed are between 1 and 200",
            "DescribeVpcs|abc|InvalidParameterValue|Invalid integer value abc"
    }, quoteCharacter = '"')
    void aPageSizeOutsideTheRangeIsRefused(String action, String size, String code, String message) {
        assertRefused(action, "MaxResults=" + size, code, message);
    }

    /** AWS documents the lower limit of the two, and of DescribeNetworkAcls both, without the answer's wording. */
    @ParameterizedTest
    @CsvSource({"DescribeInstanceStatus,4", "DescribeSnapshots,4", "DescribeNetworkAcls,4", "DescribeNetworkAcls,1001"})
    void aDocumentedLimitIsKept(String action, String size) {
        QueryRequests.request(account, "ec2", action).formParam("MaxResults", size).post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @ParameterizedTest
    @CsvSource({"DescribeImages,1001", "DescribeInstanceStatus,1001", "DescribeSnapshots,1001",
            "DescribeVpcEndpoints,1001", "DescribeVpcEndpoints,1", "DescribeImages,0", "DescribeVpcEndpoints,0"})
    void aPageSizeWithoutAKnownLimitIsTaken(String action, String size) {
        ec2(account, action, "MaxResults", size);
    }

    /** The refusal comes before the ID is looked up: none of these exists. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeInstanceStatus|InstanceId.1=i-12345678|"
                    + "The parameter instanceIdsSet cannot be used with the parameter maxResults",
            "DescribeRouteTables|RouteTableId.1=rtb-0123456789abcdef0|"
                    + "The parameter RouteTableIds cannot be used with the parameter MaxResults",
            "DescribeSecurityGroups|GroupId.1=sg-0123456789abcdef0|"
                    + "The parameter securityGroupIdSet cannot be used with the parameter maxResults",
            "DescribeSubnets|SubnetId.1=subnet-0123456789abcdef0|"
                    + "The parameter SubnetIds cannot be used with the parameter MaxResults",
            "DescribeVpcs|VpcId.1=vpc-0123456789abcdef0|"
                    + "The parameter VpcIds cannot be used with the parameter MaxResults"
    })
    void idsWithMaxResultsAreRefused(String action, String ids, String message) {
        assertRefused(action, ids + "&MaxResults=5", "InvalidParameterCombination", message);
    }

    /** AWS answers DescribeLaunchTemplates for an ID with {@code MaxResults}. */
    @Test
    void aLaunchTemplateIsDescribedByItsIdWithMaxResults() {
        String id = make("DescribeLaunchTemplates").getFirst();
        XmlPath answer = ec2(account, "DescribeLaunchTemplates", "LaunchTemplateId.1", id, "MaxResults", "1");
        assertEquals(List.of(id), listed(answer, "DescribeLaunchTemplates", "launchTemplates.item.launchTemplateId"));
        assertEquals("", token(answer, "DescribeLaunchTemplates"));
    }

    /** AWS isn't known to refuse it. */
    @Test
    void aSnapshotIsDescribedByItsIdWithMaxResults() {
        String id = make("DescribeSnapshots").getFirst();
        assertEquals(List.of(id), listed(ec2(account, "DescribeSnapshots", "SnapshotId.1", id, "MaxResults", "5"),
                "DescribeSnapshots", "snapshotSet.item.snapshotId"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeInternetGateways", "DescribeSecurityGroups", "DescribeSubnets", "DescribeVpcs"})
    void aTokenTheActionDidNotIssueIsRefused(String action) {
        String message = "Value ( %s ) for parameter NextToken is invalid. The token is invalid.";
        assertRefused(action, "MaxResults=5&NextToken=garbage", "InvalidParameterValue", message.formatted("garbage"));

        tag(make("DescribeNetworkAcls"));
        String other = ec2(account, "DescribeNetworkAcls", "MaxResults", "5")
                .getString("DescribeNetworkAclsResponse.nextToken");
        assertFalse(other.isEmpty());
        assertRefused(action, "MaxResults=5&NextToken=" + other, "InvalidParameterValue", message.formatted(other));
    }

    @Test
    void aLaunchTemplateTokenThatWasNotIssuedIsRefused() {
        assertRefused("DescribeLaunchTemplates", "MaxResults=2&NextToken=garbage", "InvalidPaginationToken",
                "Invalid pagination token specified in the request.");
    }

    /** A dry run is answered for a page size outside the range, not for one that isn't an integer. */
    @ParameterizedTest
    @ValueSource(strings = {"DescribeNatGateways", "DescribeRouteTables", "DescribeVpcs"})
    void aDryRunReadsMaxResultsFirst(String action) {
        Ec2QueryCalls.dryRun(account, action, "MaxResults=3").then().statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        Ec2QueryCalls.dryRun(account, action, "MaxResults=abc").then().statusCode(400)
                .body("Response.Errors.Error.Message", equalTo("Invalid integer value abc"));
    }

    private void assertPages(String action, String ids, List<String> made, String... filter) {
        List<String> inOrder = made.stream().sorted().toList();
        assertEquals(MADE, inOrder.size());

        XmlPath whole = ec2(account, action, filter);
        assertEquals(inOrder, listed(whole, action, ids).stream().sorted().toList());
        assertEquals("", token(whole, action));

        XmlPath first = ec2(account, action, with(filter, "MaxResults", "5"));
        assertEquals(inOrder.subList(0, 5), listed(first, action, ids));
        String token = token(first, action);
        assertFalse(token.isEmpty(), "a first page of 5 of 6 has a token");

        XmlPath last = ec2(account, action, with(filter, "MaxResults", "5", "NextToken", token));
        assertEquals(inOrder.subList(5, MADE), listed(last, action, ids));
        assertEquals("", token(last, action));

        XmlPath rest = ec2(account, action, with(filter, "NextToken", token));
        assertEquals(inOrder.subList(5, MADE), listed(rest, action, ids));

        XmlPath full = ec2(account, action, with(filter, "MaxResults", Integer.toString(MADE)));
        assertEquals(inOrder, listed(full, action, ids));
        assertEquals("", token(full, action));
    }

    private void assertRefused(String action, String query, String code, String message) {
        QueryRequests.request(account, "ec2", action).formParams(params(query)).post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(code))
                .body("Response.Errors.Error.Message", equalTo(message));
    }

    private static List<String> listed(XmlPath answer, String action, String ids) {
        return answer.getList(action + "Response." + ids);
    }

    private static String token(XmlPath answer, String action) {
        return answer.getString(action + "Response.nextToken");
    }

    private static String[] with(String[] params, String... more) {
        return Stream.concat(Stream.of(params), Stream.of(more)).toArray(String[]::new);
    }

    private void tag(List<String> ids) {
        List<String> params = new ArrayList<>(List.of("Tag.1.Key", "paged", "Tag.1.Value", "yes"));
        for (int i = 0; i < ids.size(); i++) {
            params.addAll(List.of("ResourceId." + (i + 1), ids.get(i)));
        }
        ec2(account, "CreateTags", params.toArray(String[]::new));
    }

    /** Six of what {@code describe} lists. */
    private List<String> make(String describe) {
        return switch (describe) {
            case "DescribeImages" -> {
                String instance = ec2(account, "RunInstances", "ImageId", "ami-0abcdef1234567890", "InstanceType",
                        "t3.micro", "MinCount", "1", "MaxCount", "1")
                        .getString("RunInstancesResponse.instancesSet.item.instanceId");
                yield six("CreateImage", "imageId", i -> new String[] {"InstanceId", instance, "Name", "paged-" + i});
            }
            case "DescribeInternetGateways" -> six("CreateInternetGateway", "internetGateway.internetGatewayId",
                    i -> new String[0]);
            case "DescribeLaunchTemplates" -> six("CreateLaunchTemplate", "launchTemplate.launchTemplateId",
                    i -> new String[] {"LaunchTemplateName", "paged-" + i, "LaunchTemplateData.InstanceType",
                            "t3.micro"});
            case "DescribeNatGateways" -> {
                String subnet = ec2(account, "CreateSubnet", "VpcId", vpc(), "CidrBlock", "10.0.1.0/24")
                        .getString("CreateSubnetResponse.subnet.subnetId");
                yield six("CreateNatGateway", "natGateway.natGatewayId",
                        i -> new String[] {"SubnetId", subnet, "ConnectivityType", "private"});
            }
            case "DescribeNetworkAcls" -> inVpc("CreateNetworkAcl", "networkAcl.networkAclId", i -> new String[0]);
            case "DescribeRouteTables" -> inVpc("CreateRouteTable", "routeTable.routeTableId", i -> new String[0]);
            case "DescribeSecurityGroupRules" -> {
                String group = ec2(account, "CreateSecurityGroup", "GroupName", "paged", "GroupDescription", "paged",
                        "VpcId", vpc()).getString("CreateSecurityGroupResponse.groupId");
                yield six("AuthorizeSecurityGroupIngress", "securityGroupRuleSet.item.securityGroupRuleId",
                        i -> new String[] {"GroupId", group, "IpPermissions.1.IpProtocol", "tcp",
                                "IpPermissions.1.FromPort", "44" + i, "IpPermissions.1.ToPort", "44" + i,
                                "IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/16"});
            }
            case "DescribeSecurityGroups" -> inVpc("CreateSecurityGroup", "groupId",
                    i -> new String[] {"GroupName", "paged-" + i, "GroupDescription", "paged"});
            case "DescribeSnapshots" -> {
                String volume = ec2(account, "CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "1",
                        "VolumeType", "gp3").getString("CreateVolumeResponse.volumeId");
                yield six("CreateSnapshot", "snapshotId", i -> new String[] {"VolumeId", volume});
            }
            case "DescribeSubnets" -> inVpc("CreateSubnet", "subnet.subnetId",
                    i -> new String[] {"CidrBlock", "10.0." + i + ".0/24"});
            case "DescribeVpcEndpoints" -> {
                List<String> services = List.of("sqs", "sns", "logs", "kms", "ssm", "sts");
                yield inVpc("CreateVpcEndpoint", "vpcEndpoint.vpcEndpointId", i -> new String[] {"ServiceName",
                        "com.amazonaws.us-east-1." + services.get(i), "VpcEndpointType", "Interface"});
            }
            case "DescribeVpcs" -> six("CreateVpc", "vpc.vpcId",
                    i -> new String[] {"CidrBlock", "10." + i + ".0.0/16"});
            default -> throw new IllegalArgumentException(describe);
        };
    }

    private List<String> inVpc(String create, String id, IntFunction<String[]> params) {
        String vpc = vpc();
        return six(create, id, i -> with(params.apply(i), "VpcId", vpc));
    }

    private String vpc() {
        return ec2(account, "CreateVpc", "CidrBlock", "10.0.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
    }

    private List<String> six(String create, String id, IntFunction<String[]> params) {
        return IntStream.range(0, MADE)
                .mapToObj(i -> ec2(account, create, params.apply(i)).getString(create + "Response." + id)).toList();
    }
}
