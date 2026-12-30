package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceStatus;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2LaunchAuthorizationIamIntegrationTest extends Ec2IamFixture {

    private static final String CATALOG_IMAGE = "ami-0abcdef1234567890";
    private static final String IMAGE_ARN = "arn:aws:ec2:us-east-1::image/" + CATALOG_IMAGE;
    private static final String RUN = "ec2:RunInstances";

    private final String prefix = "arn:aws:ec2:us-east-1:" + account.id() + ":";

    @TestHTTPResource
    URI endpoint;

    @InjectSpy
    Ec2Service service;

    @Test
    void scopedResourcesAndTemplateConditionAuthorizeTheSelectedLaunch() {
        Fixture fixture = fixture("fixture");
        Ec2Client actor = user(launchGrant(fixture), pass(fixture));
        assertDoesNotThrow(() -> launch(actor, version(fixture, "1")));
        assertDoesNotThrow(() -> launch(actor, request -> request.launchTemplate(
                template -> template.launchTemplateName(fixture.name()).version("1"))));
        refused(() -> launch(actor, request -> request.imageId(CATALOG_IMAGE).instanceType("t3.micro")
                .subnetId(fixture.subnet()).securityGroupIds(fixture.group())));
    }

    @Test
    void templateGrantCannotAuthorizeAnotherTemplateOrOverriddenResources() {
        Fixture fixture = fixture("fixture");
        Fixture other = fixture("other");
        Ec2Client actor = user(launchGrant(fixture), pass(fixture), pass(other));
        refused(() -> launch(actor, version(other, "1")));
        refused(() -> launch(actor, version(fixture, "1").andThen(request -> request
                .imageId("ami-0fedcba9876543210"))));
        refused(() -> launch(actor, version(fixture, "1").andThen(request -> request.networkInterfaces(network ->
                network.deviceIndex(0).subnetId(other.subnet()).groups(other.group())))));
        assertDoesNotThrow(() -> launch(actor, version(fixture, "1").andThen(request -> request.networkInterfaces(
                network -> network.deviceIndex(0).subnetId(fixture.subnet()).groups(fixture.group())))));
    }

    @Test
    void everyInterfaceOfALaunchIsAskedFor() {
        Fixture fixture = fixture("fixture");
        Fixture other = fixture("other");
        String existing = networkInterface(fixture);
        String grant = allow(RUN, each(IMAGE_ARN, prefix + "instance/*", prefix + "volume/*",
                prefix + "launch-template/*", prefix + "subnet/" + fixture.subnet(),
                prefix + "security-group/" + fixture.group()));
        String made = allow(RUN, prefix + "network-interface/*", "ArnEquals", "ec2:Subnet",
                prefix + "subnet/" + fixture.subnet());
        List<Consumer<InstanceNetworkInterfaceSpecification.Builder>> refused = List.of(
                second -> second.deviceIndex(1).subnetId(other.subnet()).groups(fixture.group()),
                second -> second.deviceIndex(1).subnetId(fixture.subnet()).groups(other.group()),
                // Without a group it has the default one of its VPC.
                second -> second.deviceIndex(1).subnetId(fixture.subnet()));
        Consumer<InstanceNetworkInterfaceSpecification.Builder> allowed =
                second -> second.deviceIndex(1).subnetId(fixture.subnet()).groups(fixture.group());
        Consumer<InstanceNetworkInterfaceSpecification.Builder> taking =
                second -> second.deviceIndex(1).networkInterfaceId(existing);
        AccessKey user = account.user(policy(grant, made, pass(fixture)));
        Ec2Client actor = account.client(Ec2Client.builder(), user);
        for (Consumer<InstanceNetworkInterfaceSpecification.Builder> each : refused) {
            refused(() -> launch(actor, beside(fixture, each)));
            refused(() -> launch(actor, templateWith(fixture, each)));
        }
        assertEquals(2, interfaces(launch(actor, beside(fixture, allowed))));
        assertEquals(2, interfaces(launch(actor, templateWith(fixture, allowed))));

        account.setPolicy(user, policy(grant, made, pass(fixture),
                deny(RUN, prefix + "network-interface/" + existing)));
        refused(() -> launch(actor, beside(fixture, taking)));
        refused(() -> launch(actor, templateWith(fixture, taking)));
        account.setPolicy(user, policy(grant, made, pass(fixture),
                allow(RUN, prefix + "network-interface/" + existing)));
        assertEquals(2, interfaces(launch(actor, beside(fixture, taking))));
    }

    /** The launch takes the interfaces its authorization reads: from number 1 to the first one missing. */
    @Test
    void anInterfaceThatIsNotAskedForIsNotLaunched() throws Exception {
        Fixture fixture = fixture("fixture");
        Fixture other = fixture("other");
        String existing = networkInterface(other);
        Map<String, String> primary = Map.of("NetworkInterface.1.DeviceIndex", "0", "NetworkInterface.1.SubnetId",
                fixture.subnet(), "NetworkInterface.1.SecurityGroupId.1", fixture.group());
        Map<String, String> placed = Map.of("SubnetId", fixture.subnet(), "SecurityGroupId.1", fixture.group());
        AwsRequestSigner user = account.userSigner("ec2", policy(allow(RUN, each(IMAGE_ARN, prefix + "instance/*",
                prefix + "volume/*", prefix + "network-interface/*", prefix + "subnet/" + fixture.subnet(),
                prefix + "security-group/" + fixture.group()))));
        for (Map<String, String> asked : List.of(
                Map.of("SubnetId", other.subnet(), "SecurityGroupId.1", fixture.group()),
                Map.of("SubnetId", fixture.subnet(), "SecurityGroupId.1", other.group()),
                Map.of("NetworkInterfaceId", existing))) {
            assertEquals(1, launched(fixture, user, primary, "NetworkInterface.3", "1", asked));
            assertEquals(1, launched(fixture, user, primary, "NetworkInterface.member.2", "1", asked));
            for (String unread : List.of("NetworkInterface.2", "NetworkInterface.member.1")) {
                launched(fixture, user, placed, unread, "0", asked);
            }
        }
        assertEquals(NetworkInterfaceStatus.AVAILABLE, admin.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(existing)).networkInterfaces().getFirst().status());
    }

    /**
     * Sends a launch with {@code sent} and the interface {@code asked} under {@code prefix}, checks that nothing of
     * it is outside the fixture's subnet and group, and returns the number of interfaces launched.
     */
    private int launched(Fixture fixture, AwsRequestSigner user, Map<String, String> sent, String prefix,
                         String device, Map<String, String> asked) throws Exception {
        Map<String, String> form = new HashMap<>(sent);
        form.putAll(Map.of("ImageId", CATALOG_IMAGE, "InstanceType", "t3.micro", "MinCount", "1", "MaxCount", "1",
                prefix + ".DeviceIndex", device));
        asked.forEach((member, value) -> form.put(prefix + "." + member, value));
        List<String> instances = SignedRestRequests.query(endpoint, user, "RunInstances", "2016-11-15", form).xmlPath()
                .getList("RunInstancesResponse.instancesSet.item.instanceId");
        if (instances.isEmpty()) {
            return 0;
        }
        List<InstanceNetworkInterface> interfaces = described(instances.getFirst()).networkInterfaces();
        for (InstanceNetworkInterface each : interfaces) {
            assertEquals(fixture.subnet(), each.subnetId(), prefix);
            assertEquals(List.of(fixture.group()), each.groups().stream().map(GroupIdentifier::groupId).toList(),
                    prefix);
        }
        return interfaces.size();
    }

    private String networkInterface(Fixture fixture) {
        return admin.createNetworkInterface(request -> request.subnetId(fixture.subnet()).groups(fixture.group()))
                .networkInterface().networkInterfaceId();
    }

    /** A launch with the fixture's primary interface and {@code second} beside it, the primary one listed last. */
    private static Consumer<RunInstancesRequest.Builder> beside(
            Fixture fixture, Consumer<InstanceNetworkInterfaceSpecification.Builder> second) {
        return request -> request.imageId(CATALOG_IMAGE).instanceType("t3.micro").networkInterfaces(second,
                primary -> primary.deviceIndex(0).subnetId(fixture.subnet()).groups(fixture.group()));
    }

    /** A launch from a launch template with the fixture's primary interface and {@code second} beside it. */
    private Consumer<RunInstancesRequest.Builder> templateWith(
            Fixture fixture, Consumer<InstanceNetworkInterfaceSpecification.Builder> second) {
        InstanceNetworkInterfaceSpecification.Builder sent = InstanceNetworkInterfaceSpecification.builder();
        second.accept(sent);
        InstanceNetworkInterfaceSpecification asked = sent.build();
        String template = admin.createLaunchTemplate(request -> request.launchTemplateName("launch-"
                + UUID.randomUUID()).launchTemplateData(data -> data.imageId(CATALOG_IMAGE)
                        .instanceType("t3.micro").networkInterfaces(
                                value -> value.deviceIndex(0).subnetId(fixture.subnet()).groups(fixture.group()),
                                value -> value.deviceIndex(asked.deviceIndex()).subnetId(asked.subnetId())
                                        .networkInterfaceId(asked.networkInterfaceId())
                                        .groups(asked.hasGroups() ? asked.groups() : null)))).launchTemplate()
                .launchTemplateId();
        return version(template, "1");
    }

    private int interfaces(String instance) {
        return described(instance).networkInterfaces().size();
    }

    @Test
    void explicitProfileOverrideRequiresOnlyTheProfileActuallyUsed() {
        Fixture fixture = fixture("fixture");
        Fixture other = fixture("other");
        AccessKey user = account.user(policy(launchGrant(fixture), pass(fixture)));
        Ec2Client actor = account.client(Ec2Client.builder(), user);
        refused(() -> launch(actor, version(fixture, "1").andThen(request -> request
                .iamInstanceProfile(profile -> profile.arn(other.profileArn())))));
        account.setPolicy(user, policy(launchGrant(fixture), pass(other)));
        String instance = assertDoesNotThrow(() -> launch(actor, version(fixture, "1").andThen(request -> request
                .iamInstanceProfile(profile -> profile.name(other.name())))));
        assertEquals(other.profileArn(), described(instance).iamInstanceProfile().arn());
        refused(() -> launch(actor, version(fixture, "1")));
    }

    @Test
    void selectedTemplateVersionDeterminesWhichRoleIsPassed() {
        Fixture fixture = fixture("fixture");
        Fixture other = fixture("other");
        secondVersion(fixture, other);
        admin.modifyLaunchTemplate(request -> request.launchTemplateId(fixture.template()).defaultVersion("2"));
        Ec2Client actor = user(launchGrant(fixture), pass(fixture));
        for (String version : List.of("2", "$Default", "$Latest")) {
            refused(() -> launch(actor, version(fixture, version)));
        }
        refused(() -> launch(actor, request -> request.launchTemplate(
                template -> template.launchTemplateName(fixture.name()))));
        assertDoesNotThrow(() -> launch(actor, version(fixture, "1")));
    }

    @Test
    void concurrentDefaultChangeCannotReplaceTheTemplateThatPassedAuthorization() {
        Fixture fixture = fixture("fixture");
        Fixture other = fixture("other");
        secondVersion(fixture, other);
        doAnswer(invocation -> {
            LaunchTemplate selected = (LaunchTemplate) invocation.callRealMethod();
            admin.modifyLaunchTemplate(request -> request.launchTemplateId(fixture.template()).defaultVersion("2"));
            return selected;
        }).when(service).launchTemplateForAuthorization("us-east-1", fixture.template(), null, "$Default");
        try {
            String instance = launch(user(launchGrant(fixture), pass(fixture)), version(fixture, "$Default"));
            assertEquals(fixture.profileArn(), described(instance).iamInstanceProfile().arn());
        } finally {
            reset(service);
        }
    }

    @Test
    void repeatedAuthorizedClientTokenReturnsTheOriginalInstance() {
        Fixture fixture = fixture("fixture");
        Ec2Client actor = user(launchGrant(fixture), pass(fixture));
        Consumer<RunInstancesRequest.Builder> request = version(fixture, "1").andThen(value -> value
                .clientToken("token"));
        String first = launch(actor, request);
        assertEquals(first, launch(actor, request));
    }

    @Test
    void templateLaunchRequiresTagPermissionForItsRequestedInstanceTags() {
        Fixture fixture = fixture("fixture");
        AccessKey user = account.user(policy(launchGrant(fixture), pass(fixture)));
        Ec2Client actor = account.client(Ec2Client.builder(), user);
        Consumer<RunInstancesRequest.Builder> selector = version(fixture, "1").andThen(request -> request
                .tagSpecifications(spec -> spec.resourceType("instance")
                        .tags(tag -> tag.key("workflow").value(fixture.name()))));
        refused(() -> launch(actor, selector));
        account.setPolicy(user, policy(launchGrant(fixture), pass(fixture), allow("ec2:CreateTags",
                prefix + "instance/*", "StringEquals", "ec2:CreateAction", "RunInstances")));
        String instance = assertDoesNotThrow(() -> launch(actor, selector));
        assertEquals(fixture.name(), described(instance).tags().stream()
                .filter(tag -> "workflow".equals(tag.key())).findFirst().orElseThrow().value());
    }

    @Test
    void inheritedInstanceProfileRequiresPassRole() {
        Fixture fixture = fixture("fixture");
        AccessKey user = account.user(policy(allow(RUN)));
        Ec2Client actor = account.client(Ec2Client.builder(), user);
        refused(() -> launch(actor, version(fixture, "1")));
        account.setPolicy(user, policy(allow(RUN), pass(fixture)));
        String instance = assertDoesNotThrow(() -> launch(actor, request -> request.launchTemplate(
                template -> template.launchTemplateName(fixture.name()).version("1"))));
        assertEquals(fixture.profileArn(), described(instance).iamInstanceProfile().arn());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:ResourceTag/workflow", "ec2:ResourceTag/workflow"})
    void scopedTerminationRejectsAMixedOwnershipBatchBeforeChangingInstances(String key) {
        Fixture fixture = fixture("fixture");
        String owned = launch(admin, version(fixture, "1"));
        String other = launch(admin, version(fixture, "1"));
        admin.createTags(request -> request.resources(owned).tags(tag -> tag.key("workflow").value("test")));
        Ec2Client actor = user(allow("ec2:TerminateInstances", prefix + "instance/*", "StringEquals", key, "test"));
        refused(() -> actor.terminateInstances(request -> request.instanceIds(owned, other)));
        assertEquals("running", state(owned));
        assertEquals("running", state(other));
        assertDoesNotThrow(() -> actor.terminateInstances(request -> request.instanceIds(owned)));
        assertEquals("terminated", state(owned));
        refused(() -> actor.terminateInstances(request -> request.instanceIds(other)));
        assertEquals("running", state(other));
    }

    @Test
    void terminationPairsEachResourceWithItsOwnTagGrant() {
        Fixture fixture = fixture("fixture");
        String first = launch(admin, version(fixture, "1"));
        String second = launch(admin, version(fixture, "1"));
        admin.createTags(request -> request.resources(first).tags(tag -> tag.key("owner").value("first")));
        admin.createTags(request -> request.resources(second).tags(tag -> tag.key("owner").value("second")));
        Ec2Client actor = user(
                allow("ec2:TerminateInstances", prefix + "instance/" + first, "StringEquals",
                        "aws:ResourceTag/owner", "first"),
                allow("ec2:TerminateInstances", prefix + "instance/" + second, "StringEquals",
                        "aws:ResourceTag/owner", "second"));
        assertDoesNotThrow(() -> actor.terminateInstances(request -> request.instanceIds(first, second)));
        assertEquals("terminated", state(first));
        assertEquals("terminated", state(second));
    }

    private String launchGrant(Fixture fixture) {
        String template = prefix + "launch-template/" + fixture.template();
        return allow(RUN, each(IMAGE_ARN, prefix + "instance/*", prefix + "volume/*", prefix + "network-interface/*",
                prefix + "subnet/" + fixture.subnet(), prefix + "security-group/" + fixture.group(), template),
                "ArnEquals", "ec2:LaunchTemplate", template);
    }

    private String pass(Fixture fixture) {
        return allow("iam:PassRole", "arn:aws:iam::" + account.id() + ":role/" + fixture.name(), "StringEquals",
                "iam:PassedToService", "ec2.amazonaws.com");
    }

    private Instance described(String instance) {
        return admin.describeInstances(request -> request.instanceIds(instance)).reservations().getFirst().instances()
                .getFirst();
    }

    private String state(String instance) {
        return described(instance).state().nameAsString();
    }

    private static Consumer<RunInstancesRequest.Builder> version(Fixture fixture, String version) {
        return version(fixture.template(), version);
    }

    private static Consumer<RunInstancesRequest.Builder> version(String template, String version) {
        return request -> request.launchTemplate(launch -> launch.launchTemplateId(template).version(version));
    }

    /** Gives the template of {@code fixture} a second version, with the instance profile of {@code other}. */
    private void secondVersion(Fixture fixture, Fixture other) {
        admin.createLaunchTemplateVersion(request -> request.launchTemplateId(fixture.template()).sourceVersion("1")
                .launchTemplateData(data -> data.iamInstanceProfile(profile -> profile.arn(other.profileArn()))));
    }

    private static String launch(Ec2Client actor, Consumer<RunInstancesRequest.Builder> selector) {
        return actor.runInstances(selector.andThen(request -> request.minCount(1).maxCount(1))).instances().getFirst()
                .instanceId();
    }

    private Fixture fixture(String name) {
        String vpc = admin.createVpc(request -> request.cidrBlock("10.88.0.0/16")).vpc().vpcId();
        String subnet = admin.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.88.1.0/24")
                .availabilityZone("us-east-1a")).subnet().subnetId();
        String group = securityGroup(name, vpc);
        String profile = profile(name);
        String template = admin.createLaunchTemplate(request -> request.launchTemplateName(name)
                .launchTemplateData(data -> data.imageId(CATALOG_IMAGE).instanceType("t3.micro")
                        .iamInstanceProfile(value -> value.name(name))
                        .networkInterfaces(value -> value.deviceIndex(0).subnetId(subnet).groups(group)
                                .deleteOnTermination(true)))).launchTemplate().launchTemplateId();
        return new Fixture(name, template, subnet, group, profile);
    }

    private record Fixture(String name, String template, String subnet, String group, String profileArn) {
    }
}
