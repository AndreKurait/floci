package io.floci.aws.services.ec2;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.FleetLaunchTemplateOverridesRequest;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a caller needs to make a fleet that launches later, and to end a fleet's instances with it. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2FleetIamIntegrationTest extends Ec2IamFixture {

    private static final String LAUNCHES = allowAll("ec2:CreateFleet", "ec2:RunInstances", "ec2:CreateTags");

    private String template;

    @BeforeEach
    void createTemplate() {
        template = admin.createLaunchTemplate(r -> r.launchTemplateName("fleet-iam").launchTemplateData(d -> d
                .imageId(IMAGE).instanceType("t3.micro").tagSpecifications(tags -> tags.resourceType("instance")
                        .tags(tag -> tag.key("team").value("blue"))))).launchTemplate().launchTemplateId();
    }

    /**
     * A fleet that launches later may use any of its launches once an instance ends or its capacity changes, so all of
     * them are checked when it is made, those past its target capacity too.
     */
    @Test
    void aLastingFleetIsCheckedOnEveryLaunchItMayMake() {
        Ec2Client caller = user(LAUNCHES,
                deny("ec2:CreateFleet", "instance/*", "StringEquals", "ec2:InstanceType", "t3.large"));

        allowed(() -> dryRun(caller, "1", "instant", 1, "t3.micro", "t3.large"));
        for (String type : List.of("maintain", "request")) {
            refused(() -> dryRun(caller, "1", type, 1, "t3.micro", "t3.large"));
            allowed(() -> dryRun(caller, "1", type, 1, "t3.micro", "t3.small"));
        }
        refused(() -> dryRun(caller, "1", "maintain", 0, "t3.micro", "t3.large"));
    }

    @Test
    void aFleetPassesTheRoleItsLaunchTemplateGivesItsInstances() {
        String profile = name(profile("fleet"));
        Ec2Client launcher = user(LAUNCHES);
        Ec2Client passer = user(LAUNCHES, allow("iam:PassRole"));

        for (String type : List.of("instant", "maintain")) {
            allowed(() -> dryRun(launcher, "1", type, 1, "t3.micro"));
        }
        admin.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(d -> d
                .imageId(IMAGE).instanceType("t3.micro").iamInstanceProfile(p -> p.name(profile))));
        admin.modifyLaunchTemplate(r -> r.launchTemplateId(template).defaultVersion("2"));
        for (String type : List.of("instant", "maintain")) {
            refused(() -> dryRun(launcher, "$Default", type, 1, "t3.micro"));
            allowed(() -> dryRun(passer, "$Default", type, 1, "t3.micro"));
        }
    }

    /** A lasting fleet's instances are ended by its own service-linked role, an instant one's by the caller. */
    @Test
    void endingAnInstantFleetsInstancesNeedsTheRightToTerminateEach() {
        String deletes = allow("ec2:DeleteFleets");
        String fleet = fleet("instant");

        for (Ec2Client caller : List.of(user(deletes), user(deletes, terminates("red")))) {
            refused(() -> caller.deleteFleets(r -> r.fleetIds(fleet).terminateInstances(true)));
        }
        assertEquals("active", state(fleet));
        assertTrue(user(deletes, terminates("blue")).deleteFleets(r -> r.fleetIds(fleet).terminateInstances(true))
                .unsuccessfulFleetDeletions().isEmpty());

        String lasting = fleet("maintain");
        await().atMost(Duration.ofSeconds(40)).until(() ->
                !admin.describeFleetInstances(r -> r.fleetId(lasting)).activeInstances().isEmpty());
        assertTrue(user(deletes).deleteFleets(r -> r.fleetIds(lasting).terminateInstances(true))
                .unsuccessfulFleetDeletions().isEmpty());
        await().atMost(Duration.ofSeconds(40)).until(() -> "deleted".equals(state(lasting)));
    }

    private static String terminates(String team) {
        return allow("ec2:TerminateInstances", "*", "StringEquals", "aws:ResourceTag/team", team);
    }

    private String fleet(String type) {
        return admin.createFleet(r -> r.type(type).targetCapacitySpecification(t -> t.totalTargetCapacity(1))
                .launchTemplateConfigs(c -> c.launchTemplateSpecification(s -> s.launchTemplateId(template)
                        .version("1")))).fleetId();
    }

    private String state(String fleet) {
        return admin.describeFleets(r -> r.fleetIds(fleet)).fleets().getFirst().fleetStateAsString();
    }

    private void dryRun(Ec2Client caller, String version, String type, int capacity, String... instanceTypes) {
        List<FleetLaunchTemplateOverridesRequest> overrides = List.of(instanceTypes).stream()
                .map(kind -> FleetLaunchTemplateOverridesRequest.builder().instanceType(kind).build()).toList();
        caller.createFleet(r -> r.type(type).dryRun(true)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(capacity))
                .launchTemplateConfigs(c -> c.launchTemplateSpecification(s -> s.launchTemplateId(template)
                        .version(version)).overrides(overrides)));
    }
}
