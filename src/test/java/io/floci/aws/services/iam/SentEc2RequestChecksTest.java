package io.floci.aws.services.iam;

import io.floci.aws.core.common.SentRequest;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An EC2 request a service sends for a role or a stack is checked on what the same request made directly is: what its
 * launch template gives it too, each resource it makes with the keys that resource will hold.
 */
@QuarkusTest
class SentEc2RequestChecksTest {

    private static final String ACCOUNT = "555566668138";
    private static final String ARNS = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},
            "Action":"sts:AssumeRole"}]}""";

    @Inject
    RoleResourceAccessAuthorizer authorizer;

    @TestHTTPResource("/")
    URI endpoint;

    private Ec2Client ec2;
    private String group;
    private String template;

    @BeforeEach
    void makeTemplate() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        String name = "sent-" + UUID.randomUUID();
        group = ec2.createSecurityGroup(r -> r.groupName(name).description("sent")).groupId();
        template = ec2.createLaunchTemplate(r -> r.launchTemplateName(name).launchTemplateData(data -> data
                .imageId("ami-12345678").instanceType("t3.small").securityGroupIds(group))).launchTemplate()
                .launchTemplateId();
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void aLaunchIsCheckedOnWhatItsTemplateGivesIt() {
        Map<String, Map<String, List<String>>> checks = checks("ec2:RunInstances", Map.of("MinCount", "1",
                "MaxCount", "1", "InstanceType", "t3.large", "LaunchTemplate.LaunchTemplateId", template));

        Map<String, List<String>> instance = checks.get("ec2:RunInstances " + ARNS + "instance/*");
        assertEquals(List.of("t3.large"), instance.get("ec2:InstanceType"));
        assertEquals(List.of(ARNS + "launch-template/" + template), instance.get("ec2:LaunchTemplate"));
        assertEquals(List.of("true"), checks.get("ec2:RunInstances " + ARNS + "security-group/" + group)
                .get("ec2:IsLaunchTemplateResource"));
        assertTrue(checks.containsKey("ec2:RunInstances " + ARNS + "network-interface/*"), checks.toString());
    }

    /** An instance's tags are the instance's and a volume's the volume's; the network interface it makes has none. */
    @Test
    void aLaunchIsCheckedOnEachResourceWithItsOwnTags() {
        Map<String, String> instance = Map.of("MinCount", "1", "MaxCount", "1", "ImageId", "ami-12345678",
                "TagSpecification.1.ResourceType", "instance", "TagSpecification.1.Tag.1.Key", "team",
                "TagSpecification.1.Tag.1.Value", "red");
        Map<String, String> both = with(with(with(instance, "TagSpecification.2.ResourceType", "volume"),
                "TagSpecification.2.Tag.1.Key", "team"), "TagSpecification.2.Tag.1.Value", "blue");

        assertEquals(List.of("[red]", "[blue]", "null"), launchTags(both));
        assertEquals(List.of("[red]", "null", "null"), launchTags(instance));
    }

    @Test
    void aFleetsLaunchIsCheckedAsALaunchToo() {
        String config = "LaunchTemplateConfigs.1.";
        Map<String, String> fleet = Map.of("Type", "instant", "TargetCapacitySpecification.TotalTargetCapacity", "1",
                config + "LaunchTemplateSpecification.LaunchTemplateId", template,
                config + "LaunchTemplateSpecification.Version", "1", config + "Overrides.1.InstanceType", "t3.large");
        Map<String, Map<String, List<String>>> checks = checks("ec2:CreateFleet", fleet);

        assertEquals(List.of("t3.large"), checks.get("ec2:CreateFleet " + ARNS + "instance/*")
                .get("ec2:InstanceType"));
        String taken = "ec2:RunInstances " + ARNS + "security-group/" + group;
        assertEquals(List.of(ARNS + "launch-template/" + template), checks.get(taken).get("ec2:LaunchTemplate"));
        assertEquals(Optional.of(taken), refusal("ec2:CreateFleet", fleet, (check, context) ->
                Optional.of(check.action() + " " + check.resource()).filter(taken::equals)));
    }

    /** The tags of a launch template need the right to tag what the launch makes, a fleet's launch as a direct one. */
    @Test
    void theTagsOfALaunchTemplateNeedTheRightToTag() {
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(data -> data
                .imageId("ami-12345678").instanceType("t3.small").tagSpecifications(tags -> tags
                        .resourceType("volume").tags(tag -> tag.key("team").value("red")))));
        Map<String, String> launch = Map.of("LaunchTemplate.LaunchTemplateId", template,
                "LaunchTemplate.Version", "2", "MinCount", "1", "MaxCount", "1");
        String config = "LaunchTemplateConfigs.1.LaunchTemplateSpecification.";
        Map<String, String> fleet = Map.of("Type", "instant", "TargetCapacitySpecification.TotalTargetCapacity", "1",
                config + "LaunchTemplateId", template, config + "Version", "2");
        String tagging = "ec2:CreateTags " + ARNS + "volume/*";

        for (Map<String, Map<String, List<String>>> checks : List.of(checks("ec2:RunInstances", launch),
                checks("ec2:CreateFleet", fleet))) {
            assertEquals(List.of("red"), checks.get(tagging).get("aws:RequestTag/team"));
            assertEquals(List.of("RunInstances"), checks.get(tagging).get("ec2:CreateAction"));
        }
        assertEquals(Optional.of(tagging), refusal("ec2:CreateFleet", fleet, (check, context) ->
                Optional.of(check.action() + " " + check.resource()).filter(tagging::equals)));
        assertFalse(checks("ec2:RunInstances", with(launch, "LaunchTemplate.Version", "1")).containsKey(tagging));
        assertFalse(checks("ec2:CreateFleet", with(fleet, config + "Version", "1")).containsKey(tagging));
        // The launch itself has them too, and its own over them.
        assertEquals(List.of("null", "[red]", "null"), launchTags(launch));
        assertEquals(List.of("null", "[blue]", "null"), launchTags(with(with(with(launch,
                "TagSpecification.1.ResourceType", "volume"), "TagSpecification.1.Tag.1.Key", "team"),
                "TagSpecification.1.Tag.1.Value", "blue")));
    }

    /** The volumes and the network interface of a fleet's launch have the tags of its request and of its template. */
    @Test
    void aFleetsLaunchIsCheckedWithTheTagsItGivesWhatItMakes() {
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(data -> data
                .imageId("ami-12345678").instanceType("t3.small").tagSpecifications(tags -> tags
                        .resourceType("network-interface").tags(tag -> tag.key("team").value("red")))));
        String config = "LaunchTemplateConfigs.1.LaunchTemplateSpecification.";
        Map<String, String> fleet = Map.of("Type", "instant", "TargetCapacitySpecification.TotalTargetCapacity", "1",
                config + "LaunchTemplateId", template, config + "Version", "2",
                "TagSpecification.1.ResourceType", "volume", "TagSpecification.1.Tag.1.Key", "team",
                "TagSpecification.1.Tag.1.Value", "blue");

        assertEquals(List.of("[blue]", "[red]"),
                launchTags("ec2:CreateFleet", fleet, "volume/*", "network-interface/*"));
        assertEquals(List.of("[blue]", "null"), launchTags("ec2:CreateFleet", with(fleet, config + "Version", "1"),
                "volume/*", "network-interface/*"));
        assertEquals(List.of("null", "[red]"), launchTags("ec2:CreateFleet",
                with(fleet, "TagSpecification.1.ResourceType", "fleet"), "volume/*", "network-interface/*"));
    }

    /** The tags the sender puts on what the launch makes are the launch's, and need no right to tag. */
    @Test
    void whatTheSenderTagsItselfNeedsNoRightToTag() {
        Map<String, String> launch = Map.of("MinCount", "1", "MaxCount", "1", "ImageId", "ami-12345678",
                "TagSpecification.1.ResourceType", "instance", "TagSpecification.1.Tag.1.Key", "team",
                "TagSpecification.1.Tag.1.Value", "red", "TagSpecification.1.Tag.2.Key", "cost",
                "TagSpecification.1.Tag.2.Value", "7");
        Map<String, Map<String, List<String>>> checks = new LinkedHashMap<>();
        authorizer.requestRefusalAs("ec2:RunInstances", new SentRequest(null, launch).adding(Map.of(
                "TagSpecification.1.ResourceType", "instance", "TagSpecification.1.Tag.1.Key", "team",
                "TagSpecification.1.Tag.1.Value", "blue")), "aws", "us-east-1", ACCOUNT, (check, context) -> {
                    checks.put(check.action() + " " + check.resource(), context);
                    return Optional.empty();
                }, held -> Optional.empty());

        Map<String, List<String>> instance = checks.get("ec2:RunInstances " + ARNS + "instance/*");
        assertEquals(List.of("blue"), instance.get("aws:RequestTag/team"));
        assertEquals(List.of("7"), instance.get("aws:RequestTag/cost"));
        assertEquals(List.of("red"), checks.get("ec2:CreateTags " + ARNS + "instance/*").get("aws:RequestTag/team"));
        assertFalse(checks.get("ec2:RunInstances " + ARNS + "volume/*").containsKey("aws:RequestTag/team"));
    }

    @Test
    void theRoleOfALaunchTemplatesInstanceProfileIsPassed() {
        String role = "sent-" + UUID.randomUUID();
        String own = "own-" + role;
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            for (String name : List.of(role, own)) {
                iam.createRole(r -> r.roleName(name).assumeRolePolicyDocument(TRUST));
                iam.createInstanceProfile(r -> r.instanceProfileName(name));
                iam.addRoleToInstanceProfile(r -> r.instanceProfileName(name).roleName(name));
            }
        }
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(data -> data
                .imageId("ami-12345678").instanceType("t3.small").iamInstanceProfile(p -> p.name(role))));
        Map<String, String> launch = Map.of("LaunchTemplate.LaunchTemplateId", template,
                "LaunchTemplate.Version", "$Latest", "MinCount", "1", "MaxCount", "1");
        String config = "LaunchTemplateConfigs.2.LaunchTemplateSpecification.";
        Map<String, String> fleet = Map.of("Type", "maintain", "TargetCapacitySpecification.TotalTargetCapacity", "1",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1",
                config + "LaunchTemplateId", template, config + "Version", "2");

        assertEquals(List.of(role), passed("ec2:RunInstances", launch));
        assertEquals(List.of(role), passed("ec2:CreateFleet", fleet));
        assertEquals(List.of(), passed("ec2:RunInstances", with(launch, "LaunchTemplate.Version", "1")));
        assertEquals(List.of(own), passed("ec2:RunInstances", with(launch, "IamInstanceProfile.Name", own)));
        assertEquals(List.of(), passed("ec2:CreateFleet", with(fleet, "Type", "instant")));
    }

    /** The tag team that a launch's instance, volume and network interface have in every check of it on them. */
    private List<String> launchTags(Map<String, String> launch) {
        return launchTags("ec2:RunInstances", launch, "instance/*", "volume/*", "network-interface/*");
    }

    /** The tag team that every check of a launch {@code request} makes on each of {@code resources} has. */
    private List<String> launchTags(String operation, Map<String, String> request, String... resources) {
        Map<String, Set<String>> tags = new LinkedHashMap<>();
        refusal(operation, request, (check, context) -> {
            if ("ec2:RunInstances".equals(check.action())) {
                tags.computeIfAbsent(check.resource(), resource -> new TreeSet<>())
                        .add(String.valueOf(context.get("aws:RequestTag/team")));
            }
            return Optional.empty();
        });
        return Stream.of(resources).map(resource -> String.join(" ", tags.get(ARNS + resource))).toList();
    }

    private static Map<String, String> with(Map<String, String> request, String name, String value) {
        Map<String, String> changed = new LinkedHashMap<>(request);
        changed.put(name, value);
        return changed;
    }

    /** The names of the roles the request passes to EC2. */
    private List<String> passed(String operation, Map<String, String> form) {
        return checks(operation, form).entrySet().stream().filter(check -> check.getKey().startsWith("iam:PassRole ")
                        && check.getValue().get("iam:PassedToService").equals(List.of("ec2.amazonaws.com")))
                .map(check -> check.getKey().substring(check.getKey().lastIndexOf('/') + 1)).toList();
    }

    /** The condition keys of each check, by its action and resource. */
    private Map<String, Map<String, List<String>>> checks(String operation, Map<String, String> form) {
        Map<String, Map<String, List<String>>> checks = new LinkedHashMap<>();
        assertEquals(Optional.empty(), refusal(operation, form, (check, context) -> {
            checks.put(check.action() + " " + check.resource(), context);
            return Optional.empty();
        }));
        return checks;
    }

    private Optional<String> refusal(String operation, Map<String, String> form,
                                     RoleResourceAccessAuthorizer.CheckDecision decision) {
        return authorizer.requestRefusalAs(operation, new SentRequest(null, form), "aws", "us-east-1", ACCOUNT,
                decision, held -> Optional.empty());
    }
}
