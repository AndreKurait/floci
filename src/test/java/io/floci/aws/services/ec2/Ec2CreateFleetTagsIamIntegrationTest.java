package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateFleetRequest;
import software.amazon.awssdk.services.ec2.model.CreateFleetResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateTagSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each launch of a fleet is checked as {@code ec2:RunInstances} with the tags it gives what it makes: those of the
 * fleet's request over those of its launch template.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2CreateFleetTagsIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "ami-12345678";
    private static final String PREFIX = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":";
    private static final String CLUSTER_KEY = "eks:eks-cluster-name";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},
            "Action":"sts:AssumeRole"}]}""";

    /**
     * What AWS's managed policy AmazonEKSComputePolicy says of launching a cluster's nodes
     * (https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AmazonEKSComputePolicy.html).
     */
    private static final String MANAGED = """
            {"Version":"2012-10-17","Statement":[
            {"Effect":"Allow","Action":["ec2:CreateFleet","ec2:RunInstances"],"Resource":[
            "arn:aws:ec2:*:*:placement-group/*","arn:aws:ec2:*:*:capacity-reservation/*","arn:aws:ec2:*::image/*",
            "arn:aws:ec2:*:*:security-group/*","arn:aws:ec2:*:*:subnet/*"]},
            {"Effect":"Allow","Action":["ec2:CreateFleet","ec2:RunInstances"],
            "Resource":"arn:aws:ec2:*:*:launch-template/*","Condition":{"StringEquals":{
            "aws:ResourceTag/eks:eks-cluster-name":"${aws:PrincipalTag/eks:eks-cluster-name}"}}},
            {"Effect":"Allow","Action":["ec2:CreateFleet","ec2:RunInstances","ec2:CreateLaunchTemplate"],
            "Resource":"*","Condition":{"StringEquals":{
            "aws:RequestTag/eks:eks-cluster-name":"${aws:PrincipalTag/eks:eks-cluster-name}"},"StringLike":{
            "aws:RequestTag/eks:kubernetes-node-class-name":"*","aws:RequestTag/eks:kubernetes-node-pool-name":"*"},
            "ForAllValues:StringLike":{"aws:TagKeys":["eks:eks-cluster-name","eks:kubernetes-node-class-name",
            "eks:kubernetes-node-pool-name","kubernetes.io/cluster/*"]}}},
            {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*","Condition":{"StringEquals":{
            "ec2:CreateAction":["CreateFleet","RunInstances","CreateLaunchTemplate"]}}},
            {"Effect":"Allow","Action":"iam:PassRole","Resource":"*","Condition":{"StringEquals":{
            "iam:PassedToService":["ec2.amazonaws.com","ec2.amazonaws.com.cn"]}}}]}
            """;

    /** What a controller of the cluster's own is given, that launches nodes the same way: each type it makes named. */
    private static final String CONTROLLER = """
            {"Version":"2012-10-17","Statement":[
            {"Effect":"Allow","Action":["ec2:RunInstances","ec2:CreateFleet"],"Resource":[
            "arn:aws:ec2:us-east-1::image/*","arn:aws:ec2:us-east-1::snapshot/*",
            "arn:aws:ec2:us-east-1:*:security-group/*","arn:aws:ec2:us-east-1:*:subnet/*",
            "arn:aws:ec2:us-east-1:*:capacity-reservation/*","arn:aws:ec2:us-east-1:*:placement-group/*"]},
            {"Effect":"Allow","Action":["ec2:RunInstances","ec2:CreateFleet"],
            "Resource":"arn:aws:ec2:us-east-1:*:launch-template/*","Condition":{
            "StringEquals":{"aws:ResourceTag/kubernetes.io/cluster/web":"owned"},
            "StringLike":{"aws:ResourceTag/karpenter.sh/nodepool":"*"}}},
            {"Effect":"Allow","Action":["ec2:RunInstances","ec2:CreateFleet","ec2:CreateLaunchTemplate"],"Resource":[
            "arn:aws:ec2:us-east-1:*:fleet/*","arn:aws:ec2:us-east-1:*:instance/*",
            "arn:aws:ec2:us-east-1:*:volume/*","arn:aws:ec2:us-east-1:*:network-interface/*",
            "arn:aws:ec2:us-east-1:*:launch-template/*","arn:aws:ec2:us-east-1:*:spot-instances-request/*"],
            "Condition":{"StringEquals":{"aws:RequestTag/kubernetes.io/cluster/web":"owned",
            "aws:RequestTag/eks:eks-cluster-name":"web"},"StringLike":{"aws:RequestTag/karpenter.sh/nodepool":"*"}}},
            {"Effect":"Allow","Action":"ec2:CreateTags","Resource":[
            "arn:aws:ec2:us-east-1:*:fleet/*","arn:aws:ec2:us-east-1:*:instance/*",
            "arn:aws:ec2:us-east-1:*:volume/*","arn:aws:ec2:us-east-1:*:network-interface/*",
            "arn:aws:ec2:us-east-1:*:launch-template/*","arn:aws:ec2:us-east-1:*:spot-instances-request/*"],
            "Condition":{"StringEquals":{"aws:RequestTag/kubernetes.io/cluster/web":"owned",
            "aws:RequestTag/eks:eks-cluster-name":"web","ec2:CreateAction":["RunInstances","CreateFleet",
            "CreateLaunchTemplate"]},"StringLike":{"aws:RequestTag/karpenter.sh/nodepool":"*"}}},
            {"Effect":"Allow","Action":"iam:PassRole","Resource":"arn:aws:iam::000000000000:role/ecsInstanceRole-*",
            "Condition":{"StringEquals":{"iam:PassedToService":["ec2.amazonaws.com","ec2.amazonaws.com.cn"]}}}]}
            """;

    @TestHTTPResource("/")
    URI endpoint;

    private final String name = "fleet-tags-" + UUID.randomUUID().toString().substring(0, 8);
    /** Named as AWS's managed policy for ECS Managed Instances lets the role of an instance be. */
    private final String role = "ecsInstanceRole-" + name;
    private final List<String> templates = new ArrayList<>();
    private Ec2Client admin;
    private IamClient iam;

    @BeforeEach
    void makeInstanceProfile() {
        admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
        iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint);
        iam.createRole(r -> r.roleName(role).assumeRolePolicyDocument(TRUST));
        iam.createInstanceProfile(r -> r.instanceProfileName(name));
        iam.addRoleToInstanceProfile(r -> r.instanceProfileName(name).roleName(role));
    }

    @AfterEach
    void deleteWhatWasMade() {
        templates.forEach(template -> admin.deleteLaunchTemplate(r -> r.launchTemplateId(template)));
        iam.removeRoleFromInstanceProfile(r -> r.instanceProfileName(name).roleName(role));
        iam.deleteInstanceProfile(r -> r.instanceProfileName(name));
        iam.deleteRole(r -> r.roleName(role));
        iam.close();
        admin.close();
    }

    @Test
    void theManagedPolicyForNodesLaunchesThemOnlyWithTheirTags() throws Exception {
        assertLaunchesOnlyTagged(MANAGED, Map.of(CLUSTER_KEY, "web", "eks:kubernetes-node-class-name", "default",
                "eks:kubernetes-node-pool-name", "system"));
    }

    @Test
    void aControllersPolicyLaunchesNodesOnlyWithTheirTags() throws Exception {
        assertLaunchesOnlyTagged(CONTROLLER, Map.of(CLUSTER_KEY, "web", "kubernetes.io/cluster/web", "owned",
                "karpenter.sh/nodepool", "default"));
    }

    /**
     * AWS's managed policy AmazonECSInfrastructureRolePolicyForManagedInstances, whole: it names each type a launch
     * makes with the tag, and those it only uses without.
     */
    @Test
    void theManagedPolicyForEcsInstancesLaunchesThemOnlyWithTheirTag() throws Exception {
        String policy = "arn:aws:iam::aws:policy/AmazonECSInfrastructureRolePolicyForManagedInstances";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "fleet-tags-")) {
            iam.attachUserPolicy(r -> r.userName(user.name()).policyArn(policy));
            try {
                assertLaunchesOnlyTagged(user, "AmazonECSManaged", Map.of("AmazonECSManaged", "true"));
            } finally {
                iam.detachUserPolicy(r -> r.userName(user.name()).policyArn(policy));
            }
        }
    }

    /** A Deny on a tag holds for what a launch makes with it, whether the template gives the tag or the request. */
    @ParameterizedTest
    @ValueSource(strings = {"volume", "network-interface"})
    void aDenyOnATagHoldsForWhatALaunchMakes(String type) throws Exception {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\"ec2:*\","
                + "\"iam:PassRole\"],\"Resource\":\"*\"},{\"Effect\":\"Deny\",\"Action\":\"ec2:RunInstances\","
                + "\"Resource\":\"" + PREFIX + type + "/*\",\"Condition\":{\"StringEquals\":{"
                + "\"aws:RequestTag/team\":\"red\"}}}]}";
        Map<String, String> red = Map.of("team", "red");
        Map<String, String> blue = Map.of("team", "blue");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "fleet-tags-", "launch", policy);
                Ec2Client caller = client(user)) {
            String redTemplate = template(caller, Map.of(), type, red);
            String plain = template(caller, Map.of(), type, Map.of());

            assertEquals("UnauthorizedOperation", dryRun(caller, redTemplate));
            assertEquals("DryRunOperation", dryRun(caller, plain));
            assertEquals("UnauthorizedOperation", dryRun(caller, plain, tags(type, red)));
            // The request's tag goes over the template's, and one of the fleet itself is no launch's.
            assertEquals("DryRunOperation", dryRun(caller, redTemplate, tags(type, blue)));
            assertEquals("DryRunOperation", dryRun(caller, plain, tags("fleet", red)));
        }
    }

    /** {@link #assertLaunchesOnlyTagged(SignedIamUsers.User, String, Map)} for a cluster's user with {@code policy}. */
    private void assertLaunchesOnlyTagged(String policy, Map<String, String> tags) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "fleet-tags-", "launch", policy)) {
            iam.tagUser(r -> r.userName(user.name()).tags(tag -> tag.key(CLUSTER_KEY).value("web")));
            assertLaunchesOnlyTagged(user, CLUSTER_KEY, tags);
        }
    }

    /**
     * {@code user} makes a launch template and an instant fleet that launches a node from it, each with {@code tags}
     * on what they make, and none that lacks them, or has another value of {@code key}, on one of these.
     */
    private void assertLaunchesOnlyTagged(SignedIamUsers.User user, String key, Map<String, String> tags) {
        TagSpecification[] all = {tags("instance", tags), tags("volume", tags), tags("fleet", tags)};
        Map<String, String> foreign = new HashMap<>(tags);
        foreign.put(key, "other");
        try (Ec2Client caller = client(user)) {
            String template = template(caller, tags, "network-interface", tags);
            String untagged = template(caller, tags, "network-interface", Map.of());

            CreateFleetResponse made = caller.createFleet(fleet(template, all).build());
            assertTrue(made.errors().isEmpty(), made.toString());
            String node = made.instances().getFirst().instanceIds().getFirst();
            assertTrue(admin.describeInstances(r -> r.instanceIds(node)).reservations().getFirst().instances()
                    .getFirst().tags().containsAll(ec2Tags(tags)));
            admin.terminateInstances(r -> r.instanceIds(node));

            assertEquals("UnauthorizedOperation", dryRun(caller, untagged, all));
            for (int left = 0; left < all.length; left++) {
                TagSpecification without = all[left];
                assertEquals("UnauthorizedOperation", dryRun(caller, template, Stream.of(all)
                        .filter(each -> each != without).toArray(TagSpecification[]::new)), without.toString());
            }
            assertEquals("UnauthorizedOperation", dryRun(caller, template, all[0], tags("volume", foreign), all[2]));
            assertEquals("UnauthorizedOperation", dryRun(caller,
                    template(caller, tags, "network-interface", foreign), all));
        }
    }

    /** The launch template {@code caller} makes with the tags {@code own}, giving each {@code type} {@code tags}. */
    private String template(Ec2Client caller, Map<String, String> own, String type, Map<String, String> tags) {
        String template = caller.createLaunchTemplate(r -> {
            r.launchTemplateName(name + "-" + templates.size()).launchTemplateData(data -> {
                data.imageId(IMAGE).iamInstanceProfile(profile -> profile.name(name))
                        .securityGroupIds(Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT))
                        .blockDeviceMappings(device -> device.deviceName("/dev/xvda").ebs(ebs -> ebs.volumeSize(20)
                                .encrypted(true)));
                if (!tags.isEmpty()) {
                    data.tagSpecifications(LaunchTemplateTagSpecificationRequest.builder().resourceType(type)
                            .tags(ec2Tags(tags)).build());
                }
            });
            if (!own.isEmpty()) {
                r.tagSpecifications(tags("launch-template", own));
            }
        }).launchTemplate().launchTemplateId();
        templates.add(template);
        return template;
    }

    private static CreateFleetRequest.Builder fleet(String template, TagSpecification... tags) {
        return CreateFleetRequest.builder().type("instant").tagSpecifications(tags)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(1).defaultTargetCapacityType("on-demand"))
                .launchTemplateConfigs(config -> config
                        .launchTemplateSpecification(from -> from.launchTemplateId(template).version("$Latest"))
                        .overrides(override -> override.instanceType("t3.micro").imageId(IMAGE)
                                .availabilityZone("us-east-1a")
                                .subnetId(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT))));
    }

    private static String dryRun(Ec2Client caller, String template, TagSpecification... tags) {
        return assertThrows(Ec2Exception.class, () -> caller.createFleet(fleet(template, tags).dryRun(true).build()))
                .awsErrorDetails().errorCode();
    }

    private Ec2Client client(SignedIamUsers.User user) {
        return AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, endpoint);
    }

    private static TagSpecification tags(String type, Map<String, String> tags) {
        return TagSpecification.builder().resourceType(type).tags(ec2Tags(tags)).build();
    }

    private static List<Tag> ec2Tags(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> Tag.builder().key(tag.getKey()).value(tag.getValue()).build())
                .toList();
    }
}
