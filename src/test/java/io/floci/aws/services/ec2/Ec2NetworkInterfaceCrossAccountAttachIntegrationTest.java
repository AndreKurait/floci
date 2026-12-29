package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Attaching a network interface owned by another account, as the EC2 API Reference documents it.
 *
 * <p>CreateNetworkInterfacePermission "Grants an AWS-authorized account permission to attach the
 * specified network interface to an instance in their account", and DeleteNetworkInterfacePermission
 * documents that "By default, you cannot delete the permission if the account for which you're
 * removing the permission has attached the network interface to an instance. However, you can force
 * delete the permission, regardless of any attachment." The attachment names the instance's account
 * in {@code instanceOwnerId} ("The AWS account ID of the owner of the instance"), which
 * DescribeNetworkInterfaces filters on as {@code attachment.instance-owner-id}.
 *
 * <p>Each test builds its own interface and instance under accounts no other test uses. Mock mode
 * (floci.services.ec2.mock=true in test application.yml) needs no Docker.
 */
@QuarkusTest
class Ec2NetworkInterfaceCrossAccountAttachIntegrationTest {

    @Inject Ec2Service service;

    private static final String OWNER = "000000003521";
    private static final String GRANTEE = "000000003522";
    private static final String STRANGER = "000000003523";

    private static final String INSTANCE_INTERFACES =
            "DescribeInstancesResponse.reservationSet.item.instancesSet.item.networkInterfaceSet.item";
    private static final String INTERFACE_IDS = "DescribeNetworkInterfacesResponse.networkInterfaceSet.item.networkInterfaceId";

