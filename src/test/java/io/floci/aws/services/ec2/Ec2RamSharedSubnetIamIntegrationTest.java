package io.floci.aws.services.ec2;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;

import java.util.UUID;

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
class Ec2RamSharedSubnetIamIntegrationTest extends RamSharedIamFixture {

    private static final String ANSWER_DRY_RUN = "DryRunOperation";
    private static final String ANSWER_CREATED = "created";

    private String vpc;
    private String subnet;
    private String group;

    @BeforeEach
    void aSubnetSharedWithTheMember() {
        Network network = network("10.97");
        vpc = network.vpc();
        subnet = network.shared();
        ownerEc2.createTags(request -> request.resources(vpc).tags(tag -> tag.key("env").value("prod")));
        share(member, false, network.sharedArn());
        group = group(memberEc2, vpc);
    }

    @Test
    void aDenyOnTheOwnersSubnetRefusesALaunchAndOneOnTheMembersOwnArnDoesNot() {
        assertEquals(REFUSED, launch(user(ALLOWED, deny("ec2:RunInstances", arn(OWNER, "subnet", subnet)))));
        assertEquals(ANSWER_DRY_RUN, launch(user(ALLOWED, deny("ec2:RunInstances", arn(member, "subnet", subnet)))));
    }

    @Test
    void aDenyOnTheSubnetOrTheVpcOfTheInterfaceTheLaunchMakesNamesTheOwners() {
        String interfaces = "arn:aws:ec2:*:*:network-interface/*";
        for (String key : new String[] {"ec2:Subnet", "ec2:Vpc"}) {
            String owners = "ec2:Subnet".equals(key) ? arn(OWNER, "subnet", subnet) : arn(OWNER, "vpc", vpc);
            String members = "ec2:Subnet".equals(key) ? arn(member, "subnet", subnet) : arn(member, "vpc", vpc);
            assertEquals(REFUSED, launch(user(ALLOWED, denyWhen("ec2:RunInstances", interfaces, key, owners))),
                    key);
            assertEquals(ANSWER_DRY_RUN, launch(user(ALLOWED, denyWhen("ec2:RunInstances", interfaces, key, members))),
                    key);
        }
    }

    @Test
    void theVpcKeyOfTheMembersOwnGroupInTheLaunchNamesTheOwnersVpc() {
        String groups = "arn:aws:ec2:*:*:security-group/*";
        assertEquals(REFUSED, launch(user(ALLOWED,
                denyWhen("ec2:RunInstances", groups, "ec2:Vpc", arn(OWNER, "vpc", vpc)))));
        assertEquals(ANSWER_DRY_RUN, launch(user(ALLOWED,
                denyWhen("ec2:RunInstances", groups, "ec2:Vpc", arn(member, "vpc", vpc)))));
    }

    @Test
    void anAllowOnTheOwnersSubnetAndVpcKeysIsWhatALaunchNeeds() {
        String others = allowOthersThan("network-interface");

        assertEquals(REFUSED, launch(user(others)));
        assertEquals(REFUSED, launch(user(others, allowInterfaceIn(member))));
        assertEquals(ANSWER_DRY_RUN, launch(user(others, allowInterfaceIn(OWNER))));
    }

    @Test
    void aDenyOnTheOwnersVpcRefusesAGroupAndOneOnTheMembersOwnArnDoesNot() {
        assertEquals(REFUSED, group(user(ALLOWED, deny("ec2:CreateSecurityGroup", arn(OWNER, "vpc", vpc)))));
        assertEquals(ANSWER_CREATED, group(user(ALLOWED, deny("ec2:CreateSecurityGroup", arn(member, "vpc", vpc)))));
    }

    @Test
    void anAllowOnTheOwnersVpcIsWhatAGroupNeeds() {
        String others = allowOthersThan("vpc");

        assertEquals(REFUSED, group(user(others)));
        assertEquals(REFUSED, group(user(others, allow("ec2:CreateSecurityGroup", arn(member, "vpc", vpc)))));
        assertEquals(ANSWER_CREATED, group(user(others, allow("ec2:CreateSecurityGroup", arn(OWNER, "vpc", vpc)))));
    }

    @Test
    void theKeysOfTheSharedVpcItselfAreItsOwners() {
        String vpcs = "arn:aws:ec2:*:*:vpc/*";
        assertEquals(REFUSED, group(user(ALLOWED, denyWhenEquals("ec2:CreateSecurityGroup", vpcs,
                "ec2:ResourceTag/env", "prod"))));
        assertEquals(ANSWER_CREATED, group(user(ALLOWED, denyWhenEquals("ec2:CreateSecurityGroup", vpcs,
                "ec2:ResourceTag/env", "test"))));
    }

    @Test
    void aDenyOnTheOwnersSubnetRefusesAnInterfaceAndOneOnTheMembersOwnArnDoesNot() {
        assertEquals(REFUSED, anInterface(user(ALLOWED,
                deny("ec2:CreateNetworkInterface", arn(OWNER, "subnet", subnet)))));
        assertEquals(ANSWER_CREATED, anInterface(user(ALLOWED,
                deny("ec2:CreateNetworkInterface", arn(member, "subnet", subnet)))));
    }

    @Test
    void anAllowOnTheOwnersSubnetIsWhatAnInterfaceNeeds() {
        String others = allowOthersThan("subnet");

        assertEquals(REFUSED, anInterface(user(others)));
        assertEquals(REFUSED, anInterface(user(others,
                allow("ec2:CreateNetworkInterface", arn(member, "subnet", subnet)))));
        assertEquals(ANSWER_CREATED, anInterface(user(others,
                allow("ec2:CreateNetworkInterface", arn(OWNER, "subnet", subnet)))));
    }

    @Test
    void theVpcKeyOfTheSubnetAndOfTheGroupOfAnInterfaceNamesTheOwnersVpc() {
        for (String type : new String[] {"subnet", "security-group"}) {
            String resources = "arn:aws:ec2:*:*:" + type + "/*";
            assertEquals(REFUSED, anInterface(user(ALLOWED,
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

    private static String denyWhen(String action, String resource, String key, String arn) {
        return statement("Deny", action, "Resource", resource, "{\"ArnEquals\":{\"" + key + "\":\"" + arn + "\"}}");
    }
}
