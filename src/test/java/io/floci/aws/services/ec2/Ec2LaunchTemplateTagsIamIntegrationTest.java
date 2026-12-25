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
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateTagSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.RequestLaunchTemplateData;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;

import java.net.URI;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The tags a launch template gives what a launch makes need {@code ec2:CreateTags}, as the EC2 User Guide says: "The
 * {@code ec2:CreateTags} action is also evaluated if tags are provided in a launch template." The launch is checked
 * with them as with its own.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2LaunchTemplateTagsIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "ami-12345678";
    private static final String PREFIX = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":";

    @TestHTTPResource("/")
    URI endpoint;

    private Ec2Client admin;
    private String template;

    /** A launch template whose first version tags nothing. */
    @BeforeEach
    void makeTemplate() {
        admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
        template = admin.createLaunchTemplate(r -> r.launchTemplateName("tags-" + UUID.randomUUID())
                .launchTemplateData(data().build())).launchTemplate().launchTemplateId();
    }

    @AfterEach
    void deleteTemplate() {
        try (Ec2Client closing = admin) {
            closing.deleteLaunchTemplate(r -> r.launchTemplateId(template));
        }
    }

    /** The user guide's statement for tags in a launch template, for each type a template tags. */
    @ParameterizedTest
    @ValueSource(strings = {"instance", "volume", "network-interface"})
    void whatATemplateTagsNeedsTheRightToTagIt(String type) throws Exception {
        version(tagged(type, "blue"));
        String onLaunch = tagging("Allow", type, "\"ec2:CreateAction\":\"RunInstances\"");
        String other = tagging("Allow", "instance".equals(type) ? "volume" : "instance",
                "\"ec2:CreateAction\":\"RunInstances\"");

        assertEquals("UnauthorizedOperation", launch(other, "2"));
        assertEquals("DryRunOperation", launch(other, "1"));
        assertEquals("DryRunOperation", launch(onLaunch, "2"));
        assertEquals("UnauthorizedOperation", launch(tagging("Allow", type, "\"ec2:CreateAction\":\"CreateVolume\""),
                "2"));

        assertEquals("UnauthorizedOperation", fleet(other, "2"));
        assertEquals("DryRunOperation", fleet(other, "1"));
        assertEquals("DryRunOperation", fleet(onLaunch, "2"));
    }

    @Test
    void theTagsOfATemplateAreTheRequestsTagsOfTheCheck() throws Exception {
        version(tagged("instance", "blue"));
        String blue = tagging("Allow", "instance", "\"aws:RequestTag/team\":\"blue\"");
        String red = tagging("Allow", "instance", "\"aws:RequestTag/team\":\"red\"");
        String notBlue = tagging("Allow", "instance", "") + "," + tagging("Deny", "instance",
                "\"aws:RequestTag/team\":\"blue\"");

        assertEquals("DryRunOperation", launch(blue, "2"));
        assertEquals("UnauthorizedOperation", launch(red, "2"));
        assertEquals("UnauthorizedOperation", launch(notBlue, "2"));
        assertEquals("DryRunOperation", fleet(blue, "2"));
        assertEquals("UnauthorizedOperation", fleet(red, "2"));
        assertEquals("UnauthorizedOperation", fleet(notBlue, "2"));
    }

    /** A launch tags its instance with its own tags over its template's, and is checked with what the two give. */
    @Test
    void aLaunchesOwnTagsAreOverThoseOfItsTemplate() throws Exception {
        version(tagged("instance", "blue"));
        String blue = tagging("Allow", "instance", "\"aws:RequestTag/team\":\"blue\"");
        String red = tagging("Allow", "instance", "\"aws:RequestTag/team\":\"red\"");

        assertEquals("DryRunOperation", launch(red, "2", own("instance", "team", "red")));
        assertEquals("UnauthorizedOperation", launch(blue, "2", own("instance", "team", "red")));
        assertEquals("DryRunOperation", launch(blue, "2", own("instance", "cost", "7")));
        assertEquals("UnauthorizedOperation", launch(red, "2", own("instance", "cost", "7")));
        // The volume's own tag leaves the instance the template's.
        assertEquals("UnauthorizedOperation", launch(red, "2", own("volume", "team", "red")));
    }

    /**
     * The launch itself is checked with them too, as the Auto Scaling User Guide's policy for launches from a template
     * takes it: "The first statement allows users to launch instances in the specified Region only if a tag with
     * {@code owner=dev} is used in the request."
     */
    @ParameterizedTest
    @ValueSource(strings = {"instance", "volume", "network-interface"})
    void aLaunchHasTheTagsOfItsTemplate(String type) throws Exception {
        version(tagged(type, "blue"));
        version(tagged(type, "red"));
        String launches = tagsWanted(type);

        assertEquals("UnauthorizedOperation", launchAs(launches, "1"));
        assertEquals("DryRunOperation", launchAs(launches, "2"));
        assertEquals("UnauthorizedOperation", launchAs(launches, "3"));
        assertEquals("UnauthorizedOperation", launchAs(launches, "2", own(type, "team", "red")));
        assertEquals("DryRunOperation", launchAs(launches, "3", own(type, "team", "blue")));
    }

    /** What the template tags is checked for the right to tag it with the tags the fleet gives it. */
    @Test
    void aFleetsOwnTagsAreOverThoseOfItsTemplate() throws Exception {
        version(tagged("instance", "blue"));
        String counted = tagging("Allow", "instance", "\"aws:RequestTag/cost\":\"7\"");

        assertEquals("UnauthorizedOperation", fleet(counted, "2"));
        assertEquals("DryRunOperation", fleet(counted, "2", with("instance", "cost", "7")));
        assertEquals("UnauthorizedOperation", fleet(counted, "2", with("instance", "cost", "8")));
    }

    /** The template's tags of a network interface go to one the launch makes, not to one it is placed on. */
    @Test
    void anExistingInterfaceIsNotTagged() throws Exception {
        version(tagged("network-interface", "blue"));
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String held = admin.createNetworkInterface(r -> r.subnetId(subnet)).networkInterface().networkInterfaceId();
        try {
            assertEquals("DryRunOperation", launch("", "2", request -> request.networkInterfaces(placed -> placed
                    .deviceIndex(0).networkInterfaceId(held))));
            assertEquals("UnauthorizedOperation", launch("", "2"));
        } finally {
            admin.deleteNetworkInterface(r -> r.networkInterfaceId(held));
        }
    }

    /**
     * The error code a dry run of a launch from version {@code version} of the template gets of a user who may launch
     * anything, and tag what {@code statements} say.
     */
    @SafeVarargs
    private String launch(String statements, String version, Consumer<RunInstancesRequest.Builder>... further)
            throws Exception {
        return launchAs(andLaunches(statements), version, further);
    }

    /** The same of a user who may do what {@code statements} say alone. */
    @SafeVarargs
    private String launchAs(String statements, String version, Consumer<RunInstancesRequest.Builder>... further)
            throws Exception {
        return refusal(statements, caller -> caller.runInstances(r -> {
            r.minCount(1).maxCount(1).dryRun(true)
                    .launchTemplate(from -> from.launchTemplateId(template).version(version));
            for (Consumer<RunInstancesRequest.Builder> more : further) {
                more.accept(r);
            }
        }));
    }

    /** As {@link #launch}, of an instant fleet with {@code tags}. */
    private String fleet(String statements, String version, TagSpecification... tags) throws Exception {
        return fleetAs(andLaunches(statements), version, tags);
    }

    /** As {@link #launchAs}, of an instant fleet with {@code tags}. */
    private String fleetAs(String statements, String version, TagSpecification... tags) throws Exception {
        return refusal(statements, caller -> caller.createFleet(r -> r.type("instant").dryRun(true)
                .tagSpecifications(tags)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(1).defaultTargetCapacityType("on-demand"))
                .launchTemplateConfigs(config -> config.launchTemplateSpecification(from -> from
                        .launchTemplateId(template).version(version)))));
    }

    private static String andLaunches(String statements) {
        return "{\"Effect\":\"Allow\",\"Action\":[\"ec2:RunInstances\",\"ec2:CreateFleet\"],\"Resource\":\"*\"}"
                + (statements.isEmpty() ? "" : "," + statements);
    }

    /** A user may launch what is tagged team=blue where it is of {@code type}, and anything else. */
    private static String tagsWanted(String type) {
        String every = "\"" + PREFIX + type + "/*\"";
        return "{\"Effect\":\"Allow\",\"Action\":[\"ec2:CreateFleet\",\"ec2:CreateTags\"],\"Resource\":\"*\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"NotResource\":" + every + "},"
                + "{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":" + every
                + ",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}";
    }

    /** The error code {@code call} gets of a user who may do what {@code statements} say. */
    private String refusal(String statements, Consumer<Ec2Client> call) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "tags-", "launch",
                        "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            return assertThrows(Ec2Exception.class, () -> call.accept(caller)).awsErrorDetails().errorCode();
        }
    }

    private void version(LaunchTemplateTagSpecificationRequest tags) {
        admin.createLaunchTemplateVersion(r -> r.launchTemplateId(template)
                .launchTemplateData(data().tagSpecifications(tags).build()));
    }

    private static RequestLaunchTemplateData.Builder data() {
        return RequestLaunchTemplateData.builder().imageId(IMAGE).instanceType("t3.micro");
    }

    private static LaunchTemplateTagSpecificationRequest tagged(String type, String team) {
        return LaunchTemplateTagSpecificationRequest.builder().resourceType(type).tags(tag("team", team)).build();
    }

    private static Consumer<RunInstancesRequest.Builder> own(String type, String key, String value) {
        return request -> request.tagSpecifications(with(type, key, value));
    }

    private static TagSpecification with(String type, String key, String value) {
        return TagSpecification.builder().resourceType(type).tags(tag(key, value)).build();
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    /** A statement on {@code ec2:CreateTags} on every resource of {@code type}, where {@code condition} is met. */
    private static String tagging(String effect, String type, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"ec2:CreateTags\",\"Resource\":\"" + PREFIX + type
                + "/*\"" + (condition.isEmpty() ? "" : ",\"Condition\":{\"StringEquals\":{" + condition + "}}") + "}";
    }
}