    private static String auth(String account) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261118/us-east-1/ec2/aws4_request";
    }

    private static ValidatableResponse call(String account, String action, String... params) {
        RequestSpecification request = given()
                .formParam("Action", action)
                .header("Authorization", auth(account));
        for (int i = 0; i < params.length; i += 2) {
            request.formParam(params[i], params[i + 1]);
        }
        return request.when().post("/").then();
    }

    private static String defaultSubnet(String account) {
        String vpcId = call(account, "DescribeVpcs", "Filter.1.Name", "is-default", "Filter.1.Value.1", "true")
                .statusCode(200)
                .extract().path("DescribeVpcsResponse.vpcSet.item[0].vpcId");
        return call(account, "DescribeSubnets",
                "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpcId,
                "Filter.2.Name", "availability-zone", "Filter.2.Value.1", "us-east-1a")
                .statusCode(200)
                .extract().path("DescribeSubnetsResponse.subnetSet.item[0].subnetId");
    }

    /** The values at {@code path} as a list, also when the response holds one item or none. */
    private static List<String> values(ValidatableResponse response, String path) {
        return response.statusCode(200).extract().xmlPath().getList(path, String.class);
    }

    private static String ownersInterface() {
        return call(OWNER, "CreateNetworkInterface",
                "SubnetId", defaultSubnet(OWNER), "Description", "cross-account attach")
                .statusCode(200)
                .extract().path("CreateNetworkInterfaceResponse.networkInterface.networkInterfaceId");
    }

    /** A running instance of {@code account}: mock mode settles it on the first describe. */
    private static String runningInstance(String account) {
        String instanceId = call(account, "RunInstances",
                "ImageId", "ami-amazonlinux2023", "InstanceType", "t2.micro",
                "MinCount", "1", "MaxCount", "1", "SubnetId", defaultSubnet(account))
                .statusCode(200)
                .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        call(account, "DescribeInstances", "InstanceId.1", instanceId)
                .statusCode(200)
                .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceState.name",
                        equalTo("running"));
        return instanceId;
    }

    private static String grantInstanceAttach(String eni, String account) {
        return call(OWNER, "CreateNetworkInterfacePermission",
                "NetworkInterfaceId", eni, "AwsAccountId", account, "Permission", "INSTANCE-ATTACH")
                .statusCode(200)
                .extract().path("CreateNetworkInterfacePermissionResponse.interfacePermission"
                        + ".networkInterfacePermissionId");
    }

    private static String attach(String account, String eni, String instanceId) {
        return attach(account, eni, instanceId, "1");
    }

    private static String attach(String account, String eni, String instanceId, String deviceIndex) {
        return call(account, "AttachNetworkInterface",
                "NetworkInterfaceId", eni, "InstanceId", instanceId, "DeviceIndex", deviceIndex)
                .statusCode(200)
                .body("AttachNetworkInterfaceResponse.attachmentId", startsWith("eni-attach-"))
                .extract().path("AttachNetworkInterfaceResponse.attachmentId");
    }

    @Test
    void foreignInterfaceCarriesItsOwnersIpv6SubnetAndVpcMetadata() {
        ValidatableResponse vpc = call(OWNER, "CreateVpc", "CidrBlock", "10.117.0.0/16",
                "AmazonProvidedIpv6CidrBlock", "true").statusCode(200);
        String vpcId = vpc.extract().path("CreateVpcResponse.vpc.vpcId");
        String vpcBlock = vpc.extract().path("CreateVpcResponse.vpc.ipv6CidrBlockAssociationSet.item.ipv6CidrBlock");
        String subnetBlock = vpcBlock.replace("/56", "/64");
        String subnet = call(OWNER, "CreateSubnet", "VpcId", vpcId, "CidrBlock", "10.117.1.0/24",
                "Ipv6CidrBlock", subnetBlock).statusCode(200).extract().path("CreateSubnetResponse.subnet.subnetId");
        String eni = call(OWNER, "CreateNetworkInterface", "SubnetId", subnet, "Ipv6AddressCount", "1")
                .statusCode(200).extract().path("CreateNetworkInterfaceResponse.networkInterface.networkInterfaceId");
        grantInstanceAttach(eni, GRANTEE);
        String instance = runningInstance(GRANTEE);
        attach(GRANTEE, eni, instance);
        InstanceNetworkInterface device = device(instance, eni);
        assertEquals(1, device.getIpv6Addresses().size());
        assertEquals(List.of(subnetBlock), device.getSubnetIpv6CidrBlocks());
        assertEquals(List.of(vpcBlock), device.getVpcIpv6CidrBlocks());
        assertEquals(OWNER, device.getOwnerId());
    }

    /** The interface as the instance of the account it is lent to holds it. */
    private InstanceNetworkInterface device(String instanceId, String eni) {
        return service.findInstanceForAccount(GRANTEE, "us-east-1", instanceId).orElseThrow()
                .getNetworkInterfaces().stream().filter(value -> eni.equals(value.getNetworkInterfaceId()))
                .findFirst().orElseThrow();
    }

    private static List<String> tagValues(String account, String eni) {
        return values(call(account, "DescribeTags", "Filter.1.Name", "resource-id", "Filter.1.Value.1", eni),
                "DescribeTagsResponse.tagSet.item.value");
    }

    private static ValidatableResponse tag(String account, String eni, String value) {
        return call(account, "CreateTags", "ResourceId.1", eni, "Tag.1.Key", "team", "Tag.1.Value", value);
    }

    /**
     * "When you tag public or shared resources, the tags you assign are available only to your AWS account; no other
     * AWS account will have access to those tags" (Tag your Amazon EC2 resources, EC2 User Guide).
     */
    @Test
    void theTagsOfAnAccountGrantedInstanceAttachAreItsOwn() {
        String eni = ownersInterface();
        tag(OWNER, eni, "owner").statusCode(200);
        tag(GRANTEE, eni, "grantee").statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));

        String permission = grantInstanceAttach(eni, GRANTEE);
        tag(GRANTEE, eni, "grantee").statusCode(200);
        tag(STRANGER, eni, "stranger").statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));

        assertEquals(List.of("grantee"), tagValues(GRANTEE, eni));
        assertEquals(List.of("owner"), tagValues(OWNER, eni));
        assertEquals(List.of("owner"), values(call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni),
                "DescribeNetworkInterfacesResponse.networkInterfaceSet.item.tagSet.item.value"));

        call(GRANTEE, "DeleteTags", "ResourceId.1", eni, "Tag.1.Key", "team").statusCode(200);
        assertEquals(List.of(), tagValues(GRANTEE, eni));
        assertEquals(List.of("owner"), tagValues(OWNER, eni));

        call(GRANTEE, "CreateTags", "ResourceId.1", eni, "Tag.1.Key", "team", "Tag.1.Value", "again",
                "Tag.2.Key", "stage", "Tag.2.Value", "test").statusCode(200);
        call(OWNER, "DeleteNetworkInterfacePermission", "NetworkInterfacePermissionId", permission).statusCode(200);
        tag(GRANTEE, eni, "late").statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));
        call(GRANTEE, "DeleteTags", "ResourceId.1", eni, "Tag.1.Key", "stage").statusCode(200);
        assertEquals(List.of("again"), tagValues(GRANTEE, eni));

        call(OWNER, "DeleteNetworkInterface", "NetworkInterfaceId", eni).statusCode(200);
        assertEquals(List.of(), tagValues(GRANTEE, eni));
        assertEquals(List.of(), tagValues(OWNER, eni));
    }

    /** "If you delete a resource, any tags for the resource are also deleted", on the same page. */
    @Test
    void theTagsOfBothAccountsEndOnlyWithTheInterface() {
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        tag(OWNER, eni, "owner").statusCode(200);
        tag(GRANTEE, eni, "grantee").statusCode(200);
        String first = runningInstance(GRANTEE);
        attach(GRANTEE, eni, first);
        call(GRANTEE, "TerminateInstances", "InstanceId.1", first).statusCode(200);
        assertEquals(List.of("owner"), tagValues(OWNER, eni));
        assertEquals(List.of("grantee"), tagValues(GRANTEE, eni));

        String second = runningInstance(OWNER);
        String attachment = attach(OWNER, eni, second);
        call(OWNER, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                "Attachment.AttachmentId", attachment, "Attachment.DeleteOnTermination", "true").statusCode(200);
        call(OWNER, "TerminateInstances", "InstanceId.1", second).statusCode(200);
        call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni).statusCode(400);
        assertEquals(List.of(), tagValues(OWNER, eni));
        assertEquals(List.of(), tagValues(GRANTEE, eni));
    }

    @Test
    void anAccountAttachesAnotherAccountsInterfaceOnlyOnceGrantedInstanceAttach() {
        String eni = ownersInterface();
        String instanceId = runningInstance(GRANTEE);

        call(GRANTEE, "AttachNetworkInterface", "NetworkInterfaceId", eni, "InstanceId", instanceId, "DeviceIndex", "1")
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));

        grantInstanceAttach(eni, GRANTEE);
        String attachmentId = attach(GRANTEE, eni, instanceId);

        call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni)
                .statusCode(200)
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.ownerId", equalTo(OWNER))
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.status", equalTo("in-use"))
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.attachment.attachmentId",
                        equalTo(attachmentId))
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.attachment.instanceId",
                        equalTo(instanceId))
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.attachment.instanceOwnerId",
                        equalTo(GRANTEE));

        assertThat(values(call(GRANTEE, "DescribeInstances", "InstanceId.1", instanceId),
                INSTANCE_INTERFACES + ".networkInterfaceId"), hasItem(eni));
        call(GRANTEE, "DescribeInstances", "InstanceId.1", instanceId)
                .statusCode(200)
                .body(INSTANCE_INTERFACES + ".find { it.networkInterfaceId == '" + eni + "' }.ownerId",
                        equalTo(OWNER));

        // AWS documents no view of the interface for the account it is attached for, so it stays
        // another account's interface there, as every other action of that account treats it.
        call(GRANTEE, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni)
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));
    }

    @Test
    void theInstanceOwnerDetachesAnotherAccountsInterfaceAndAStrangerCannot() {
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        String attachmentId = attach(GRANTEE, eni, runningInstance(GRANTEE));

        call(STRANGER, "DetachNetworkInterface", "AttachmentId", attachmentId)
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidAttachmentID.NotFound"));

        call(GRANTEE, "DetachNetworkInterface", "AttachmentId", attachmentId)
                .statusCode(200)
                .body("DetachNetworkInterfaceResponse.return", equalTo("true"));

        call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni)
                .statusCode(200)
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.status", equalTo("available"));
        // The interface is the owner's again, so the grantee's instance no longer lists it.
        assertThat(values(call(GRANTEE, "DescribeInstances"), INSTANCE_INTERFACES + ".networkInterfaceId"),
                not(hasItem(eni)));
        // Detached once: the attachment is gone for the grantee too.
        call(GRANTEE, "DetachNetworkInterface", "AttachmentId", attachmentId)
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidAttachmentID.NotFound"));
    }

    @Test
    void theGrantIsForTheAccountItNames() {
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        String strangersInstance = runningInstance(STRANGER);

        call(STRANGER, "AttachNetworkInterface",
                "NetworkInterfaceId", eni, "InstanceId", strangersInstance, "DeviceIndex", "1")
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));
        call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni)
                .statusCode(200)
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.status", equalTo("available"));
    }

    @Test
    void theOwnerFiltersItsInterfacesByTheAccountOfTheInstanceTheyAreAttachedTo() {
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        attach(GRANTEE, eni, runningInstance(GRANTEE));

        assertThat(values(call(OWNER, "DescribeNetworkInterfaces",
                "Filter.1.Name", "attachment.instance-owner-id", "Filter.1.Value.1", GRANTEE), INTERFACE_IDS),
                hasItem(eni));
        assertThat(values(call(OWNER, "DescribeNetworkInterfaces",
                "Filter.1.Name", "attachment.instance-owner-id", "Filter.1.Value.1", STRANGER), INTERFACE_IDS),
                not(hasItem(eni)));
    }

    @Test
    void aPermissionInUseIsDeletedOnlyWithForceAndTheAttachmentStays() {
        String eni = ownersInterface();
        String permissionId = grantInstanceAttach(eni, GRANTEE);
        String instanceId = runningInstance(GRANTEE);
        String attachmentId = attach(GRANTEE, eni, instanceId);

        call(OWNER, "DeleteNetworkInterfacePermission", "NetworkInterfacePermissionId", permissionId)
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("OperationNotPermitted"));
        call(OWNER, "DescribeNetworkInterfacePermissions", "NetworkInterfacePermissionId.1", permissionId)
                .statusCode(200)
                .body("DescribeNetworkInterfacePermissionsResponse.networkInterfacePermissions.item.awsAccountId",
                        equalTo(GRANTEE));

        call(OWNER, "DeleteNetworkInterfacePermission",
                "NetworkInterfacePermissionId", permissionId, "Force", "true")
                .statusCode(200)
                .body("DeleteNetworkInterfacePermissionResponse.return", equalTo("true"));
        call(OWNER, "DescribeNetworkInterfacePermissions", "NetworkInterfacePermissionId.1", permissionId)
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfacePermissionID.NotFound"));
        call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni)
                .statusCode(200)
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.attachment.attachmentId",
                        equalTo(attachmentId))
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.attachment.instanceOwnerId",
                        equalTo(GRANTEE));
    }

    @Test
    void aPermissionNotInUseIsDeletedAndNoLongerLetsTheAccountAttach() {
        String eni = ownersInterface();
        String permissionId = grantInstanceAttach(eni, GRANTEE);

        call(OWNER, "DeleteNetworkInterfacePermission",
                "NetworkInterfacePermissionId", permissionId, "DryRun", "true")
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        call(GRANTEE, "DeleteNetworkInterfacePermission", "NetworkInterfacePermissionId", permissionId)
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfacePermissionID.NotFound"));
        call(OWNER, "DeleteNetworkInterfacePermission", "NetworkInterfacePermissionId", permissionId)
                .statusCode(200)
                .body("DeleteNetworkInterfacePermissionResponse.return", equalTo("true"));

        call(GRANTEE, "AttachNetworkInterface",
                "NetworkInterfaceId", eni, "InstanceId", runningInstance(GRANTEE), "DeviceIndex", "1")
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));
        call(OWNER, "DeleteNetworkInterfacePermission", "NetworkInterfacePermissionId", permissionId)
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfacePermissionID.NotFound"));
    }

    @Test
    void aDeletePermissionRequestOutsideTheModelIsRefused() {
        call(OWNER, "DeleteNetworkInterfacePermission")
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("MissingParameter"));
        call(OWNER, "DeleteNetworkInterfacePermission", "NetworkInterfacePermissionId", "perm-0123")
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfacePermissionID.Malformed"));
    }

    private static void assertInterfaceNotFound(String account, String action, String... params) {
        call(account, action, params).statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));
    }

    @Test
    void theInstancesAccountCannotChangeTheInterface() {
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        String attachment = attach(GRANTEE, eni, runningInstance(GRANTEE));
        String address = call(GRANTEE, "AllocateAddress", "Domain", "vpc").statusCode(200)
                .extract().path("AllocateAddressResponse.allocationId");

        assertAll(
                () -> assertInterfaceNotFound(GRANTEE, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                        "Attachment.AttachmentId", attachment, "Attachment.DeleteOnTermination", "false"),
                () -> assertInterfaceNotFound(GRANTEE, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                        "Attachment.AttachmentId", attachment, "Attachment.DeleteOnTermination", "true"),
                () -> assertInterfaceNotFound(GRANTEE, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                        "SourceDestCheck.Value", "false"),
                () -> assertInterfaceNotFound(GRANTEE, "AssociateAddress", "NetworkInterfaceId", eni,
                        "AllocationId", address),
                () -> assertInterfaceNotFound(GRANTEE, "AssignPrivateIpAddresses", "NetworkInterfaceId", eni,
                        "SecondaryPrivateIpAddressCount", "1"),
                () -> assertInterfaceNotFound(GRANTEE, "UnassignPrivateIpAddresses", "NetworkInterfaceId", eni,
                        "PrivateIpAddress.1", "172.31.0.99"),
                () -> assertInterfaceNotFound(GRANTEE, "AssignIpv6Addresses", "NetworkInterfaceId", eni,
                        "Ipv6AddressCount", "1"),
                () -> assertInterfaceNotFound(GRANTEE, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni));
    }

    private static String ownersGroup(String name) {
        String vpcId = call(OWNER, "DescribeSubnets", "SubnetId.1", defaultSubnet(OWNER)).statusCode(200)
                .extract().path("DescribeSubnetsResponse.subnetSet.item.vpcId");
        return call(OWNER, "CreateSecurityGroup", "GroupName", name, "GroupDescription", name, "VpcId", vpcId)
                .statusCode(200).extract().path("CreateSecurityGroupResponse.groupId");
    }

    @Test
    void theOwnersChangeOfTheInstancesFirstInterfaceLeavesTheInstancesOwnGroups() {
        String second = call(GRANTEE, "CreateNetworkInterface", "SubnetId", defaultSubnet(GRANTEE)).statusCode(200)
                .extract().path("CreateNetworkInterfaceResponse.networkInterface.networkInterfaceId");
        String instanceId = call(GRANTEE, "RunInstances", "ImageId", "ami-amazonlinux2023",
                "InstanceType", "t2.micro", "MinCount", "1", "MaxCount", "1",
                "NetworkInterface.1.NetworkInterfaceId", second, "NetworkInterface.1.DeviceIndex", "1")
                .statusCode(200).extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        call(GRANTEE, "DescribeInstances", "InstanceId.1", instanceId).statusCode(200);
        String group = ownersGroup("lent-first-interface");
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        attach(GRANTEE, eni, instanceId, "0");
        List<String> before = groupsOf(instanceId);

        call(OWNER, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                "SecurityGroupId.1", group).statusCode(200);
        call(OWNER, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                "SourceDestCheck.Value", "false").statusCode(200);

        InstanceNetworkInterface device = device(instanceId, eni);
        assertAll(
                () -> assertEquals(before, groupsOf(instanceId)),
                () -> assertTrue(service.findInstanceForAccount(GRANTEE, "us-east-1", instanceId).orElseThrow()
                        .isSourceDestCheck()),
                () -> assertEquals(List.of(group),
                        device.getGroups().stream().map(GroupIdentifier::getGroupId).toList()),
                () -> assertFalse(device.isSourceDestCheck()));
    }

    private List<String> groupsOf(String instanceId) {
        return service.findInstanceForAccount(GRANTEE, "us-east-1", instanceId).orElseThrow()
                .getSecurityGroups().stream().map(GroupIdentifier::getGroupId).toList();
    }

    @Test
    void theOwnersChangeOfTheInterfaceReachesTheInstance() {
        String group = ownersGroup("lent-interface");
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        String instanceId = runningInstance(GRANTEE);
        attach(GRANTEE, eni, instanceId);

        call(OWNER, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                "SecurityGroupId.1", group).statusCode(200);
        call(OWNER, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                "SourceDestCheck.Value", "false").statusCode(200);
        call(OWNER, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                "Description.Value", "changed by its owner").statusCode(200);

        InstanceNetworkInterface device = device(instanceId, eni);
        assertAll(
                () -> assertEquals(List.of(group),
                        device.getGroups().stream().map(GroupIdentifier::getGroupId).toList()),
                () -> assertFalse(device.isSourceDestCheck()),
                () -> assertEquals("changed by its owner", device.getDescription()),
                () -> assertThat(values(call(OWNER, "DescribeInstances"), INSTANCE_INTERFACES + ".networkInterfaceId"),
                        not(hasItem(eni))));
    }

    @Test
    void theAddressesTheOwnerAssignsToTheInterfaceReachTheInstance() {
        ValidatableResponse vpc = call(OWNER, "CreateVpc", "CidrBlock", "10.118.0.0/16",
                "AmazonProvidedIpv6CidrBlock", "true").statusCode(200);
        String vpcBlock = vpc.extract().path("CreateVpcResponse.vpc.ipv6CidrBlockAssociationSet.item.ipv6CidrBlock");
        String subnet = call(OWNER, "CreateSubnet", "VpcId", vpc.extract().path("CreateVpcResponse.vpc.vpcId"),
                "CidrBlock", "10.118.1.0/24", "Ipv6CidrBlock", vpcBlock.replace("/56", "/64")).statusCode(200)
                .extract().path("CreateSubnetResponse.subnet.subnetId");
        String eni = call(OWNER, "CreateNetworkInterface", "SubnetId", subnet).statusCode(200)
                .extract().path("CreateNetworkInterfaceResponse.networkInterface.networkInterfaceId");
        grantInstanceAttach(eni, GRANTEE);
        String instanceId = runningInstance(GRANTEE);
        attach(GRANTEE, eni, instanceId);

        String address = call(OWNER, "AssignIpv6Addresses", "NetworkInterfaceId", eni, "Ipv6AddressCount", "1")
                .statusCode(200).extract().path("AssignIpv6AddressesResponse.assignedIpv6Addresses.item");
        String prefix = call(OWNER, "AssignPrivateIpAddresses", "NetworkInterfaceId", eni, "Ipv4PrefixCount", "1")
                .statusCode(200).extract()
                .path("AssignPrivateIpAddressesResponse.assignedIpv4PrefixSet.item.ipv4Prefix");
        List<String> assigned = List.copyOf(device(instanceId, eni).getIpv6Addresses());
        // A t2.micro has two private IPv4 addresses on an interface, and a prefix counts as one.
        call(OWNER, "AssignPrivateIpAddresses", "NetworkInterfaceId", eni, "SecondaryPrivateIpAddressCount", "1")
                .statusCode(400).body("Response.Errors.Error.Code", equalTo("PrivateIpAddressLimitExceeded"));
        call(OWNER, "UnassignIpv6Addresses", "NetworkInterfaceId", eni, "Ipv6Addresses.1", address).statusCode(200);

        assertAll(
                () -> assertEquals(List.of(address), assigned),
                () -> assertEquals(List.of(prefix), device(instanceId, eni).getIpv4Prefixes()),
                () -> assertEquals(List.of(), device(instanceId, eni).getIpv6Addresses()));
    }

    @Test
    void theInterfaceEndsWithTheInstanceWhenItsOwnerAsksForThat() {
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        String instanceId = runningInstance(GRANTEE);
        String attachment = attach(GRANTEE, eni, instanceId);
        call(OWNER, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                "Attachment.AttachmentId", attachment, "Attachment.DeleteOnTermination", "true").statusCode(200);
        call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni).statusCode(200)
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.attachment.deleteOnTermination",
                        equalTo("true"));

        call(GRANTEE, "TerminateInstances", "InstanceId.1", instanceId).statusCode(200);

        assertInterfaceNotFound(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni);
    }

    /** What the instance's account asks for on the interface leaves nothing by which the interface becomes its own. */
    @Test
    void theInstancesAccountCannotLendTheInterfaceOn() {
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        String attachment = attach(GRANTEE, eni, runningInstance(GRANTEE));
        keepAfterTermination(GRANTEE, eni, attachment);

        assertInterfaceNotFound(GRANTEE, "CreateNetworkInterfacePermission", "NetworkInterfaceId", eni,
                "AwsAccountId", STRANGER, "Permission", "INSTANCE-ATTACH");
    }

    @Test
    void theInstancesAccountCannotAttachOrDeleteTheInterfaceOnceItsPermissionIsGone() {
        String eni = ownersInterface();
        String permission = grantInstanceAttach(eni, GRANTEE);
        String instanceId = runningInstance(GRANTEE);
        keepAfterTermination(GRANTEE, eni, attach(GRANTEE, eni, instanceId));
        call(GRANTEE, "TerminateInstances", "InstanceId.1", instanceId).statusCode(200);
        call(OWNER, "DeleteNetworkInterfacePermission", "NetworkInterfacePermissionId", permission).statusCode(200);

        String another = runningInstance(GRANTEE);
        assertAll(
                () -> assertInterfaceNotFound(GRANTEE, "AttachNetworkInterface", "NetworkInterfaceId", eni,
                        "InstanceId", another, "DeviceIndex", "1"),
                () -> assertInterfaceNotFound(GRANTEE, "DeleteNetworkInterface", "NetworkInterfaceId", eni),
                () -> call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni).statusCode(200)
                        .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.status",
                                equalTo("available")));
    }

    @Test
    void theInstancesAccountCannotEndTheOwnersTags() {
        String eni = ownersInterface();
        tag(OWNER, eni, "owner").statusCode(200);
        grantInstanceAttach(eni, GRANTEE);
        String instanceId = runningInstance(GRANTEE);
        keepAfterTermination(GRANTEE, eni, attach(GRANTEE, eni, instanceId));
        call(GRANTEE, "TerminateInstances", "InstanceId.1", instanceId).statusCode(200);

        assertInterfaceNotFound(GRANTEE, "DeleteNetworkInterface", "NetworkInterfaceId", eni);
        assertEquals(List.of("owner"), tagValues(OWNER, eni));
    }

    /** Asks for it, whatever the answer is. */
    private static void keepAfterTermination(String account, String eni, String attachment) {
        call(account, "ModifyNetworkInterfaceAttribute", "NetworkInterfaceId", eni,
                "Attachment.AttachmentId", attachment, "Attachment.DeleteOnTermination", "false");
    }

    @Test
    void theInstancesOwnAccountKeepsItsRecordWhenTheInterfaceIsReleased() {
        String eni = ownersInterface();
        grantInstanceAttach(eni, GRANTEE);
        String instanceId = runningInstance(GRANTEE);
        String attachmentId = attach(GRANTEE, eni, instanceId);

        call(OWNER, "DetachNetworkInterface", "AttachmentId", attachmentId)
                .statusCode(200)
                .body("DetachNetworkInterfaceResponse.return", equalTo("true"));
        assertThat(values(call(GRANTEE, "DescribeInstances", "InstanceId.1", instanceId),
                INSTANCE_INTERFACES + ".networkInterfaceId"), not(hasItem(eni)));

        attach(GRANTEE, eni, instanceId);
        call(GRANTEE, "TerminateInstances", "InstanceId.1", instanceId).statusCode(200);
        call(OWNER, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni)
                .statusCode(200)
                .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.status", equalTo("available"))
                .body(not(containsString("<attachment>")));
    }
}
