package io.floci.aws.services.autoscaling;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;
import software.amazon.awssdk.services.autoscaling.model.CreateAutoScalingGroupRequest;
import software.amazon.awssdk.services.autoscaling.model.LaunchTemplateOverrides;
import software.amazon.awssdk.services.autoscaling.model.UpdateAutoScalingGroupRequest;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateTagSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.RequestLaunchTemplateData;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Who has a group launch from a launch template needs the right to launch from it, as the Auto Scaling User Guide says:
 * "When a user calls the CreateAutoScalingGroup, UpdateAutoScalingGroup, or StartInstanceRefresh APIs, Amazon EC2 Auto
 * Scaling checks their permissions against the version of the launch template".
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutoScalingLaunchTemplateIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String RUN = "ec2:RunInstances";
    private static final String IMAGE = "ami-12345678";
    private static final String LATER_IMAGE = "ami-0abcdef1234567890";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},
            "Action":"sts:AssumeRole"}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String group = "launching-" + run;
    private final String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
    private final String otherSubnet = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
    private int users;
    private AutoScalingClient admin;
    private Ec2Client ec2;
    private String template;

    /** A launch template whose later version, not its default one, has another image and tags its volumes. */
    @BeforeEach
    void makeTemplate() {
        admin = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION, endpoint);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, endpoint);
        template = ec2.createLaunchTemplate(r -> r.launchTemplateName(group).launchTemplateData(data(IMAGE).build()))
                .launchTemplate().launchTemplateId();
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(data(LATER_IMAGE)
                .tagSpecifications(LaunchTemplateTagSpecificationRequest.builder().resourceType("volume")
                        .tags(Tag.builder().key("team").value("blue").build()).build()).build()));
    }

    @AfterEach
    void deleteTemplate() {
        deleteGroup();
        ec2.deleteLaunchTemplate(r -> r.launchTemplateId(template));
        ec2.close();
        admin.close();
    }

    private void deleteGroup() {
        admin.describeAutoScalingGroups(r -> r.autoScalingGroupNames(group)).autoScalingGroups().forEach(made ->
                admin.deleteAutoScalingGroup(r -> r.autoScalingGroupName(group).forceDelete(true)));
    }

    @Test
    void whoMakesAGroupNeedsTheRightToLaunchFromItsTemplate() {
        Consumer<CreateAutoScalingGroupRequest.Builder> launching = r -> r.launchTemplate(from -> from
                .launchTemplateId(template).version("1"));

        assertRefused(RUN, () -> create(caller(), launching));
        assertTrue(admin.describeAutoScalingGroups(r -> r.autoScalingGroupNames(group)).autoScalingGroups().isEmpty());
        create(caller(allow(RUN, "*")), launching);
    }

    /** The guide asks for the right only where a launch template is used. */
    @Test
    void aGroupOfALaunchConfigurationNeedsNoRightToLaunch() {
        admin.createLaunchConfiguration(r -> r.launchConfigurationName(group).imageId(IMAGE).instanceType("t3.micro"));
        cleanup.register(() -> admin.deleteLaunchConfiguration(r -> r.launchConfigurationName(group)));

        create(caller(), r -> r.launchConfigurationName(group));
    }

    /** The guide's first example limits the image, the subnet and the instance type of a group's launches. */
    @Test
    void aLaunchIsCheckedOnWhatTheTemplateAndTheGroupGiveIt() {
        Consumer<CreateAutoScalingGroupRequest.Builder> launching = r -> r.vpcZoneIdentifier(subnet + "," + otherSubnet)
                .launchTemplate(from -> from.launchTemplateName(group));
        for (String resource : List.of("arn:aws:ec2:us-east-1::image/" + IMAGE, arn("subnet/" + subnet),
                arn("subnet/" + otherSubnet), arn("launch-template/" + template), arn("instance/*"))) {
            assertRefused(resource, () -> create(caller(allow(RUN, "*"), deny(RUN, resource)), launching));
        }

        create(caller(allow(RUN, "*"), deny(RUN, "arn:aws:ec2:us-east-1::image/" + LATER_IMAGE)), launching);
    }

    @Test
    void anOverridesInstanceTypeIsTheLaunchs() {
        String small = "{\"Effect\":\"Deny\",\"Action\":\"" + RUN + "\",\"Resource\":\"" + arn("instance/*")
                + "\",\"Condition\":{\"StringNotEquals\":{\"ec2:InstanceType\":[\"t3.micro\",\"t3.small\"]}}}";
        AutoScalingClient caller = caller(allow(RUN, "*"), small);

        assertRefused(RUN, () -> create(caller, mixed("t3.small", "m5.large")));
        create(caller, mixed("t3.small", "t3.micro"));
    }

    /** "This policy is needed if there are tags specified in the launch template", of {@code ec2:CreateTags}. */
    @Test
    void whatTheTemplateTagsNeedsTheRightToTagIt() {
        Consumer<CreateAutoScalingGroupRequest.Builder> launching = r -> r.launchTemplate(from -> from
                .launchTemplateId(template).version("$Latest"));

        assertRefused("ec2:CreateTags", () -> create(caller(allow(RUN, "*")), launching));
        create(caller(allow(RUN, "*"), allow("ec2:CreateTags", arn("volume/*"))), launching);
    }

    /**
     * The guide's second example: "The first statement allows users to launch instances in the specified Region only if
     * a tag with owner=dev is used in the request", and the others give access to the image, the subnet and the network
     * interface, and "an existing key pair, security group, launch template, and volume that have the tag
     * purpose=testing". A launch here makes its volume, which is no existing one, so it is with the network interface.
     */
    @Test
    void aGroupsLaunchHasTheTagsItsInstancesGet() {
        String owned = tagged("ec2:RunInstances", "\"" + arn("instance/*") + "\"", "aws:RequestTag/owner", "dev");
        String boundaries = "{\"Effect\":\"Allow\",\"Action\":\"" + RUN + "\",\"Resource\":["
                + "\"arn:aws:ec2:us-east-1::image/*\",\"" + arn("subnet/*") + "\",\"" + arn("network-interface/*")
                + "\",\"" + arn("volume/*") + "\"]}";
        String testing = tagged("ec2:RunInstances", "[\"" + arn("key-pair/*") + "\",\"" + arn("security-group/*")
                + "\",\"" + arn("launch-template/*") + "\"]", "aws:ResourceTag/purpose", "testing");
        AutoScalingClient example = caller(owned, boundaries, testing);
        AutoScalingClient tagging = caller(owned, boundaries, testing, allow("ec2:CreateTags", arn("instance/*")));
        Tag purpose = Tag.builder().key("purpose").value("testing").build();
        String security = ec2.createSecurityGroup(r -> r.groupName(group).description("launching")).groupId();
        ec2.createKeyPair(r -> r.keyName(group).tagSpecifications(tags -> tags.resourceType("key-pair")
                .tags(purpose)));
        try {
            ec2.createTags(r -> r.resources(template, security).tags(purpose));
            for (String owner : List.of("", "dev", "prod")) {
                RequestLaunchTemplateData.Builder data = data(IMAGE).keyName(group).securityGroupIds(security);
                if (!owner.isEmpty()) {
                    data.tagSpecifications(tags -> tags.resourceType("instance").tags(tag -> tag.key("owner")
                            .value(owner)));
                }
                ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(data.build()));
            }

            assertRefused(arn("instance/*"), () -> create(tagging, owned("3", null, true)));
            assertRefused(arn("instance/*"), () -> create(tagging, owned("5", null, true)));
            assertCreated(tagging, owned("4", null, true));
            // The group's own tag for its instances is over the template's, and needs no right of EC2 to tag them.
            assertRefused(arn("instance/*"), () -> create(tagging, owned("4", "prod", true)));
            assertCreated(tagging, owned("5", "dev", true));
            assertRefused(arn("instance/*"), () -> create(example, owned("3", "dev", false)));
            assertCreated(example, owned("3", "dev", true));

            create(admin, owned("3", "dev", true));
            example.updateAutoScalingGroup(r -> r.autoScalingGroupName(group).launchTemplate(from -> from
                    .launchTemplateId(template).version("3")));
            admin.createOrUpdateTags(r -> r.tags(tag -> tag.resourceId(group).resourceType("auto-scaling-group")
                    .key("owner").value("prod").propagateAtLaunch(true)));
            assertRefused(arn("instance/*"), () -> tagging.updateAutoScalingGroup(r -> r.autoScalingGroupName(group)
                    .launchTemplate(from -> from.launchTemplateId(template).version("4"))));
        } finally {
            deleteGroup();
            ec2.deleteKeyPair(r -> r.keyName(group));
            ec2.deleteSecurityGroup(r -> r.groupId(security));
        }
    }

    private Consumer<CreateAutoScalingGroupRequest.Builder> owned(String version, String owner, boolean propagated) {
        return r -> {
            r.launchTemplate(from -> from.launchTemplateId(template).version(version));
            if (owner != null) {
                r.tags(tag -> tag.key("owner").value(owner).propagateAtLaunch(propagated));
            }
        };
    }

    private void assertCreated(AutoScalingClient caller, Consumer<CreateAutoScalingGroupRequest.Builder> launching) {
        create(caller, launching);
        deleteGroup();
    }

    /** "The user must also have the iam:PassRole permission", for the profile that the latest version has by then. */
    @Test
    void theRoleOfTheLatestVersionsProfileNeedsTheRightToPassIt() {
        create(admin, r -> r.launchTemplate(from -> from.launchTemplateId(template).version("$Latest")));
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, REGION, endpoint)) {
            iam.createRole(r -> r.roleName(group).assumeRolePolicyDocument(TRUST));
            iam.createInstanceProfile(r -> r.instanceProfileName(group));
            iam.addRoleToInstanceProfile(r -> r.instanceProfileName(group).roleName(group));
            try {
                ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(data(IMAGE)
                        .iamInstanceProfile(profile -> profile.name(group)).build()));

                assertRefused("iam:PassRole", () -> caller(allow(RUN, "*")).updateAutoScalingGroup(r -> r
                        .autoScalingGroupName(group).maxSize(2).vpcZoneIdentifier(subnet)));
                caller(allow(RUN, "*"), allow("iam:PassRole", "arn:aws:iam::" + ACCOUNT + ":role/" + group))
                        .updateAutoScalingGroup(r -> r.autoScalingGroupName(group).maxSize(2)
                                .vpcZoneIdentifier(subnet));
            } finally {
                iam.removeRoleFromInstanceProfile(r -> r.instanceProfileName(group).roleName(group));
                iam.deleteInstanceProfile(r -> r.instanceProfileName(group));
                iam.deleteRole(r -> r.roleName(group));
            }
        }
    }

    @Test
    void anUpdateNeedsTheRightToLaunchFromTheTemplateItNames() {
        create(admin, r -> r.launchTemplate(from -> from.launchTemplateId(template).version("1")));
        AutoScalingClient caller = caller(allow(RUN, "*"), allow("ec2:CreateTags", "*"),
                deny(RUN, "arn:aws:ec2:us-east-1::image/" + LATER_IMAGE));

        assertRefused(LATER_IMAGE, () -> caller.updateAutoScalingGroup(r -> r.autoScalingGroupName(group)
                .launchTemplate(from -> from.launchTemplateId(template).version("2"))));
        assertEquals("1", admin.describeAutoScalingGroups(r -> r.autoScalingGroupNames(group)).autoScalingGroups()
                .getFirst().launchTemplate().version());
        caller.updateAutoScalingGroup(r -> r.autoScalingGroupName(group).launchTemplate(from -> from
                .launchTemplateId(template).version("1")));
        assertRefused("subnet/" + otherSubnet, () -> caller(allow(RUN, "*"), deny(RUN, arn("subnet/" + otherSubnet)))
                .updateAutoScalingGroup(r -> r.autoScalingGroupName(group).vpcZoneIdentifier(otherSubnet)
                        .launchTemplate(from -> from.launchTemplateId(template).version("1"))));
    }

    /** What AWS says of the latest and the default version, which may be another one by the time of the update. */
    @Test
    void anUpdateOfAGroupAtItsTemplatesLatestVersionNeedsTheRightToLaunchFromIt() {
        create(admin, r -> r.launchTemplate(from -> from.launchTemplateId(template).version("$Latest")));
        AutoScalingClient caller = caller();
        Consumer<UpdateAutoScalingGroupRequest.Builder> placing = r -> r.autoScalingGroupName(group).maxSize(2)
                .vpcZoneIdentifier(subnet);
        assertRefused(RUN, () -> caller.updateAutoScalingGroup(placing));

        admin.updateAutoScalingGroup(r -> r.autoScalingGroupName(group).launchTemplate(from -> from
                .launchTemplateId(template).version("1")));
        caller.updateAutoScalingGroup(placing);
    }

    /** As SetDesiredCapacity needs none. Anything more that the update has is checked, whatever it is. */
    @ParameterizedTest
    @ValueSource(strings = {"$Latest", "$Default", ""})
    void anUpdateOfNothingButTheSizesNeedsNoRightToLaunch(String version) {
        create(admin, r -> r.launchTemplate(from -> from.launchTemplateId(template)
                .version(version.isEmpty() ? null : version)));
        AutoScalingClient caller = caller();

        caller.updateAutoScalingGroup(r -> r.autoScalingGroupName(group).minSize(0).maxSize(3).desiredCapacity(0));
        caller.setDesiredCapacity(r -> r.autoScalingGroupName(group).desiredCapacity(0));

        List<Consumer<UpdateAutoScalingGroupRequest.Builder>> more = List.of(
                r -> r.defaultCooldown(60),
                r -> r.vpcZoneIdentifier(otherSubnet),
                r -> r.newInstancesProtectedFromScaleIn(true),
                r -> r.launchTemplate(from -> from.launchTemplateId(template).version("$Default")),
                r -> r.launchTemplate(from -> from.launchTemplateId(template)));
        for (Consumer<UpdateAutoScalingGroupRequest.Builder> with : more) {
            assertRefused(RUN, () -> caller.updateAutoScalingGroup(r -> {
                r.autoScalingGroupName(group).maxSize(4);
                with.accept(r);
            }));
        }
        assertEquals(3, admin.describeAutoScalingGroups(r -> r.autoScalingGroupNames(group)).autoScalingGroups()
                .getFirst().maxSize());
    }

    @Test
    void aRefreshNeedsTheRightToLaunchFromTheTemplateItGivesTheGroup() {
        create(admin, r -> r.launchTemplate(from -> from.launchTemplateId(template).version("1")));
        AutoScalingClient caller = caller(allow(RUN, "*"), allow("ec2:CreateTags", "*"),
                deny(RUN, "arn:aws:ec2:us-east-1::image/" + LATER_IMAGE));

        assertRefused(LATER_IMAGE, () -> caller.startInstanceRefresh(r -> r.autoScalingGroupName(group)
                .desiredConfiguration(desired -> desired.launchTemplate(from -> from.version("2")))));
        caller.startInstanceRefresh(r -> r.autoScalingGroupName(group).desiredConfiguration(desired -> desired
                .launchTemplate(from -> from.launchTemplateId(template).version("1"))));

        admin.updateAutoScalingGroup(r -> r.autoScalingGroupName(group).launchTemplate(from -> from
                .launchTemplateId(template).version("$Default")));
        assertRefused(RUN, () -> caller().startInstanceRefresh(r -> r.autoScalingGroupName(group)));
        caller.startInstanceRefresh(r -> r.autoScalingGroupName(group));
    }

    /**
     * "You must have permissions for the following IAM actions: autoscaling:LaunchInstances, ec2:CreateFleet,
     * ec2:DescribeLaunchTemplateVersions", as the guide's page on synchronous provisioning says. Who has them gets
     * as far as the group's sizes.
     */
    @Test
    void whoLaunchesInstancesAtOnceNeedsTheRightsTheGuideLists() {
        String fleet = "ec2:CreateFleet";
        String read = "ec2:DescribeLaunchTemplateVersions";
        create(admin, r -> r.launchTemplate(from -> from.launchTemplateId(template).version("1"))
                .vpcZoneIdentifier(subnet + "," + otherSubnet));

        assertNotAuthorized(read, "*\"", launchAtOnce(caller(allow(fleet, "*")), "us-east-1a"));
        assertNotAuthorized(fleet, "arn:aws:ec2:us-east-1:", launchAtOnce(caller(allow(read, "*")), "us-east-1a"));
        AutoScalingClient first = caller(allow(read, "*"), allow(fleet, "*"),
                deny(fleet, arn("subnet/" + otherSubnet)));
        assertNotAuthorized(fleet, arn("subnet/" + otherSubnet), launchAtOnce(first, "us-east-1b"));
        assertNotAuthorized(fleet, arn("subnet/" + otherSubnet), launchAtOnce(first, null));
        assertNotAuthorized(fleet, arn("launch-template/" + template), launchAtOnce(caller(allow(read, "*"),
                allow(fleet, "*"), deny(fleet, arn("launch-template/" + template))), "us-east-1a"));

        AutoScalingException allowed = launchAtOnce(first, "us-east-1a");
        assertEquals("ValidationError", allowed.awsErrorDetails().errorCode(), allowed.getMessage());
        assertTrue(allowed.getMessage().contains("To launch 2 instances"), allowed.getMessage());
    }

    /** What two instances at once in {@code zone}, one more than the group may have, are refused with. */
    private AutoScalingException launchAtOnce(AutoScalingClient caller, String zone) {
        return assertThrows(AutoScalingException.class, () -> caller.launchInstances(r -> {
            r.autoScalingGroupName(group).requestedCapacity(2).clientToken(UUID.randomUUID().toString());
            if (zone != null) {
                r.availabilityZones(zone);
            }
        }));
    }

    private static void assertNotAuthorized(String action, String resource, AutoScalingException refused) {
        assertEquals("AccessDenied", refused.awsErrorDetails().errorCode(), refused.getMessage());
        assertTrue(refused.getMessage().contains("perform: " + action + " on resource: \"" + resource),
                refused.getMessage());
    }

    private Consumer<CreateAutoScalingGroupRequest.Builder> mixed(String... types) {
        return r -> r.mixedInstancesPolicy(policy -> policy.launchTemplate(launch -> launch
                .launchTemplateSpecification(from -> from.launchTemplateId(template).version("1"))
                .overrides(List.of(types).stream().map(type ->
                        LaunchTemplateOverrides.builder().instanceType(type).build()).toList())));
    }

    private void create(AutoScalingClient caller, Consumer<CreateAutoScalingGroupRequest.Builder> launching) {
        caller.createAutoScalingGroup(r -> {
            r.autoScalingGroupName(group).minSize(0).maxSize(1).desiredCapacity(0).vpcZoneIdentifier(subnet);
            launching.accept(r);
        });
    }

    /** Refused with the text of the guide's troubleshooting page, and what is missing. */
    private static void assertRefused(String named, Runnable call) {
        AutoScalingException refused = assertThrows(AutoScalingException.class, call::run);
        assertEquals("AccessDenied", refused.awsErrorDetails().errorCode(), refused.getMessage());
        assertTrue(refused.getMessage().startsWith("You are not authorized to use launch template: "),
                refused.getMessage());
        assertTrue(refused.getMessage().contains(named), refused.getMessage());
    }

    /** A user who may do anything in Auto Scaling, and what {@code statements} say. */
    private AutoScalingClient caller(String... statements) {
        String user = "launching-" + run + "-" + ++users;
        String iam = EnforcementFixtures.auth(ACCOUNT, "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "launching", EnforcementFixtures.policyOf(
                allow("autoscaling:*", "*") + (statements.length == 0 ? "" : "," + String.join(",", statements))));
        return AwsTestClients.create(AutoScalingClient.builder(), key.accessKeyId(), key.secretAccessKey(), REGION,
                endpoint);
    }

    private static RequestLaunchTemplateData.Builder data(String image) {
        return RequestLaunchTemplateData.builder().imageId(image).instanceType("t3.micro");
    }

    private static String allow(String action, String resource) {
        return EnforcementFixtures.statement("Allow", action, resource);
    }

    private static String deny(String action, String resource) {
        return EnforcementFixtures.statement("Deny", action, resource);
    }

    /** An Allow of {@code action} on {@code resources}, a JSON value, where the tag {@code key} is {@code value}. */
    private static String tagged(String action, String resources, String key, String value) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":" + resources
                + ",\"Condition\":{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    private static String arn(String resource) {
        return "arn:aws:ec2:us-east-1:" + ACCOUNT + ":" + resource;
    }
}
