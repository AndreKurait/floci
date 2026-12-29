package io.floci.aws.services.ec2;

import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateFleetRequest;
import software.amazon.awssdk.services.ec2.model.DefaultTargetCapacityType;
import software.amazon.awssdk.services.ec2.model.FleetType;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A launch that gives its security groups by name, as {@code aws ec2 run-instances --security-groups} does. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2SecurityGroupNamesIntegrationTest extends Ec2IamFixture {

    private String vpc;
    private String web;
    private String webId;

    @BeforeEach
    void makeGroup() {
        vpc = defaultVpc();
        web = "web";
        webId = securityGroup(web, vpc);
    }

    @Test
    void anInstanceHasTheGroupsItsLaunchNames() {
        String other = securityGroup("other", vpc);
        assertEquals(Set.of(webId), launched(r -> r.securityGroups(web)));
        assertEquals(Set.of(webId, other), launched(r -> r.securityGroups(web).securityGroupIds(other)));

        String template = admin.createLaunchTemplate(r -> r.launchTemplateName(web).launchTemplateData(data ->
                data.securityGroupIds(other))).launchTemplate().launchTemplateId();
        assertEquals(Set.of(other), launched(r -> r.launchTemplate(from -> from.launchTemplateId(template))));
        assertEquals(Set.of(webId), launched(r -> r.launchTemplate(from -> from.launchTemplateId(template))
                .securityGroups(web)));
    }

    /** A name says nothing of the VPC, so it is looked up in the default one alone and goes with no other place. */
    @Test
    void aNameIsOfAGroupOfTheDefaultVpcAlone() {
        String elsewhere = admin.createVpc(r -> r.cidrBlock("10.77.0.0/16")).vpc().vpcId();
        String away = "away";
        securityGroup(away, elsewhere);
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
    void aTemplateGivesALaunchTheGroupsItNames() {
        String template = admin.createLaunchTemplate(r -> r.launchTemplateName(web).launchTemplateData(data ->
                data.imageId(IMAGE).instanceType(InstanceType.T3_MICRO).securityGroups(web))).launchTemplate()
                .launchTemplateId();
        admin.createLaunchTemplateVersion(r -> r.launchTemplateId(template).sourceVersion("1")
                .launchTemplateData(data -> data.keyName("other")));
        assertEquals(List.of(List.of(web), List.of(web)), admin.describeLaunchTemplateVersions(r ->
                r.launchTemplateId(template)).launchTemplateVersions().stream()
                .map(version -> version.launchTemplateData().securityGroups()).toList());

        Consumer<RunInstancesRequest.Builder> from = r -> r.launchTemplate(named -> named.launchTemplateId(template)
                .version("1"));
        assertEquals(Set.of(webId), launched(from));
        String other = securityGroup("other", vpc);
        assertEquals(Set.of(other), launched(from.andThen(r -> r.securityGroupIds(other))));
        String subnet = admin.describeSubnets(r -> r.filters(filter -> filter.name("vpc-id").values(vpc))).subnets()
                .getFirst().subnetId();
        assertAwsError("InvalidParameterCombination", 400, () -> launch(admin, from.andThen(r -> r.subnetId(subnet))));

        String fleet = admin.createFleet(fleet(template).build()).instances().getFirst().instanceIds().getFirst();
        assertEquals(Set.of(webId), groups(fleet));

        as(denying(webId), caller -> {
            refused(() -> launch(caller, from));
            allowed(() -> launch(caller, from.andThen(r -> r.securityGroupIds(other))));
            refused(() -> caller.createFleet(fleet(template).dryRun(true)
                    .build()));
        });
        as(denying(Ec2Requests.defaultSecurityGroupId(admin, vpc)), caller -> {
            allowed(() -> launch(caller, from));
            allowed(() -> caller.createFleet(fleet(template).dryRun(true).build()));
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
    void aLaunchIsCheckedOnTheGroupsItNames() {
        String usual = Ec2Requests.defaultSecurityGroupId(admin, vpc);
        as(denying(webId), caller -> {
            refused(() -> launch(caller, r -> r.securityGroups(web)));
            allowed(() -> launch(caller, r -> { }));
        });
        as(denying(usual), caller -> {
            allowed(() -> launch(caller, r -> r.securityGroups(web)));
            refused(() -> launch(caller, r -> { }));
        });
    }

    private static String denying(String group) {
        return policy(allowAll("ec2:RunInstances", "ec2:CreateFleet"),
                deny("ec2:RunInstances", "security-group/" + group));
    }

    private static void launch(Ec2Client caller, Consumer<RunInstancesRequest.Builder> with) {
        caller.runInstances(dryRun(with));
    }

    /** The groups of an instance launched so, as EC2 describes it. */
    private Set<String> launched(Consumer<RunInstancesRequest.Builder> with) {
        return groups(instance(with));
    }

    private Set<String> groups(String instanceId) {
        Instance instance = admin.describeInstances(r -> r.instanceIds(instanceId)).reservations().getFirst()
                .instances().getFirst();
        return instance.securityGroups().stream().map(GroupIdentifier::groupId).collect(Collectors.toSet());
    }
}
