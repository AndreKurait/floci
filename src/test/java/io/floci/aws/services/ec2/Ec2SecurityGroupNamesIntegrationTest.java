package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateFleetRequest;
import software.amazon.awssdk.services.ec2.model.DefaultTargetCapacityType;
import software.amazon.awssdk.services.ec2.model.FleetType;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A launch that gives its security groups by name, as {@code aws ec2 run-instances --security-groups} does. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2SecurityGroupNamesIntegrationTest {

    private static final String IMAGE = "ami-1234567890abcdef0";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client admin;
    private String vpc;
    private String web;
    private String webId;

    @BeforeEach
    void makeGroup() {
        admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(admin::close);
        vpc = admin.describeVpcs(r -> r.filters(filter -> filter.name("is-default").values("true"))).vpcs()
                .getFirst().vpcId();
        web = "group-names-" + UUID.randomUUID();
        webId = group(web, vpc);
    }

    @Test
    void anInstanceHasTheGroupsItsLaunchNames() {
        String other = group("group-names-" + UUID.randomUUID(), vpc);
        assertEquals(Set.of(webId), launched(r -> r.securityGroups(web)));
        assertEquals(Set.of(webId, other), launched(r -> r.securityGroups(web).securityGroupIds(other)));

        String template = admin.createLaunchTemplate(r -> r.launchTemplateName(web).launchTemplateData(data ->
                data.securityGroupIds(other))).launchTemplate().launchTemplateId();
        cleanup.register(() -> admin.deleteLaunchTemplate(r -> r.launchTemplateId(template)));
        assertEquals(Set.of(other), launched(r -> r.launchTemplate(from -> from.launchTemplateId(template))));
        assertEquals(Set.of(webId), launched(r -> r.launchTemplate(from -> from.launchTemplateId(template))
                .securityGroups(web)));
    }

    /** A name says nothing of the VPC, so it is looked up in the default one alone and goes with no other place. */
    @Test
    void aNameIsOfAGroupOfTheDefaultVpcAlone() {
        String elsewhere = admin.createVpc(r -> r.cidrBlock("10.77.0.0/16")).vpc().vpcId();
        cleanup.register(() -> admin.deleteVpc(r -> r.vpcId(elsewhere)));
        String away = "group-names-" + UUID.randomUUID();
        group(away, elsewhere);
        assertAwsError("InvalidGroup.NotFound", 400, () -> launch(admin, r -> r.securityGroups(away)));
        assertAwsError("InvalidGroup.NotFound", 400, () -> launch(admin, r -> r.securityGroups(web, webId)));

        String subnet = admin.describeSubnets(r -> r.filters(filter -> filter.name("vpc-id").values(vpc))).subnets()
                .getFirst().subnetId();
        assertAwsError("InvalidParameterCombination", 400,
                () -> launch(admin, r -> r.securityGroups(web).subnetId(subnet)));
        assertAwsError("InvalidParameterCombination", 400, () -> launch(admin, r -> r.securityGroups(web)
                .networkInterfaces(InstanceNetworkInterfaceSpecification.builder().deviceIndex(0).build())));
    }

    /** A template keeps the names it is given, and each launch from it looks them up. */
    @Test
    void aTemplateGivesALaunchTheGroupsItNames() throws Exception {
        String template = admin.createLaunchTemplate(r -> r.launchTemplateName(web).launchTemplateData(data ->
                data.imageId(IMAGE).instanceType(InstanceType.T3_MICRO).securityGroups(web))).launchTemplate()
                .launchTemplateId();
        cleanup.register(() -> admin.deleteLaunchTemplate(r -> r.launchTemplateId(template)));
        admin.createLaunchTemplateVersion(r -> r.launchTemplateId(template).sourceVersion("1")
                .launchTemplateData(data -> data.keyName("other")));
        assertEquals(List.of(List.of(web), List.of(web)), admin.describeLaunchTemplateVersions(r ->
                r.launchTemplateId(template)).launchTemplateVersions().stream()
                .map(version -> version.launchTemplateData().securityGroups()).toList());

        Consumer<RunInstancesRequest.Builder> from = r -> r.launchTemplate(named -> named.launchTemplateId(template)
                .version("1"));
        assertEquals(Set.of(webId), launched(from));
        String other = group("group-names-" + UUID.randomUUID(), vpc);
        assertEquals(Set.of(other), launched(from.andThen(r -> r.securityGroupIds(other))));
        String subnet = admin.describeSubnets(r -> r.filters(filter -> filter.name("vpc-id").values(vpc))).subnets()
                .getFirst().subnetId();
        assertAwsError("InvalidParameterCombination", 400, () -> launch(admin, from.andThen(r -> r.subnetId(subnet))));

        String fleet = admin.createFleet(fleet(template).build()).instances().getFirst().instanceIds().getFirst();
        cleanup.register(() -> admin.terminateInstances(r -> r.instanceIds(fleet)));
        assertEquals(Set.of(webId), groups(fleet));

        as(denying(webId), caller -> {
            assertAwsError("UnauthorizedOperation", 403, () -> launch(caller, from));
            assertAwsError("DryRunOperation", 412, () -> launch(caller, from.andThen(r -> r.securityGroupIds(other))));
            assertAwsError("UnauthorizedOperation", 403, () -> caller.createFleet(fleet(template).dryRun(true)
                    .build()));
        });
        as(denying(Ec2Requests.defaultSecurityGroupId(admin, vpc)), caller -> {
            assertAwsError("DryRunOperation", 412, () -> launch(caller, from));
            assertAwsError("DryRunOperation", 412, () -> caller.createFleet(fleet(template).dryRun(true).build()));
        });
    }

    private static CreateFleetRequest.Builder fleet(String template) {
        return CreateFleetRequest.builder().type(FleetType.INSTANT)
                .targetCapacitySpecification(capacity -> capacity.totalTargetCapacity(1)
                        .defaultTargetCapacityType(DefaultTargetCapacityType.ON_DEMAND))
                .launchTemplateConfigs(config -> config.launchTemplateSpecification(named ->
                        named.launchTemplateId(template).version("1")));
    }

    @Test
    void aLaunchIsCheckedOnTheGroupsItNames() throws Exception {
        String usual = Ec2Requests.defaultSecurityGroupId(admin, vpc);
        as(denying(webId), caller -> {
            assertAwsError("UnauthorizedOperation", 403, () -> launch(caller, r -> r.securityGroups(web)));
            assertAwsError("DryRunOperation", 412, () -> launch(caller, r -> { }));
        });
        as(denying(usual), caller -> {
            assertAwsError("DryRunOperation", 412, () -> launch(caller, r -> r.securityGroups(web)));
            assertAwsError("UnauthorizedOperation", 403, () -> launch(caller, r -> { }));
        });
    }

    private void as(String policy, Consumer<Ec2Client> calls) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "group-names-", "named", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            calls.accept(caller);
        }
    }

    private static String denying(String group) {
        return """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":["ec2:RunInstances","ec2:CreateFleet"],"Resource":"*"},
                {"Effect":"Deny","Action":"ec2:RunInstances","Resource":"arn:aws:ec2:*:*:security-group/%s"}]}"""
                .formatted(group);
    }

    private static void launch(Ec2Client caller, Consumer<RunInstancesRequest.Builder> with) {
        caller.runInstances(request(with).dryRun(true).build());
    }

    private static RunInstancesRequest.Builder request(Consumer<RunInstancesRequest.Builder> with) {
        RunInstancesRequest.Builder request = RunInstancesRequest.builder().imageId(IMAGE)
                .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1);
        with.accept(request);
        return request;
    }

    /** The groups of an instance launched so, as EC2 describes it. */
    private Set<String> launched(Consumer<RunInstancesRequest.Builder> with) {
        String id = admin.runInstances(request(with).build()).instances().getFirst().instanceId();
        cleanup.register(() -> admin.terminateInstances(r -> r.instanceIds(id)));
        return groups(id);
    }

    private Set<String> groups(String instanceId) {
        Instance instance = admin.describeInstances(r -> r.instanceIds(instanceId)).reservations().getFirst()
                .instances().getFirst();
        return instance.securityGroups().stream().map(GroupIdentifier::groupId).collect(Collectors.toSet());
    }

    private String group(String name, String vpcId) {
        String made = admin.createSecurityGroup(r -> r.groupName(name).description("by name").vpcId(vpcId)).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(r -> r.groupId(made)));
        return made;
    }
}
