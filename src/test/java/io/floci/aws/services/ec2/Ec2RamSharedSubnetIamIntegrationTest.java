package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ram.RamClient;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A member of an organization that launches into a subnet another member shares with it, makes a network interface in
 * it, or makes a security group in that subnet's VPC, is checked on the ARNs of the owner's subnet and VPC, the account
 * that owns them, as a resource policy of the owner would name them, and on the keys of what its request uses or
 * makes: the interface of a launch and the member's group in it hold the owner's subnet and VPC, and the VPC's own keys
 * are read in its owner's account.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2RamSharedSubnetIamIntegrationTest {

    /** Its own management account, so no other class meets this organization. */
    private static final String OWNER = "898989898989";
    private static final String REGION = "us-east-1";
    private static final String ALLOWED = statement("Allow", "ec2:*", "Resource", "*", null);
    private static final String ANSWER_DRY_RUN = "DryRunOperation";
    private static final String ANSWER_REFUSED = "UnauthorizedOperation";
    private static final String ANSWER_CREATED = "created";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String member;
    private Ec2Client memberEc2;
    private String vpc;
    private String subnet;
    private String group;

    /** An organization of its own with a subnet of the owner's shared with its member, and a group of the member's. */
    @BeforeEach
    void aSubnetSharedWithAMember() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        organizations.request(OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        cleanup.register(organizations::cleanup);
        member = organizations.createAccount(OWNER, "member@example.com", "member");
        Ec2Client ownerEc2 = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
        memberEc2 = AwsTestClients.create(Ec2Client.builder(), member, Region.US_EAST_1);
        RamClient ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(() -> {
            ownerEc2.close();
            memberEc2.close();
            ownerRam.close();
        });
        ownerRam.enableSharingWithAwsOrganization();

        vpc = ownerEc2.createVpc(request -> request.cidrBlock("10.97.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ownerEc2.deleteVpc(request -> request.vpcId(vpc)));
        ownerEc2.createTags(request -> request.resources(vpc).tags(tag -> tag.key("env").value("prod")));
        subnet = ownerEc2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.97.1.0/24")
                .availabilityZone("us-east-1a")).subnet().subnetId();
        cleanup.register(() -> ownerEc2.deleteSubnet(request -> request.subnetId(subnet)));
        String share = ownerRam.createResourceShare(request -> request.name("subnet-" + UUID.randomUUID())
                .principals(member).resourceArns(arn(OWNER, "subnet", subnet)).allowExternalPrincipals(false))
                .resourceShare().resourceShareArn();
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        group = memberEc2.createSecurityGroup(request -> request.groupName("mine-" + UUID.randomUUID())
                .description("member").vpcId(vpc)).groupId();
        cleanup.register(() -> memberEc2.deleteSecurityGroup(request -> request.groupId(group)));
    }

    @Test
    void aDenyOnTheOwnersSubnetRefusesALaunchAndOneOnTheMembersOwnArnDoesNot() {
        assertEquals(ANSWER_REFUSED, launch(user(ALLOWED, deny("ec2:RunInstances", arn(OWNER, "subnet", subnet)))));
        assertEquals(ANSWER_DRY_RUN, launch(user(ALLOWED, deny("ec2:RunInstances", arn(member, "subnet", subnet)))));
    }

    @Test
    void aDenyOnTheSubnetOrTheVpcOfTheInterfaceTheLaunchMakesNamesTheOwners() {
        String interfaces = "arn:aws:ec2:*:*:network-interface/*";
        for (String key : new String[] {"ec2:Subnet", "ec2:Vpc"}) {
            String owners = "ec2:Subnet".equals(key) ? arn(OWNER, "subnet", subnet) : arn(OWNER, "vpc", vpc);
            String members = "ec2:Subnet".equals(key) ? arn(member, "subnet", subnet) : arn(member, "vpc", vpc);
            assertEquals(ANSWER_REFUSED, launch(user(ALLOWED, denyWhen("ec2:RunInstances", interfaces, key, owners))),
                    key);
            assertEquals(ANSWER_DRY_RUN, launch(user(ALLOWED, denyWhen("ec2:RunInstances", interfaces, key, members))),
                    key);
        }
    }

    @Test
    void theVpcKeyOfTheMembersOwnGroupInTheLaunchNamesTheOwnersVpc() {
        String groups = "arn:aws:ec2:*:*:security-group/*";
        assertEquals(ANSWER_REFUSED, launch(user(ALLOWED,
                denyWhen("ec2:RunInstances", groups, "ec2:Vpc", arn(OWNER, "vpc", vpc)))));
        assertEquals(ANSWER_DRY_RUN, launch(user(ALLOWED,
                denyWhen("ec2:RunInstances", groups, "ec2:Vpc", arn(member, "vpc", vpc)))));
    }

    @Test
    void anAllowOnTheOwnersSubnetAndVpcKeysIsWhatALaunchNeeds() {
        String others = allowOthersThan("network-interface");

        assertEquals(ANSWER_REFUSED, launch(user(others)));
        assertEquals(ANSWER_REFUSED, launch(user(others, allowInterfaceIn(member))));
        assertEquals(ANSWER_DRY_RUN, launch(user(others, allowInterfaceIn(OWNER))));
    }

    @Test
    void aDenyOnTheOwnersVpcRefusesAGroupAndOneOnTheMembersOwnArnDoesNot() {
        assertEquals(ANSWER_REFUSED, group(user(ALLOWED, deny("ec2:CreateSecurityGroup", arn(OWNER, "vpc", vpc)))));
        assertEquals(ANSWER_CREATED, group(user(ALLOWED, deny("ec2:CreateSecurityGroup", arn(member, "vpc", vpc)))));
    }

    @Test
    void anAllowOnTheOwnersVpcIsWhatAGroupNeeds() {
        String others = allowOthersThan("vpc");

        assertEquals(ANSWER_REFUSED, group(user(others)));
        assertEquals(ANSWER_REFUSED, group(user(others, allow("ec2:CreateSecurityGroup", arn(member, "vpc", vpc)))));
        assertEquals(ANSWER_CREATED, group(user(others, allow("ec2:CreateSecurityGroup", arn(OWNER, "vpc", vpc)))));
    }

    @Test
    void theKeysOfTheSharedVpcItselfAreItsOwners() {
        String vpcs = "arn:aws:ec2:*:*:vpc/*";
        assertEquals(ANSWER_REFUSED, group(user(ALLOWED, denyWhenEquals("ec2:CreateSecurityGroup", vpcs,
                "ec2:ResourceTag/env", "prod"))));
        assertEquals(ANSWER_CREATED, group(user(ALLOWED, denyWhenEquals("ec2:CreateSecurityGroup", vpcs,
                "ec2:ResourceTag/env", "test"))));
    }

    @Test
    void aDenyOnTheOwnersSubnetRefusesAnInterfaceAndOneOnTheMembersOwnArnDoesNot() {
        assertEquals(ANSWER_REFUSED, anInterface(user(ALLOWED,
                deny("ec2:CreateNetworkInterface", arn(OWNER, "subnet", subnet)))));
        assertEquals(ANSWER_CREATED, anInterface(user(ALLOWED,
                deny("ec2:CreateNetworkInterface", arn(member, "subnet", subnet)))));
    }

    @Test
    void anAllowOnTheOwnersSubnetIsWhatAnInterfaceNeeds() {
        String others = allowOthersThan("subnet");

        assertEquals(ANSWER_REFUSED, anInterface(user(others)));
        assertEquals(ANSWER_REFUSED, anInterface(user(others,
                allow("ec2:CreateNetworkInterface", arn(member, "subnet", subnet)))));
        assertEquals(ANSWER_CREATED, anInterface(user(others,
                allow("ec2:CreateNetworkInterface", arn(OWNER, "subnet", subnet)))));
    }

    @Test
    void theVpcKeyOfTheSubnetAndOfTheGroupOfAnInterfaceNamesTheOwnersVpc() {
        for (String type : new String[] {"subnet", "security-group"}) {
            String resources = "arn:aws:ec2:*:*:" + type + "/*";
            assertEquals(ANSWER_REFUSED, anInterface(user(ALLOWED,
                    denyWhen("ec2:CreateNetworkInterface", resources, "ec2:Vpc", arn(OWNER, "vpc", vpc)))), type);
            assertEquals(ANSWER_CREATED, anInterface(user(ALLOWED,
                    denyWhen("ec2:CreateNetworkInterface", resources, "ec2:Vpc", arn(member, "vpc", vpc)))), type);
        }
    }

    /** What making an interface of the member's group in the shared subnet comes to: its error code, or created. */
    private String anInterface(Ec2Client user) {
        try {
            String made = user.createNetworkInterface(request -> request.subnetId(subnet).groups(group))
                    .networkInterface().networkInterfaceId();
            cleanup.register(() -> memberEc2.deleteNetworkInterface(request -> request.networkInterfaceId(made)));
            return ANSWER_CREATED;
        } catch (Ec2Exception refused) {
            return refused.awsErrorDetails().errorCode();
        }
    }

    /** Whether a dry-run launch of the member's group into the shared subnet is allowed: its answer's code. */
    private String launch(Ec2Client user) {
        Ec2Exception answer = assertThrows(Ec2Exception.class, () -> user.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t2.micro").minCount(1).maxCount(1).subnetId(subnet)
                .securityGroupIds(group).dryRun(true)));
        return answer.awsErrorDetails().errorCode();
    }

    /** What making a group in the shared VPC comes to: its error code, or {@value #ANSWER_CREATED}. */
    private String group(Ec2Client user) {
        try {
            String made = user.createSecurityGroup(request -> request.groupName("made-" + UUID.randomUUID())
                    .description("made").vpcId(vpc)).groupId();
            cleanup.register(() -> memberEc2.deleteSecurityGroup(request -> request.groupId(made)));
            return ANSWER_CREATED;
        } catch (Ec2Exception refused) {
            return refused.awsErrorDetails().errorCode();
        }
    }

    /** A user of the member's account holding {@code statements}, and its client. */
    private Ec2Client user(String... statements) {
        String name = EnforcementFixtures.uniqueName("ram-user");
        EnforcementFixtures.UserCredentials key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(member, "iam"), name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(member, "iam"), name, "p",
                EnforcementFixtures.policyOf(String.join(",", statements)));
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), key.accessKeyId(), key.secretAccessKey(),
                Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }

    private static String arn(String account, String type, String id) {
        return AwsArnUtils.Arn.of("ec2", REGION, account, type + "/" + id).toString();
    }

    /** Everything but the resources of {@code type}. */
    private static String allowOthersThan(String type) {
        return statement("Allow", "ec2:*", "NotResource", "arn:aws:ec2:*:*:" + type + "/*", null);
    }

    /** The interface of a launch into the shared subnet, with the subnet and the VPC {@code account} owns. */
    private String allowInterfaceIn(String account) {
        return statement("Allow", "ec2:RunInstances", "Resource", "arn:aws:ec2:*:*:network-interface/*",
                "{\"ArnEquals\":{\"ec2:Subnet\":\"" + arn(account, "subnet", subnet) + "\",\"ec2:Vpc\":\""
                        + arn(account, "vpc", vpc) + "\"}}");
    }

    private static String allow(String action, String resource) {
        return statement("Allow", action, "Resource", resource, null);
    }

    private static String deny(String action, String resource) {
        return statement("Deny", action, "Resource", resource, null);
    }

    private static String denyWhen(String action, String resource, String key, String arn) {
        return statement("Deny", action, "Resource", resource, "{\"ArnEquals\":{\"" + key + "\":\"" + arn + "\"}}");
    }

    private static String denyWhenEquals(String action, String resource, String key, String value) {
        return statement("Deny", action, "Resource", resource,
                "{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}");
    }

    private static String statement(String effect, String action, String element, String resource, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"" + element + "\":\"" + resource + "\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}";
    }
}
