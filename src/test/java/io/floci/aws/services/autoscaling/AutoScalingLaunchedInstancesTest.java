package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Whose an instance is when its group goes, over a real EC2 service: a launch says so, and the group's name doesn't. */
@Timeout(60)
class AutoScalingLaunchedInstancesTest {
    private static final String REGION = "us-east-1";
    private static final String GROUP = "owner";

    private final Ec2Service ec2 = Ec2ServiceFixtures.mockModeService();
    private AutoScalingService service;
    private AutoScalingReconciler reconciler;

    @BeforeEach
    void autoScalingOverEc2() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        service = new AutoScalingService(null, mock(ElbV2Service.class),
                SharedStubs.among(EmulatorConfig.class, config), null);
        service.regionResolver = new RegionResolver(REGION, Ec2ServiceFixtures.ACCOUNT);
        service.ec2Service = ec2;
        reconciler = AutoScalingReconcilers.create(service, ec2, mock(ElbV2Service.class));
        service.createLaunchConfiguration(REGION, "config", null, "ami-test", "t3.micro", null, List.of(), null, null,
                null);
    }

    @AfterEach
    void stopWhatStillRuns() {
        service.deletions.stop();
    }

    // Catches: a launch whose owner is written after it, or an attachment that makes an instance the group's own.
    @Test
    void aLaunchNamesItsGroupUntilTheGroupLetsTheInstanceGo() {
        AutoScalingGroup group = groupWithAnInstance();
        String launched = onlyMember(group);
        String own = ownInstance();

        assertEquals(group.getAutoScalingGroupArn(), stored(launched).getLaunchingGroupArn());
        service.attachInstances(REGION, GROUP, List.of(own));
        assertEquals(GROUP, groupNameOn(own));
        assertNull(stored(own).getLaunchingGroupArn());

        service.detachInstances(REGION, GROUP, List.of(launched), true);
        service.attachInstances(REGION, GROUP, List.of(launched));
        assertNull(stored(launched).getLaunchingGroupArn(), "attached again, it is its owner's");
    }

    // Catches: an instance ended with a later group of the name, although it was started again since that was made.
    @Test
    void anInstanceLeftByAnEarlierGroupOfTheNameStays() {
        AutoScalingGroup earlier = groupWithAnInstance();
        String left = onlyMember(earlier);
        // As when Floci stopped between the launch and the group's record of it.
        earlier.getInstances().clear();
        service.groups.clear();
        AutoScalingGroup later = groupWithAnInstance();
        String member = onlyMember(later);
        ec2.stopInstances(REGION, List.of(left));
        ec2.startInstances(REGION, List.of(left));
        assertEquals(GROUP, groupNameOn(left));

        service.deleteAutoScalingGroup(REGION, GROUP, true);

        awaitGone();
        assertEquals("terminated", stored(member).getState().getName());
        assertEquals("running", stored(left).getState().getName());
    }

    // Catches: a user's instance ended because Floci stopped while it was attached, after its tags and before its group.
    @Test
    void anInstanceWhoseAttachmentWasCutShortStays() {
        AutoScalingGroup group = groupWithAnInstance();
        String own = ownInstance();
        ec2.createSystemTags(REGION, List.of(own), AutoScalingService.propagatedInstanceTags(group, List.of()));

        service.deleteAutoScalingGroup(REGION, GROUP, true);

        awaitGone();
        assertEquals("running", stored(own).getState().getName());
    }

    // Catches: an instance the group launched that outlives it, as Floci stopped before the group knew of it.
    @Test
    void aLaunchThatTheGroupNeverHeardOfGoesWithIt() {
        AutoScalingGroup group = groupWithAnInstance();
        String unrecorded = onlyMember(group);
        group.getInstances().clear();

        service.deleteAutoScalingGroup(REGION, GROUP, true);

        awaitGone();
        assertEquals("terminated", stored(unrecorded).getState().getName());
    }

    // Catches: a member of one group ended with another that launched it, when Floci stopped before that one knew of it.
    @Test
    void anInstanceAttachedToAnotherGroupOutlivesTheOneThatLaunchedIt() {
        AutoScalingGroup launcher = groupWithAnInstance();
        String launched = onlyMember(launcher);
        launcher.getInstances().clear();
        createGroup("other", 0);

        service.attachInstances(REGION, "other", List.of(launched));
        service.deleteAutoScalingGroup(REGION, GROUP, true);

        awaitGone();
        assertEquals("running", stored(launched).getState().getName());
        assertEquals("other", groupNameOn(launched));
        assertNull(stored(launched).getLaunchingGroupArn());
    }

    // Catches: an owner that is lost, or shown to somebody, on the way through the store.
    @Test
    void theOwnerIsPartOfTheRecord() {
        String launched = onlyMember(groupWithAnInstance());
        ObjectMapper json = new ObjectMapper();

        Instance read = json.readValue(json.writeValueAsString(stored(launched)), Instance.class);

        assertTrue(read.getLaunchingGroupArn().endsWith("autoScalingGroupName/" + GROUP));
    }

    private AutoScalingGroup groupWithAnInstance() {
        createGroup(GROUP, 1);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst();
        reconciler.reconcile(group);
        return group;
    }

    private void createGroup(String name, int desiredCapacity) {
        service.createAutoScalingGroup(REGION, name, "config", null, null, null, null, 0, 3, desiredCapacity, 300,
                List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(), Map.of(),
                AsgOptionalFields.none());
    }

    private static String onlyMember(AutoScalingGroup group) {
        assertEquals(1, group.getInstances().size());
        return group.getInstances().stream().map(AsgInstance::getInstanceId).findFirst().orElseThrow();
    }

    private String ownInstance() {
        return ec2.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null, List.of(), null, null, List.of(), null, null)
                .getInstances().getFirst().getInstanceId();
    }

    private Instance stored(String id) {
        return ec2.describeInstances(REGION, List.of(id), Map.of()).getFirst().getInstances().getFirst();
    }

    private String groupNameOn(String id) {
        return stored(id).getTags().stream().filter(tag -> AutoScalingService.GROUP_NAME_TAG.equals(tag.getKey()))
                .map(Tag::getValue).findFirst().orElse(null);
    }

    private void awaitGone() {
        await().atMost(Duration.ofSeconds(10))
                .until(() -> service.describeAutoScalingGroups(REGION, List.of(GROUP)).isEmpty());
    }
}
