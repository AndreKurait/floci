package io.floci.aws.services.ec2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceStatus;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;
import software.amazon.awssdk.services.iam.IamClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2LaunchAuthorizationIamIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String PREFIX = "arn:aws:ec2:us-east-1:000000000000:";
    private static final String IMAGE = "ami-0abcdef1234567890";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @InjectSpy
    Ec2Service service;

    @Test
    void scopedResourcesAndTemplateConditionAuthorizeTheSelectedLaunch() throws Exception {
        Fixture fixture = fixture();
        try (SignedIamUsers.User user = user(List.of(launchGrant(fixture), pass(fixture)));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertDoesNotThrow(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))));
            assertDoesNotThrow(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateName(fixture.name()).version("1"))));
            denied(() -> launch(fixture, actor, request -> request.imageId(IMAGE).instanceType("t3.micro")
                    .subnetId(fixture.subnet()).securityGroupIds(fixture.group())));
        }
    }

    @Test
    void templateGrantCannotAuthorizeAnotherTemplateOrOverriddenResources() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        try (SignedIamUsers.User user = user(List.of(launchGrant(fixture), pass(fixture), pass(other)));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(other.template()).version("1"))));
            denied(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1")).imageId("ami-0fedcba9876543210")));
            denied(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))
                    .networkInterfaces(network -> network.deviceIndex(0).subnetId(other.subnet()).groups(other.group()))));
            assertDoesNotThrow(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))
                    .networkInterfaces(network -> network.deviceIndex(0).subnetId(fixture.subnet()).groups(fixture.group()))));
        }
    }

    @Test
    void everyInterfaceOfALaunchIsAskedFor() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        Ec2Client admin = fixture.admin();
        String existing = admin.createNetworkInterface(request -> request.subnetId(fixture.subnet())
                .groups(fixture.group())).networkInterface().networkInterfaceId();
        cleanup.register(() -> admin.deleteNetworkInterface(request -> request.networkInterfaceId(existing)));
        Map<String, Object> grant = Map.of("Effect", "Allow", "Action", "ec2:RunInstances", "Resource", List.of(
                "arn:aws:ec2:us-east-1::image/" + IMAGE, PREFIX + "instance/*", PREFIX + "volume/*",
                PREFIX + "launch-template/*", PREFIX + "subnet/" + fixture.subnet(),
                PREFIX + "security-group/" + fixture.group()));
        Map<String, Object> made = Map.of("Effect", "Allow", "Action", "ec2:RunInstances",
                "Resource", PREFIX + "network-interface/*", "Condition", Map.of("ArnEquals", Map.of("ec2:Subnet",
                        PREFIX + "subnet/" + fixture.subnet())));
        List<Consumer<InstanceNetworkInterfaceSpecification.Builder>> refused = List.of(
                second -> second.deviceIndex(1).subnetId(other.subnet()).groups(fixture.group()),
                second -> second.deviceIndex(1).subnetId(fixture.subnet()).groups(other.group()),
                // Without a group it has the default one of its VPC.
                second -> second.deviceIndex(1).subnetId(fixture.subnet()));
        Consumer<InstanceNetworkInterfaceSpecification.Builder> allowed =
                second -> second.deviceIndex(1).subnetId(fixture.subnet()).groups(fixture.group());
        Consumer<InstanceNetworkInterfaceSpecification.Builder> taking =
                second -> second.deviceIndex(1).networkInterfaceId(existing);
        try (SignedIamUsers.User user = user(List.of(grant, made, pass(fixture)));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            for (Consumer<InstanceNetworkInterfaceSpecification.Builder> each : refused) {
                denied(() -> launch(fixture, actor, request -> beside(fixture, request, each)));
                denied(() -> launch(fixture, actor, request -> from(templateWith(fixture, each), request)));
            }
            assertEquals(2, interfaces(fixture, launch(fixture, actor, request -> beside(fixture, request, allowed))));
            assertEquals(2, interfaces(fixture, launch(fixture, actor,
                    request -> from(templateWith(fixture, allowed), request))));

            Map<String, Object> another = Map.of("Effect", "Deny", "Action", "ec2:RunInstances",
                    "Resource", PREFIX + "network-interface/" + existing);
            SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of("UserName", user.name(), "PolicyName", "launch",
                    "PolicyDocument", policy(List.of(grant, made, pass(fixture), another)))).then().statusCode(200);
            denied(() -> launch(fixture, actor, request -> beside(fixture, request, taking)));
            denied(() -> launch(fixture, actor, request -> from(templateWith(fixture, taking), request)));
            Map<String, Object> one = Map.of("Effect", "Allow", "Action", "ec2:RunInstances",
                    "Resource", PREFIX + "network-interface/" + existing);
            SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of("UserName", user.name(), "PolicyName", "launch",
                    "PolicyDocument", policy(List.of(grant, made, pass(fixture), one)))).then().statusCode(200);
            assertEquals(2, interfaces(fixture, launch(fixture, actor, request -> beside(fixture, request, taking))));
        }
    }

    /** The launch takes the interfaces its authorization reads: from number 1 to the first one missing. */
    @Test
    void anInterfaceThatIsNotAskedForIsNotLaunched() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        Ec2Client admin = fixture.admin();
        String existing = admin.createNetworkInterface(request -> request.subnetId(other.subnet())
                .groups(other.group())).networkInterface().networkInterfaceId();
        cleanup.register(() -> admin.deleteNetworkInterface(request -> request.networkInterfaceId(existing)));
        Map<String, Object> grant = Map.of("Effect", "Allow", "Action", "ec2:RunInstances", "Resource", List.of(
                "arn:aws:ec2:us-east-1::image/" + IMAGE, PREFIX + "instance/*", PREFIX + "volume/*",
                PREFIX + "network-interface/*", PREFIX + "subnet/" + fixture.subnet(),
                PREFIX + "security-group/" + fixture.group()));
        Map<String, String> primary = Map.of("NetworkInterface.1.DeviceIndex", "0", "NetworkInterface.1.SubnetId",
                fixture.subnet(), "NetworkInterface.1.SecurityGroupId.1", fixture.group());
        Map<String, String> placed = Map.of("SubnetId", fixture.subnet(), "SecurityGroupId.1", fixture.group());
        try (SignedIamUsers.User user = user(List.of(grant))) {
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
        }
        assertEquals(NetworkInterfaceStatus.AVAILABLE, admin.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(existing)).networkInterfaces().getFirst().status());
    }

    /**
     * Sends a launch with {@code sent} and the interface {@code asked} under {@code prefix}, checks that nothing of
     * it is outside the fixture's subnet and group, and returns the number of interfaces launched.
     */
    private int launched(Fixture fixture, SignedIamUsers.User user, Map<String, String> sent,
                         String prefix, String device, Map<String, String> asked) throws Exception {
        Map<String, String> form = new HashMap<>(sent);
        form.putAll(Map.of("ImageId", IMAGE, "InstanceType", "t3.micro", "MinCount", "1", "MaxCount", "1",
                prefix + ".DeviceIndex", device));
        asked.forEach((member, value) -> form.put(prefix + "." + member, value));
        List<String> instances = SignedRestRequests.query(endpoint, AwsRequestSigner.signedAs(user.accessKeyId(),
                user.secretAccessKey(), "ec2"), "RunInstances", "2016-11-15", form).xmlPath()
                .getList("RunInstancesResponse.instancesSet.item.instanceId");
        if (instances.isEmpty()) {
            return 0;
        }
        cleanup.register(() -> fixture.admin().terminateInstances(request -> request.instanceIds(instances)));
        List<InstanceNetworkInterface> interfaces = fixture.admin().describeInstances(request -> request
                .instanceIds(instances)).reservations().getFirst().instances().getFirst().networkInterfaces();
        for (InstanceNetworkInterface each : interfaces) {
            assertEquals(fixture.subnet(), each.subnetId(), prefix);
            assertEquals(List.of(fixture.group()), each.groups().stream().map(GroupIdentifier::groupId).toList(),
                    prefix);
        }
        return interfaces.size();
    }

    /** A launch with the fixture's primary interface and {@code second} beside it, the primary one listed last. */
    private static void beside(Fixture fixture, RunInstancesRequest.Builder request,
                               Consumer<InstanceNetworkInterfaceSpecification.Builder> second) {
        request.imageId(IMAGE).instanceType("t3.micro").networkInterfaces(second,
                primary -> primary.deviceIndex(0).subnetId(fixture.subnet()).groups(fixture.group()));
    }

    private static void from(String template, RunInstancesRequest.Builder request) {
        request.launchTemplate(launch -> launch.launchTemplateId(template).version("1"));
    }

    /** A launch template with the fixture's primary interface and {@code second} beside it. */
    private String templateWith(Fixture fixture, Consumer<InstanceNetworkInterfaceSpecification.Builder> second) {
        InstanceNetworkInterfaceSpecification.Builder sent = InstanceNetworkInterfaceSpecification.builder();
        second.accept(sent);
        InstanceNetworkInterfaceSpecification asked = sent.build();
        String template = fixture.admin().createLaunchTemplate(request -> request
                .launchTemplateName("launch-" + UUID.randomUUID()).launchTemplateData(data -> data.imageId(IMAGE)
                        .instanceType("t3.micro").networkInterfaces(
                                value -> value.deviceIndex(0).subnetId(fixture.subnet()).groups(fixture.group()),
                                value -> value.deviceIndex(asked.deviceIndex()).subnetId(asked.subnetId())
                                        .networkInterfaceId(asked.networkInterfaceId())
                                        .groups(asked.hasGroups() ? asked.groups() : null)))).launchTemplate()
                .launchTemplateId();
        cleanup.register(() -> fixture.admin().deleteLaunchTemplate(request -> request.launchTemplateId(template)));
        return template;
    }

    private static int interfaces(Fixture fixture, String instance) {
        return fixture.admin().describeInstances(request -> request.instanceIds(instance)).reservations().getFirst()
                .instances().getFirst().networkInterfaces().size();
    }

    @Test
    void explicitProfileOverrideRequiresOnlyTheProfileActuallyUsed() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        try (SignedIamUsers.User user = user(List.of(launchGrant(fixture), pass(fixture)));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))
                    .iamInstanceProfile(profile -> profile.arn(other.profileArn()))));
            SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of(
                    "UserName", user.name(), "PolicyName", "launch",
                    "PolicyDocument", policy(List.of(launchGrant(fixture), pass(other))))).then().statusCode(200);
            String instance = assertDoesNotThrow(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))
                    .iamInstanceProfile(profile -> profile.name(other.name()))));
            assertEquals(other.profileArn(), fixture.admin().describeInstances(request -> request.instanceIds(instance))
                    .reservations().getFirst().instances().getFirst().iamInstanceProfile().arn());
            denied(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))));
        }
    }

    @Test
    void selectedTemplateVersionDeterminesWhichRoleIsPassed() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        fixture.admin().createLaunchTemplateVersion(request -> request.launchTemplateId(fixture.template())
                .sourceVersion("1").launchTemplateData(data -> data.iamInstanceProfile(
                        profile -> profile.arn(other.profileArn()))));
        fixture.admin().modifyLaunchTemplate(request -> request.launchTemplateId(fixture.template()).defaultVersion("2"));
        try (SignedIamUsers.User user = user(List.of(launchGrant(fixture), pass(fixture)));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            for (String version : List.of("2", "$Default", "$Latest")) {
                denied(() -> launch(fixture, actor, request -> request.launchTemplate(
                        template -> template.launchTemplateId(fixture.template()).version(version))));
            }
            denied(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateName(fixture.name()))));
            assertDoesNotThrow(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))));
        }
    }

    @Test
    void concurrentDefaultChangeCannotReplaceTheTemplateThatPassedAuthorization() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        fixture.admin().createLaunchTemplateVersion(request -> request.launchTemplateId(fixture.template())
                .sourceVersion("1").launchTemplateData(data -> data.iamInstanceProfile(
                        profile -> profile.arn(other.profileArn()))));
        doAnswer(invocation -> {
            LaunchTemplate selected = (LaunchTemplate) invocation.callRealMethod();
            fixture.admin().modifyLaunchTemplate(request ->
                    request.launchTemplateId(fixture.template()).defaultVersion("2"));
            return selected;
        }).when(service).launchTemplateForAuthorization("us-east-1", fixture.template(), null, "$Default");
        try (SignedIamUsers.User user = user(List.of(launchGrant(fixture), pass(fixture)));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            String instance = launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("$Default")));
            assertEquals(fixture.profileArn(), fixture.admin().describeInstances(
                            request -> request.instanceIds(instance))
                    .reservations().getFirst().instances().getFirst().iamInstanceProfile().arn());
        } finally {
            reset(service);
        }
    }

    @Test
    void repeatedAuthorizedClientTokenReturnsTheOriginalInstance() throws Exception {
        Fixture fixture = fixture();
        String token = UUID.randomUUID().toString();
        try (SignedIamUsers.User user = user(List.of(launchGrant(fixture), pass(fixture)));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            Consumer<RunInstancesRequest.Builder> request = value -> value.clientToken(token).launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"));
            String first = launch(fixture, actor, request);
            assertEquals(first, launch(fixture, actor, request));
        }
    }

    @Test
    void templateLaunchRequiresTagPermissionForItsRequestedInstanceTags() throws Exception {
        Fixture fixture = fixture();
        try (SignedIamUsers.User user = user(List.of(launchGrant(fixture), pass(fixture)));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            Consumer<RunInstancesRequest.Builder> selector = request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))
                    .tagSpecifications(spec -> spec.resourceType("instance")
                            .tags(tag -> tag.key("workflow").value(fixture.name())));
            denied(() -> launch(fixture, actor, selector));
            Map<String, Object> tagGrant = Map.of(
                    "Effect", "Allow", "Action", "ec2:CreateTags", "Resource", PREFIX + "instance/*",
                    "Condition", Map.of("StringEquals", Map.of("ec2:CreateAction", "RunInstances")));
            SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of(
                    "UserName", user.name(), "PolicyName", "launch",
                    "PolicyDocument", policy(List.of(launchGrant(fixture), pass(fixture), tagGrant))))
                    .then().statusCode(200);
            String instance = assertDoesNotThrow(() -> launch(fixture, actor, selector));
            assertEquals(fixture.name(), fixture.admin().describeInstances(request -> request.instanceIds(instance))
                    .reservations().getFirst().instances().getFirst().tags().stream()
                    .filter(tag -> "workflow".equals(tag.key())).findFirst().orElseThrow().value());
        }
    }

    @Test
    void inheritedInstanceProfileRequiresPassRole() throws Exception {
        Fixture fixture = fixture();
        Map<String, Object> run = Map.of("Effect", "Allow", "Action", "ec2:RunInstances", "Resource", "*");
        try (SignedIamUsers.User user = user(List.of(run));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateId(fixture.template()).version("1"))));
            SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of(
                    "UserName", user.name(), "PolicyName", "launch",
                    "PolicyDocument", policy(List.of(run, pass(fixture))))).then().statusCode(200);
            String instance = assertDoesNotThrow(() -> launch(fixture, actor, request -> request.launchTemplate(
                    template -> template.launchTemplateName(fixture.name()).version("1"))));
            assertEquals(fixture.profileArn(), fixture.admin().describeInstances(request -> request.instanceIds(instance))
                    .reservations().getFirst().instances().getFirst().iamInstanceProfile().arn());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:ResourceTag/workflow", "ec2:ResourceTag/workflow"})
    void scopedTerminationRejectsAMixedOwnershipBatchBeforeChangingInstances(String key) throws Exception {
        Fixture fixture = fixture();
        String owned = launch(fixture, fixture.admin(), request -> request.launchTemplate(
                template -> template.launchTemplateId(fixture.template()).version("1")));
        String other = launch(fixture, fixture.admin(), request -> request.launchTemplate(
                template -> template.launchTemplateId(fixture.template()).version("1")));
        fixture.admin().createTags(request -> request.resources(owned)
                .tags(tag -> tag.key("workflow").value(fixture.name())));
        Map<String, Object> grant = Map.of(
                "Effect", "Allow", "Action", "ec2:TerminateInstances", "Resource", PREFIX + "instance/*",
                "Condition", Map.of("StringEquals", Map.of(key, fixture.name())));
        try (SignedIamUsers.User user = user(List.of(grant));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> actor.terminateInstances(request -> request.instanceIds(owned, other)));
            assertEquals("running", state(fixture, owned));
            assertEquals("running", state(fixture, other));
            assertDoesNotThrow(() -> actor.terminateInstances(request -> request.instanceIds(owned)));
            assertEquals("terminated", state(fixture, owned));
            denied(() -> actor.terminateInstances(request -> request.instanceIds(other)));
            assertEquals("running", state(fixture, other));
        }
    }

    @Test
    void terminationPairsEachResourceWithItsOwnTagGrant() throws Exception {
        Fixture fixture = fixture();
        String first = launch(fixture, fixture.admin(), request -> request.launchTemplate(
                template -> template.launchTemplateId(fixture.template()).version("1")));
        String second = launch(fixture, fixture.admin(), request -> request.launchTemplate(
                template -> template.launchTemplateId(fixture.template()).version("1")));
        fixture.admin().createTags(request -> request.resources(first).tags(tag -> tag.key("owner").value("first")));
        fixture.admin().createTags(request -> request.resources(second).tags(tag -> tag.key("owner").value("second")));
        Map<String, Object> firstGrant = Map.of(
                "Effect", "Allow", "Action", "ec2:TerminateInstances", "Resource", PREFIX + "instance/" + first,
                "Condition", Map.of("StringEquals", Map.of("aws:ResourceTag/owner", "first")));
        Map<String, Object> secondGrant = Map.of(
                "Effect", "Allow", "Action", "ec2:TerminateInstances", "Resource", PREFIX + "instance/" + second,
                "Condition", Map.of("StringEquals", Map.of("aws:ResourceTag/owner", "second")));
        try (SignedIamUsers.User user = user(List.of(firstGrant, secondGrant));
             Ec2Client actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertDoesNotThrow(() -> actor.terminateInstances(request -> request.instanceIds(first, second)));
            assertEquals("terminated", state(fixture, first));
            assertEquals("terminated", state(fixture, second));
        }
    }

    private static Map<String, Object> launchGrant(Fixture fixture) {
        return Map.of(
                "Effect", "Allow", "Action", "ec2:RunInstances",
                "Resource", List.of("arn:aws:ec2:us-east-1::image/" + IMAGE,
                        PREFIX + "instance/*", PREFIX + "volume/*", PREFIX + "network-interface/*",
                        PREFIX + "subnet/" + fixture.subnet(), PREFIX + "security-group/" + fixture.group(),
                        PREFIX + "launch-template/" + fixture.template()),
                "Condition", Map.of("ArnEquals",
                        Map.of("ec2:LaunchTemplate", PREFIX + "launch-template/" + fixture.template())));
    }

    private static String state(Fixture fixture, String instance) {
        return fixture.admin().describeInstances(request -> request.instanceIds(instance))
                .reservations().getFirst().instances().getFirst().state().nameAsString();
    }

    private static Map<String, Object> pass(Fixture fixture) {
        return Map.of("Effect", "Allow", "Action", "iam:PassRole", "Resource", fixture.roleArn(),
                "Condition", Map.of("StringEquals", Map.of("iam:PassedToService", "ec2.amazonaws.com")));
    }

    private static void denied(Executable operation) {
        Ec2Exception failure = assertThrows(Ec2Exception.class, operation);
        assertEquals(403, failure.statusCode());
    }

    private String launch(Fixture fixture, Ec2Client actor, Consumer<RunInstancesRequest.Builder> selector) {
        RunInstancesRequest.Builder request = RunInstancesRequest.builder().minCount(1).maxCount(1);
        selector.accept(request);
        String instance = actor.runInstances(request.build()).instances().getFirst().instanceId();
        cleanup.register(() -> fixture.admin().terminateInstances(value -> value.instanceIds(instance)));
        return instance;
    }

    private SignedIamUsers.User user(List<Map<String, Object>> statements) throws Exception {
        return SignedIamUsers.createUser(endpoint, "launch-", "launch", policy(statements));
    }

    private static String policy(List<Map<String, Object>> statements) throws Exception {
        return MAPPER.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", statements));
    }

    private Fixture fixture() {
        String name = "launch-" + UUID.randomUUID();
        Ec2Client admin = client("test", "test");
        cleanup.register(admin::close);
        IamClient iam = IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        cleanup.register(iam::close);
        String role = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"ec2.amazonaws.com"}}]}""")).role().arn();
        cleanup.register(() -> iam.deleteRole(request -> request.roleName(name)));
        String profile = iam.createInstanceProfile(request -> request.instanceProfileName(name)).instanceProfile().arn();
        cleanup.register(() -> iam.deleteInstanceProfile(request -> request.instanceProfileName(name)));
        iam.addRoleToInstanceProfile(request -> request.instanceProfileName(name).roleName(name));
        cleanup.register(() -> iam.removeRoleFromInstanceProfile(request -> request.instanceProfileName(name).roleName(name)));
        String vpc = admin.createVpc(request -> request.cidrBlock("10.88.0.0/16")).vpc().vpcId();
        cleanup.register(() -> admin.deleteVpc(request -> request.vpcId(vpc)));
        String subnet = admin.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.88.1.0/24")
                .availabilityZone("us-east-1a")).subnet().subnetId();
        cleanup.register(() -> admin.deleteSubnet(request -> request.subnetId(subnet)));
        String group = admin.createSecurityGroup(request -> request.vpcId(vpc).groupName(name).description(name)).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(group)));
        String template = admin.createLaunchTemplate(request -> request.launchTemplateName(name).launchTemplateData(data ->
                data.imageId(IMAGE).instanceType("t3.micro").iamInstanceProfile(value -> value.name(name))
                        .networkInterfaces(value -> value.deviceIndex(0).subnetId(subnet).groups(group)
                                .deleteOnTermination(true)))).launchTemplate().launchTemplateId();
        cleanup.register(() -> admin.deleteLaunchTemplate(request -> request.launchTemplateId(template)));
        return new Fixture(admin, name, template, subnet, group, role, profile);
    }

    private Ec2Client client(String access, String secret) {
        return Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                .build();
    }

    private record Fixture(Ec2Client admin, String name, String template, String subnet,
                           String group, String roleArn, String profileArn) {
    }
}
