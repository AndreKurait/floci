package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateInstanceNetworkInterfaceSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateTagSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.PlacementGroup;
import software.amazon.awssdk.services.ec2.model.RequestLaunchTemplateData;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack launches an instance from a launch template only where whoever runs it may make the same RunInstances
 * request: on what the version of the template that it takes gives the instance, and what the instance gives itself.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2LaunchAccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String RUN = "ec2:RunInstances";
    private static final String IMAGE = "ami-12345678";
    private static final String OWN_IMAGE = "ami-0abcdef1234567890";

    private Ec2Client ec2;
    private String vpc;
    private String subnet;
    private List<String> groups;
    private String template;

    /** A launch template of three versions, each with a security group of its own, the second its default one. */
    @BeforeEach
    void makeTemplate() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.20.0.0/16")).vpc().vpcId();
        subnet = subnet("10.20.1.0/24");
        groups = Stream.of("first", "second", "third").map(this::group).toList();
        template = ec2.createLaunchTemplate(request -> request.launchTemplateName(named("launch"))
                .launchTemplateData(data(groups.getFirst()).build())).launchTemplate().launchTemplateId();
        version(data(groups.get(1)));
        version(data(groups.get(2)));
        ec2.modifyLaunchTemplate(request -> request.launchTemplateId(template).defaultVersion("2"));
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {"none,1", "$Default,1", "$Latest,2", "1,0", "2,1"})
    void aLaunchIsCheckedOnTheVersionItTakes(String version, int taken) {
        String own = arn("security-group/" + groups.get(taken));
        String[] others = groups.stream().map(group -> arn("security-group/" + group)).filter(group ->
                !own.equals(group)).map(group -> statement("Deny", RUN, group)).toArray(String[]::new);
        String launched = launch("\"LaunchTemplateId\":\"" + template + "\"", version, "");

        Map<String, String> refused = launcher(statement("Deny", RUN, own));
        assertEquals("UnauthorizedOperation", direct(refused, version));
        assertCreateRefused(refused, launched, RUN, own);
        assertEquals(List.of(), ec2.describeInstances().reservations());
        deleteStack(root);

        Map<String, String> allowed = launcher(others);
        assertEquals("DryRunOperation", direct(allowed, version));
        deploy("CreateStack", allowed, launched, "CREATE_COMPLETE");
    }

    @Test
    void whatTheTemplateGivesIsCheckedWhereTheInstanceGivesNoneOfItsOwn() {
        ec2.createKeyPair(request -> request.keyName(named("template")));
        ec2.createKeyPair(request -> request.keyName(named("own")));
        version(data(groups.get(2)).keyName(named("template")));
        String byName = "\"LaunchTemplateName\":\"" + named("launch") + "\"";
        List<String> given = List.of("arn:aws:ec2:us-east-1::image/" + IMAGE, arn("key-pair/" + named("template")),
                arn("security-group/" + groups.get(2)), arn("subnet/" + subnet));
        for (String resource : Stream.concat(given.stream(), Stream.of(arn("instance/*"), arn("network-interface/*"),
                arn("volume/*"))).toList()) {
            Map<String, String> caller = launcher(statement("Deny", RUN, resource));
            assertEquals("UnauthorizedOperation", direct(caller, "$Latest"), resource);
            assertCreateRefused(caller, launch(byName, "$Latest", ""), RUN, resource);
            deleteStack(root);
        }

        deploy("CreateStack", launcher(given.stream().map(resource -> statement("Deny", RUN, resource))
                .toArray(String[]::new)), launch(byName, "$Latest", """
                ,"ImageId":"%s","KeyName":"%s","NetworkInterfaces":[{"DeviceIndex":0,"SubnetId":"%s","GroupSet":["%s"]}]
                """.formatted(OWN_IMAGE, named("own"), subnet("10.20.2.0/24"), group("own"))), "CREATE_COMPLETE");
    }

    @Test
    void aLaunchIsCheckedOnThePlacementGroupOfItsTemplate() {
        PlacementGroup group = ec2.createPlacementGroup(request -> request.groupName(named("spread"))
                .strategy("spread")).placementGroup();
        version(data(groups.getFirst()).placement(placement -> placement.groupName(group.groupName())));
        version(data(groups.getFirst()).placement(placement -> placement.groupId(group.groupId())));
        String own = arn("placement-group/" + group.groupName());

        for (String version : List.of("4", "5")) {
            String launched = launch("\"LaunchTemplateId\":\"" + template + "\"", version, "");
            Map<String, String> refused = launcher(statement("Deny", RUN, own));
            assertEquals("UnauthorizedOperation", direct(refused, version));
            assertCreateRefused(refused, launched, RUN, own);
            deleteStack(root);
        }

        deploy("CreateStack", launcher(statement("Deny", RUN, arn("placement-group/another"))),
                launch("\"LaunchTemplateId\":\"" + template + "\"", "5", ""), "CREATE_COMPLETE");
        assertEquals(1, ec2.describeInstances(request -> request.filters(filter -> filter
                .name("placement-group-name").values(group.groupName()))).reservations().size());
    }

    @Test
    void aLaunchPassesTheRoleOfItsTemplatesProfile() {
        String role = profile("launched");
        version(data(groups.get(2)).iamInstanceProfile(profile -> profile.name(role)));

        String latest = launch("\"LaunchTemplateId\":\"" + template + "\"", "$Latest", "");
        assertCreateRefused(launcher(), latest, "iam:PassRole", ":role/" + role);
        deleteStack(root);
        deploy("CreateStack", launcher(), launch("\"LaunchTemplateId\":\"" + template + "\"", "3", ""),
                "CREATE_COMPLETE");
        deleteStack(root);
        deploy("CreateStack", launcher(allow("iam:PassRole")), latest, "CREATE_COMPLETE");
    }

    /** The keys a launch has of what it makes and of its launch template hold in a stack too. */
    @Test
    void aLaunchHasTheConditionKeysOfTheSameRequest() {
        String named = "\"LaunchTemplateId\":\"" + template + "\"";
        String large = conditional("Deny", "instance/*", "StringEquals", "ec2:InstanceType", "t3.large");
        assertCreateRefused(launcher(large), launch(named, "1", ""), RUN, arn("instance/*"));
        deleteStack(root);
        deploy("CreateStack", launcher(large), launch(named, "1", ",\"InstanceType\":\"t3.micro\""),
                "CREATE_COMPLETE");
        deleteStack(root);

        String unlisted = conditional("Deny", "security-group/*", "Bool", "ec2:IsLaunchTemplateResource", "false");
        String placed = ",\"NetworkInterfaces\":[{\"DeviceIndex\":0,\"SubnetId\":\"" + subnet + "\",\"GroupSet\":[\""
                + groups.getFirst() + "\"]}]";
        assertCreateRefused(launcher(unlisted), launch(named, "1", placed), RUN, groups.getFirst());
        deleteStack(root);
        deploy("CreateStack", launcher(unlisted), launch(named, "1", ""), "CREATE_COMPLETE");
        deleteStack(root);

        String fromTemplate = "{\"Effect\":\"Allow\",\"Action\":\"" + RUN + "\",\"Resource\":\"*\",\"Condition\":{"
                + "\"ArnLike\":{\"ec2:LaunchTemplate\":\"" + arn("launch-template/" + template) + "\"}}}";
        assertCreateRefused(caller(STACKS_ONLY, fromTemplate), resource("AWS::EC2::Instance", "\"ImageId\":\"" + IMAGE
                + "\",\"InstanceType\":\"t3.micro\""), RUN, "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, fromTemplate), launch(named, "1", ""), "CREATE_COMPLETE");
    }

    /**
     * The keys of the metadata options, the market and the public address of a launch, which no member of what it makes
     * is named as, hold in a stack too, and a change of the options is checked on those it asks for.
     */
    @Test
    void aLaunchIsCheckedOnItsMetadataOptionsItsMarketAndItsPublicAddress() {
        String named = "\"LaunchTemplateId\":\"" + template + "\"";
        String tokens = conditional("Deny", "instance/*", "StringNotEquals", "ec2:MetadataHttpTokens", "required");
        String required = ",\"MetadataOptions\":{\"HttpTokens\":\"required\"}";
        assertCreateRefused(launcher(tokens), launch(named, "1", ""), RUN, arn("instance/*"));
        deleteStack(root);
        deploy("CreateStack", launcher(tokens), launch(named, "1", required), "CREATE_COMPLETE");
        String change = "ec2:ModifyInstanceMetadataOptions";
        Map<String, String> keeping = launcher(allow(change), tokens.replace(RUN, change));
        // Without its options an instance has those of a launch that gives none again.
        for (String options : List.of(required.replace("required", "optional"), "")) {
            deploy("UpdateStack", keeping, launch(named, "1", options), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: " + change));
        }
        deploy("UpdateStack", keeping, launch(named, "1", required.replace("}", ",\"HttpPutResponseHopLimit\":2}")),
                "UPDATE_COMPLETE");
        deleteStack(root);

        version(data(groups.getFirst()).instanceMarketOptions(market -> market.marketType("spot")));
        String onDemand = conditional("Deny", "instance/*", "StringNotEquals", "ec2:InstanceMarketType", "on-demand");
        assertEquals("UnauthorizedOperation", direct(launcher(onDemand), "4"));
        assertCreateRefused(launcher(onDemand), launch(named, "4", ""), RUN, arn("instance/*"));
        deleteStack(root);
        deploy("CreateStack", launcher(onDemand), launch(named, "1", ""), "CREATE_COMPLETE");
        deleteStack(root);

        String placed = ",\"NetworkInterfaces\":[{\"DeviceIndex\":\"0\",\"SubnetId\":\"" + subnet
                + "\",\"AssociatePublicIpAddress\":%s}]";
        String closed = conditional("Deny", "network-interface/*", "Bool", "ec2:AssociatePublicIpAddress", "true");
        assertCreateRefused(launcher(closed), launch(named, "1", placed.formatted("true")), RUN,
                arn("network-interface/*"));
        deleteStack(root);
        deploy("CreateStack", launcher(closed), launch(named, "1", placed.formatted("false")), "CREATE_COMPLETE");
        deleteStack(root);

        // An instance without options of its own again takes its template's, not what it has.
        version(data(groups.getFirst()).metadataOptions(options -> options.httpTokens("required")));
        deploy("CreateStack", root, launch(named, "5", required.replace("required", "optional")), "CREATE_COMPLETE");
        deploy("UpdateStack", keeping, launch(named, "5", ""), "UPDATE_COMPLETE");
    }

    /** By the names of groups of the default VPC, or references to groups the stack makes there. */
    @Test
    void anInstanceHasTheGroupsItNamesAndIsCheckedOnThem() {
        String web = ec2.createSecurityGroup(request -> request.groupName(named("web")).description("web")).groupId();
        String usual = ec2.describeSecurityGroups(request -> request.filters(filter -> filter.name("group-name")
                .values("default"))).securityGroups().stream().filter(group -> !vpc.equals(group.vpcId()))
                .findFirst().orElseThrow().groupId();
        String named = resource("AWS::EC2::Instance", "\"ImageId\":\"" + IMAGE + "\",\"SecurityGroups\":[\""
                + named("web") + "\"]");
        assertCreateRefused(launcher(statement("Deny", RUN, arn("security-group/" + web))), named, RUN,
                arn("security-group/" + web));
        deleteStack(root);
        deploy("CreateStack", launcher(statement("Deny", RUN, arn("security-group/" + usual))), named,
                "CREATE_COMPLETE");
        assertEquals(Set.of(web), groupsHeld());
        deleteStack(root);

        deploy("CreateStack", root, named.replace("\"SecurityGroups\"", "\"SubnetId\":\"" + subnet
                + "\",\"SecurityGroups\""), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("The parameter groupName cannot be used with the parameter subnet"));
        deleteStack(root);

        String made = """
                {"Resources":{"Open":{"Type":"AWS::EC2::SecurityGroup","Properties":{"GroupDescription":"open"}},
                 "Own":{"Type":"AWS::EC2::Instance","Properties":{"ImageId":"%s","SecurityGroups":[{"Ref":"Open"}%s]}}}}
                """;
        deploy("CreateStack", root, made.formatted(IMAGE, ""), "CREATE_COMPLETE");
        Set<String> open = groupsHeld();
        assertEquals(1, open.size());
        assertThat(open, not(hasItem(usual)));
        String before = instances().getFirst();
        deploy("UpdateStack", root, made.formatted(IMAGE, ",\"" + named("web") + "\""), "UPDATE_COMPLETE");
        assertThat(instances(), not(hasItem(before)));
        assertEquals(Stream.concat(open.stream(), Stream.of(web)).collect(Collectors.toSet()), groupsHeld());
    }

    /** A launch template of a stack names groups too, or refers to them, and its instance is launched with them. */
    @Test
    void aTemplateOfAStackGivesItsInstanceTheGroupsItNames() {
        String web = ec2.createSecurityGroup(request -> request.groupName(named("web")).description("web")).groupId();
        String made = """
                {"Resources":{"Open":{"Type":"AWS::EC2::SecurityGroup","Properties":{"GroupDescription":"open"}},
                 "Of":{"Type":"AWS::EC2::LaunchTemplate","Properties":{"LaunchTemplateData":{"ImageId":"%s",
                   "SecurityGroups":["%s"%s]}}},
                 "Own":{"Type":"AWS::EC2::Instance","Properties":{"LaunchTemplate":{"LaunchTemplateId":{"Ref":"Of"},
                   "Version":{"Fn::GetAtt":["Of","LatestVersionNumber"]}}}}}}
                """;
        deploy("CreateStack", root, made.formatted(IMAGE, named("web"), ""), "CREATE_COMPLETE");
        assertEquals(Set.of(web), groupsHeld());
        deploy("UpdateStack", root, made.formatted(IMAGE, named("web"), ",{\"Ref\":\"Open\"}"), "UPDATE_COMPLETE");
        assertThat(groupsHeld(), hasItem(web));
        assertEquals(2, groupsHeld().size());
        deleteStack(root);

        String own = arn("security-group/" + web);
        assertCreateRefused(launcher(allow("ec2:CreateLaunchTemplate", "ec2:DeleteLaunchTemplate", "ec2:CreateTags",
                "ec2:CreateSecurityGroup", "ec2:DeleteSecurityGroup", "ec2:DescribeSecurityGroups"),
                statement("Deny", RUN, own)), made.formatted(IMAGE, named("web"), ""), RUN, own);
    }

    private Set<String> groupsHeld() {
        return ec2.describeInstances(request -> request.instanceIds(instances())).reservations().getFirst()
                .instances().getFirst().securityGroups().stream().map(GroupIdentifier::groupId)
                .collect(Collectors.toSet());
    }

    /** By the profile a stack's instance names, or its template does. */
    @Test
    void aLaunchIsCheckedOnTheProfileOfItsInstance() {
        String named = "\"LaunchTemplateId\":\"" + template + "\"";
        String web = profile("web");
        String other = profile("other");
        version(data(groups.getFirst()).iamInstanceProfile(profile -> profile.name(web)));
        Map<String, String> caller = launcher(allow("iam:PassRole"), conditional("Deny", "instance/*", "ArnNotLike",
                "ec2:InstanceProfile", "arn:aws:iam::" + account + ":instance-profile/" + web));

        assertCreateRefused(caller, launch(named, "4", ",\"IamInstanceProfile\":\"" + other + "\""), RUN,
                arn("instance/*"));
        deleteStack(root);
        deploy("CreateStack", caller, launch(named, "4", ""), "CREATE_COMPLETE");
        deleteStack(root);
        deploy("CreateStack", caller, launch(named, "1", ",\"IamInstanceProfile\":\"" + web + "\""),
                "CREATE_COMPLETE");
    }

    /** A stack's key pair by the type it asks for, and its change of an instance's profile by the new one. */
    @Test
    void aKeyPairAndANewProfileOfAStackAreCheckedOnWhatTheyAskFor() {
        String curves = "{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateKeyPair\",\"Resource\":\"*\",\"Condition\":{"
                + "\"StringEquals\":{\"ec2:KeyPairType\":\"ed25519\"}}}";
        String others = allow("ec2:DeleteKeyPair", "ssm:PutParameter", "ssm:DeleteParameter", "ssm:GetParameters",
                "ssm:AddTagsToResource", "ec2:CreateTags");
        Map<String, String> caller = caller(STACKS_ONLY, curves, others);
        String pair = "\"KeyName\":\"" + named("pair") + "\"";
        String curved = resource("AWS::EC2::KeyPair", pair + ",\"KeyType\":\"ed25519\"");
        assertCreateRefused(caller, resource("AWS::EC2::KeyPair", pair), "ec2:CreateKeyPair", ":key-pair/");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:CreateKeyPair"), curves.replace("Allow", "Deny"), others),
                curved, "ec2:CreateKeyPair", ":key-pair/");
        deleteStack(root);
        deploy("CreateStack", caller, curved, "CREATE_COMPLETE");
        deleteStack(root);

        String named = "\"LaunchTemplateId\":\"" + template + "\"";
        String profile = ",\"IamInstanceProfile\":\"%s\"";
        String web = profile("web");
        String other = profile("other");
        String further = profile("further");
        String replace = "ec2:ReplaceIamInstanceProfileAssociation";
        deploy("CreateStack", root, launch(named, "1", profile.formatted(web)), "CREATE_COMPLETE");
        Map<String, String> changer = launcher(allow("iam:PassRole", "iam:GetInstanceProfile"),
                conditional("Allow", "instance/*", "ArnLike", "ec2:NewInstanceProfile",
                        "arn:aws:iam::" + account + ":instance-profile/" + other).replace(RUN, replace));
        deploy("UpdateStack", changer, launch(named, "1", profile.formatted(further)), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + replace));
        deploy("UpdateStack", changer, launch(named, "1", profile.formatted(other)), "UPDATE_COMPLETE");
    }

    /** An instance without a profile has no {@code ec2:InstanceProfile}, in a stack's request as in a direct one. */
    @Test
    void anInstanceIsDeletedOnlyWhereItHasTheProfileThePolicyNames() {
        String named = "\"LaunchTemplateId\":\"" + template + "\"";
        String web = profile("web");
        String terminate = "ec2:TerminateInstances";
        Map<String, String> caller = caller(STACKS_ONLY, conditional("Allow", "instance/*", "ArnLike",
                "ec2:InstanceProfile", "arn:aws:iam::" + account + ":instance-profile/*").replace(RUN, terminate));
        deploy("CreateStack", root, launch(named, "1", ""), "CREATE_COMPLETE");

        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + terminate));

        deleteStack(root);
        deploy("CreateStack", root, launch(named, "1", ",\"IamInstanceProfile\":\"" + web + "\""),
                "CREATE_COMPLETE");
        deleteStack(caller);
    }

    /** The name of an instance profile holding a role of that name. */
    private String profile(String stem) {
        String name = named(stem);
        EnforcementFixtures.createRole(cleanup, port(), account, "/", name, TRUST_EC2, NOTHING);
        iam("CreateInstanceProfile", "InstanceProfileName", name).statusCode(200);
        iam("AddRoleToInstanceProfile", "InstanceProfileName", name, "RoleName", name).statusCode(200);
        cleanup.register(() -> {
            iam("RemoveRoleFromInstanceProfile", "InstanceProfileName", name, "RoleName", name);
            iam("DeleteInstanceProfile", "InstanceProfileName", name);
        });
        return name;
    }

    /** AWS does not say which tags of a stack its request has, so a condition on one never refuses it. */
    @Test
    void aTagOfTheStackMayBeInTheRequest() {
        String launched = launch("\"LaunchTemplateId\":\"" + template + "\"", "1",
                ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]");
        assertCreateRefused(launcher(allow("ec2:CreateTags"),
                conditional("Deny", "instance/*", "StringEquals", "aws:RequestTag/team", "red")), launched, RUN,
                arn("instance/*"));
        deleteStack(root);

        Map<String, String> caller = caller(STACKS_ONLY, allow("ec2:CreateTags"),
                "{\"Effect\":\"Allow\",\"Action\":\"" + RUN + "\",\"NotResource\":\"" + arn("instance/*") + "\"}",
                conditional("Allow", "instance/*", "StringEquals", "aws:RequestTag/cost", "7"));
        assertCreateRefused(caller, launched, RUN, arn("instance/*"));
        deleteStack(root);
        cfn("CreateStack", caller).formParam("TemplateBody", launched).formParam("Tags.member.1.Key", "cost")
                .formParam("Tags.member.1.Value", "7").when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", root.get("Authorization"));
    }

    /** The volumes of a launch have no tags where only the instance has some, in a stack as in the direct request. */
    @Test
    void theTagsOfAnInstanceAreNotThoseOfItsVolumes() {
        String launched = launch("\"LaunchTemplateId\":\"" + template + "\"", "1",
                ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]");
        String[] tag = {"TagSpecification.1.ResourceType", "instance", "TagSpecification.1.Tag.1.Key", "team",
                "TagSpecification.1.Tag.1.Value", "red"};
        Map<String, String> wanted = taggedOn("volume/*");
        assertEquals("UnauthorizedOperation", direct(wanted, "1", tag));
        assertCreateRefused(wanted, launched, RUN, arn("volume/*"));
        deleteStack(root);

        Map<String, String> met = taggedOn("instance/*");
        assertEquals("DryRunOperation", direct(met, "1", tag));
        deploy("CreateStack", met, launched, "CREATE_COMPLETE");
    }

    /** With PropagateTagsToVolumeOnCreation the volumes a launch makes get the instance's tags, with their checks. */
    @Test
    void aLaunchThatTagsItsVolumesIsCheckedOnThem() {
        String named = "\"LaunchTemplateId\":\"" + template + "\"";
        String tagged = ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]";
        String onVolumes = launch(named, "1", tagged + ",\"PropagateTagsToVolumeOnCreation\":true");
        Map<String, String> instances = launcher(statement("Allow", "ec2:CreateTags", arn("instance/*")));
        assertCreateRefused(instances, onVolumes, "ec2:CreateTags", arn("volume/*"));
        deleteStack(root);
        deploy("CreateStack", instances, launch(named, "1", tagged), "CREATE_COMPLETE");
        deleteStack(root);

        deploy("CreateStack", taggedOn("volume/*"), onVolumes, "CREATE_COMPLETE");
    }

    /**
     * A stack's launch from a template that tags what it makes needs the right to tag it and is checked with those
     * tags, as the direct one is.
     */
    @Test
    void theTagsOfTheTemplateNeedTheRightToTag() {
        version(data(groups.getFirst()).tagSpecifications(LaunchTemplateTagSpecificationRequest.builder()
                .resourceType("volume").tags(tag -> tag.key("team").value("red")).build()));
        String named = "\"LaunchTemplateId\":\"" + template + "\"";
        Map<String, String> instances = launcher(statement("Allow", "ec2:CreateTags", arn("instance/*")));

        assertEquals("UnauthorizedOperation", direct(instances, "4"));
        assertCreateRefused(instances, launch(named, "4", ""), "ec2:CreateTags", arn("volume/*"));
        deleteStack(root);
        deploy("CreateStack", instances, launch(named, "3", ""), "CREATE_COMPLETE");
        deleteStack(root);

        Map<String, String> volumes = launcher(statement("Allow", "ec2:CreateTags", arn("volume/*")));
        assertEquals("DryRunOperation", direct(volumes, "4"));
        deploy("CreateStack", volumes, launch(named, "4", ""), "CREATE_COMPLETE");
        deleteStack(root);

        // The launch itself has them too.
        Map<String, String> tagged = taggedOn("volume/*");
        assertEquals("UnauthorizedOperation", direct(tagged, "1"));
        assertEquals("DryRunOperation", direct(tagged, "4"));
        assertCreateRefused(tagged, launch(named, "1", ""), RUN, arn("volume/*"));
        deleteStack(root);
        deploy("CreateStack", tagged, launch(named, "4", ""), "CREATE_COMPLETE");
    }

    /** An update that replaces the instance launches another one, from the version the template names by then. */
    @Test
    void aReplacementIsCheckedAsALaunch() {
        String named = "\"LaunchTemplateId\":\"" + template + "\"";
        deploy("CreateStack", root, launch(named, "1", ""), "CREATE_COMPLETE");
        String before = instances().getFirst();
        String moved = launch(named, "$Latest", ",\"ImageId\":\"" + OWN_IMAGE + "\"");
        String group = arn("security-group/" + groups.get(2));

        deploy("UpdateStack", launcher(allow("ec2:TerminateInstances"), statement("Deny", RUN, group)), moved,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(
                "is not authorized to perform: " + RUN + " on resource: " + group));
        assertEquals(List.of(before), instances());
        deploy("UpdateStack", launcher(allow("ec2:TerminateInstances"), statement("Deny", RUN,
                arn("security-group/" + groups.getFirst()))), moved, "UPDATE_COMPLETE");
        assertEquals(List.of(groups.get(2)), ec2.describeInstances(request -> request.instanceIds(instances()))
                .reservations().getFirst().instances().getFirst().securityGroups().stream()
                .map(held -> held.groupId()).toList());
    }

    /**
     * A stack makes a group, or changes it, only where whoever runs it may launch from the templates it names, as Auto
     * Scaling requires of the same request made directly.
     */
    @Test
    void aGroupIsCheckedForTheLaunchesFromTheTemplatesItNames() {
        String first = arn("security-group/" + groups.getFirst());
        String second = arn("security-group/" + groups.get(1));
        String own = "\"LaunchTemplate\":{\"LaunchTemplateId\":\"" + template + "\",\"Version\":\"%s\"}";
        String mixed = "\"MixedInstancesPolicy\":{\"LaunchTemplate\":{\"LaunchTemplateSpecification\":{"
                + "\"LaunchTemplateId\":\"" + template + "\",\"Version\":\"1\"},"
                + "\"Overrides\":[{\"InstanceType\":\"t3.small\"},{\"InstanceType\":\"m5.large\"}]}}";
        Map<String, String> notFirst = launcher(allow("autoscaling:*"), statement("Deny", RUN, first));
        assertCreateRefused(notFirst, scaling(own.formatted("1"), 1), RUN, first);
        deleteStack(root);
        assertCreateRefused(notFirst, scaling(mixed, 1), RUN, first);
        deleteStack(root);
        assertCreateRefused(launcher(allow("autoscaling:*"), conditional("Deny", "instance/*", "StringEquals",
                "ec2:InstanceType", "m5.large")), scaling(mixed, 1), RUN, arn("instance/*"));
        deleteStack(root);

        Map<String, String> notSecond = launcher(allow("autoscaling:*"), statement("Deny", RUN, second));
        deploy("CreateStack", notSecond, scaling(own.formatted("1"), 1), "CREATE_COMPLETE");
        deploy("UpdateStack", notSecond, scaling(own.formatted("2"), 1), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), allOf(
                containsString("You are not authorized to use launch template: " + template),
                containsString("is not authorized to perform: " + RUN + " on resource: " + second)));
        deploy("UpdateStack", notSecond, scaling(own.formatted("1"), 2), "UPDATE_COMPLETE");
    }

    /** The launches of a stack's group have the tags it gives its instances. */
    @Test
    void aGroupsLaunchHasTheTagsItsInstancesGet() {
        String group = "\"LaunchTemplate\":{\"LaunchTemplateId\":\"" + template + "\",\"Version\":\"1\"},"
                + "\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\",\"PropagateAtLaunch\":%s}]";
        Map<String, String> caller = caller(STACKS_ONLY, allow("autoscaling:*"), "{\"Effect\":\"Allow\",\"Action\":\""
                + RUN + "\",\"NotResource\":\"" + arn("instance/*") + "\"}",
                conditional("Allow", "instance/*", "StringEquals", "aws:RequestTag/team", "red"));

        assertCreateRefused(caller, scaling(group.formatted("false"), 1), RUN, arn("instance/*"));
        deleteStack(root);
        deploy("CreateStack", caller, scaling(group.formatted("true"), 1), "CREATE_COMPLETE");
    }

    private String scaling(String template, int most) {
        return resource("AWS::AutoScaling::AutoScalingGroup", template + ",\"MinSize\":\"0\",\"MaxSize\":\"" + most
                + "\",\"DesiredCapacity\":\"0\",\"VPCZoneIdentifier\":[\"" + subnet + "\"]");
    }

    /** The instances of the account that were not terminated. */
    private List<String> instances() {
        return ec2.describeInstances().reservations().stream().flatMap(made -> made.instances().stream())
                .filter(instance -> !"terminated".equals(instance.state().nameAsString()))
                .map(instance -> instance.instanceId()).collect(Collectors.toList());
    }

    /** What EC2 answers a dry run of the same launch made directly. */
    private String direct(Map<String, String> caller, String version, String... further) {
        String authorization = caller.get("Authorization").replace("/cloudformation/", "/ec2/");
        String[] launch = {"MinCount", "1", "MaxCount", "1", "DryRun", "true", "LaunchTemplate.LaunchTemplateId",
                template};
        String[] versioned = version == null ? launch : Stream.concat(Stream.of(launch),
                Stream.of("LaunchTemplate.Version", version)).toArray(String[]::new);
        return EnforcementFixtures.query(port(), authorization, "RunInstances", Stream.concat(Stream.of(versioned),
                        Stream.of(further)).toArray(String[]::new)).extract().xmlPath()
                .getString("Response.Errors.Error.Code");
    }

    /** The headers of a user who may launch anything from any template but for what {@code statements} say. */
    private Map<String, String> launcher(String... statements) {
        return caller(Stream.concat(Stream.of(STACKS_ONLY, allow(RUN)), Stream.of(statements)).toArray(String[]::new));
    }

    /** The headers of a user who may launch anything, but {@code resource} only with the tag team=red. */
    private Map<String, String> taggedOn(String resource) {
        return caller(STACKS_ONLY, allow("ec2:CreateTags"), "{\"Effect\":\"Allow\",\"Action\":\"" + RUN
                + "\",\"NotResource\":\"" + arn(resource) + "\"}",
                conditional("Allow", resource, "StringEquals", "aws:RequestTag/team", "red"));
    }

    private static String launch(String template, String version, String properties) {
        return resource("AWS::EC2::Instance", "\"LaunchTemplate\":{" + template
                + (version == null ? "" : ",\"Version\":\"" + version + "\"") + "}" + properties);
    }

    private String conditional(String effect, String resource, String operator, String key, String value) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + RUN + "\",\"Resource\":\"" + arn(resource)
                + "\",\"Condition\":{\"" + operator + "\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    private RequestLaunchTemplateData.Builder data(String group) {
        return RequestLaunchTemplateData.builder().imageId(IMAGE).instanceType(InstanceType.T3_LARGE)
                .networkInterfaces(LaunchTemplateInstanceNetworkInterfaceSpecificationRequest.builder().deviceIndex(0)
                        .subnetId(subnet).groups(group).build());
    }

    private void version(RequestLaunchTemplateData.Builder data) {
        ec2.createLaunchTemplateVersion(request -> request.launchTemplateId(template)
                .launchTemplateData(data.build()));
    }

    private String subnet(String cidr) {
        return ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr)).subnet().subnetId();
    }

    private String group(String name) {
        return ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(named(name)).description("launch"))
                .groupId();
    }

    private String named(String name) {
        return name + "-" + suffix;
    }

    private String arn(String resource) {
        return "arn:aws:ec2:us-east-1:" + account + ":" + resource;
    }
}
