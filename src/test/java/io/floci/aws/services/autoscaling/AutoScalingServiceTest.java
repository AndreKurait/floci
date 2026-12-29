package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneDistribution;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneImpairmentPolicy;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.InstanceLifecyclePolicy;
import io.floci.aws.services.autoscaling.model.InstanceMaintenancePolicy;
import io.floci.aws.services.autoscaling.model.InstanceRefresh;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationBlockDeviceMapping;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationOptions;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.autoscaling.model.NotificationConfiguration;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.autoscaling.model.ScalingPolicyOptions;
import io.floci.aws.services.autoscaling.model.ScheduledAction;
import io.floci.aws.services.autoscaling.model.WarmPoolConfiguration;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AutoScalingServiceTest {

    private static final String REGION = "us-east-1";
    private AutoScalingService service;

    @Test
    void standbyValidatesWholeBatchBeforeTrafficOrCapacityChanges() {
        ElbV2Service elb = mock(ElbV2Service.class);
        AutoScalingService selected = new AutoScalingService(null, elb);
        selected.regionResolver = service.regionResolver;
        selected.groups = service.groups;
        selected.ec2Service = mock(Ec2Service.class);
        when(selected.ec2Service.instanceContainerLiveness("i-owned")).thenReturn(ContainerLiveness.RUNNING);
        Instance running = new Instance();
        running.setInstanceId("i-owned");
        running.setState(new InstanceState(16, "running"));
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(running));
        when(selected.ec2Service.describeInstances(REGION, List.of("i-owned"), null))
                .thenReturn(List.of(reservation));
        AutoScalingGroup group = service.requireGroup(REGION, "test-asg");
        AsgInstance owned = new AsgInstance();
        owned.setInstanceId("i-owned");
        owned.setLifecycleState("InService");
        owned.setHealthStatus("Healthy");
        group.getInstances().add(owned);
        group.setTargetGroupARNs(List.of("shared-target-group"));

        assertThrows(AwsException.class, () -> selected.changeStandby(REGION, "test-asg",
                List.of("i-owned", "i-foreign"), true, true));
        verifyNoInteractions(elb);
        assertEquals("InService", owned.getLifecycleState());
        assertEquals(1, group.getDesiredCapacity());
        AutoScalingReconciler reconciler = new AutoScalingReconciler(selected, selected.ec2Service, elb);
        try {
            ScalingActivity entering = selected.changeStandby(REGION, "test-asg",
                    List.of("i-owned"), true, true).getFirst();
            assertEquals("InProgress", entering.getStatusCode());
            assertEquals("EnteringStandby", owned.getLifecycleState());
            verifyNoInteractions(elb);
            reconciler.reconcile(group);
            ArgumentCaptor<List<TargetDescription>> removed = ArgumentCaptor.captor();
            verify(elb).deregisterTargets(eq(REGION), eq("shared-target-group"), removed.capture());
            assertEquals(List.of("i-owned"), removed.getValue().stream().map(TargetDescription::getId).toList());
            assertEquals("Standby", owned.getLifecycleState());
            assertEquals(0, group.getDesiredCapacity());
            assertEquals(1, group.getInstances().size());
            ScalingActivity exiting = selected.changeStandby(REGION, "test-asg",
                    List.of("i-owned"), false, false).getFirst();
            assertEquals("PreInService", exiting.getStatusCode());
            assertEquals("Pending", owned.getLifecycleState());
            reconciler.reconcile(group);
            ArgumentCaptor<List<TargetDescription>> restored = ArgumentCaptor.captor();
            verify(elb).registerTargets(eq(REGION), eq("shared-target-group"), restored.capture());
            assertEquals(List.of("i-owned"), restored.getValue().stream().map(TargetDescription::getId).toList());
            assertEquals("InService", owned.getLifecycleState());
            assertEquals(1, group.getDesiredCapacity());
        } finally {
            reconciler.stop();
        }
    }

    @Test
    void detachDeregistersOnlyActualMembersBeforeRemovingOwnership() {
        ElbV2Service elb = mock(ElbV2Service.class);
        AutoScalingService selected = new AutoScalingService(null, elb);
        selected.regionResolver = new RegionResolver(REGION, "000000000000");
        selected.ec2Service = mock(Ec2Service.class);
        AutoScalingGroup group = service.requireGroup(REGION, "test-asg");
        selected.groups = service.groups;
        AsgInstance owned = new AsgInstance();
        owned.setInstanceId("i-owned");
        owned.setLifecycleState("InService");
        group.getInstances().add(owned);
        group.setTargetGroupARNs(List.of("shared-target-group"));

        selected.detachInstances(REGION, "test-asg", List.of("i-owned"), false);

        ArgumentCaptor<List<TargetDescription>> targets = ArgumentCaptor.captor();
        verify(elb).deregisterTargets(eq(REGION), eq("shared-target-group"), targets.capture());
        assertEquals(List.of("i-owned"), targets.getValue().stream().map(TargetDescription::getId).toList());
        assertTrue(group.getInstances().isEmpty());
    }

    @Test
    void detachDeregistrationFailurePreservesMembershipForRetry() {
        ElbV2Service elb = mock(ElbV2Service.class);
        AutoScalingService selected = new AutoScalingService(null, elb);
        selected.regionResolver = new RegionResolver(REGION, "000000000000");
        selected.ec2Service = mock(Ec2Service.class);
        selected.groups = service.groups;
        AutoScalingGroup group = service.requireGroup(REGION, "test-asg");
        AsgInstance owned = new AsgInstance();
        owned.setInstanceId("i-owned");
        owned.setLifecycleState("InService");
        group.getInstances().add(owned);
        group.setTargetGroupARNs(List.of("shared-target-group"));
        doThrow(new AwsException("Throttling", "retry", 503)).when(elb)
                .deregisterTargets(eq(REGION), eq("shared-target-group"), anyList());

        assertThrows(AwsException.class,
                () -> selected.detachInstances(REGION, "test-asg", List.of("i-owned"), false));

        assertEquals(List.of(owned), group.getInstances());
    }

    @Test
    void detachRejectsForeignMembershipBeforeDeregisteringOwnedTargets() {
        ElbV2Service elb = mock(ElbV2Service.class);
        AutoScalingService selected = new AutoScalingService(null, elb);
        selected.regionResolver = new RegionResolver(REGION, "000000000000");
        selected.ec2Service = mock(Ec2Service.class);
        selected.groups = service.groups;
        AutoScalingGroup group = service.requireGroup(REGION, "test-asg");
        AsgInstance owned = new AsgInstance();
        owned.setInstanceId("i-owned");
        owned.setLifecycleState("InService");
        group.getInstances().add(owned);
        group.setTargetGroupARNs(List.of("shared-target-group"));

        assertThrows(AwsException.class, () -> selected.detachInstances(
                REGION, "test-asg", List.of("i-owned", "i-other-group"), false));

        verifyNoInteractions(elb, selected.ec2Service);
        assertEquals(List.of(owned), group.getInstances());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void invalidCapacityTargetLimitPreventsStartup(int limit) {
        assertThrows(IllegalArgumentException.class, () -> new AutoScalingService(null, null, limit));
    }

    @BeforeEach
    void setUp() {
        service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION,
                "test-asg",
                null,
                "lt-original",
                null,
                "1",
                null,
                0,
                3,
                1,
                300,
                List.of("us-east-1a"),
                List.of("subnet-12345678"),
                List.of(),
                List.of(),
                "EC2",
                0,
                List.of("Default"),
                Map.of(), Map.of(), AsgOptionalFields.none());
    }

    @Test
    void describeScalingActivitiesFiltersIdsInNewestFirstOrder() {
        ScalingActivity oldest = recordActivityAt(REGION, "test-asg", 0);
        recordActivityAt(REGION, "test-asg", 1);
        ScalingActivity newest = recordActivityAt(REGION, "test-asg", 2);

        assertEquals(List.of(newest, oldest), service.describeScalingActivities(REGION, "test-asg",
                List.of(oldest.getActivityId(), newest.getActivityId(), oldest.getActivityId(), "unknown")));
        assertTrue(service.describeScalingActivities(REGION, "test-asg", List.of("unknown")).isEmpty());
    }

    @Test
    void describeScalingActivitiesRetainsScopeWithOptionalIds() {
        ScalingActivity activity = recordActivityAt(REGION, "test-asg", 0);
        ScalingActivity otherGroup = recordActivityAt(REGION, "other-asg", 1);
        ScalingActivity otherRegion = recordActivityAt("us-west-2", "test-asg", 2);
        List<String> ids = List.of(activity.getActivityId(), otherGroup.getActivityId(), otherRegion.getActivityId());

        assertEquals(List.of(activity), service.describeScalingActivities(REGION, "test-asg", ids));
        assertEquals(List.of(otherGroup, activity), service.describeScalingActivities(REGION, null, ids));
        assertEquals(List.of(activity), service.describeScalingActivities(REGION, "test-asg", null));
        assertEquals(List.of(activity), service.describeScalingActivities(REGION, "test-asg", List.of()));
        assertEquals(List.of(activity), service.describeScalingActivities(REGION, "test-asg"));
    }

    private ScalingActivity recordActivityAt(String region, String groupName, long seconds) {
        ScalingActivity activity = service.recordActivity(region, groupName, "Scaling activity", "Test", "Successful");
        activity.setStartTime(Instant.ofEpochSecond(seconds));
        return activity;
    }

    @Test
    void aGroupCreatedFromAnInstanceTakesALaunchConfigurationNamedAfterTheGroupDerivedFromTheInstance() {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        stubSourceInstance(ec2, sourceInstance());

        AutoScalingGroup group = service.createAutoScalingGroup(REGION, "asg-from-instance", null, "i-source",
                null, null, null, null, 0, 1, 0, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of(), Map.of(), Map.of(), AsgOptionalFields.none());

        assertEquals("asg-from-instance", group.getLaunchConfigurationName());
        LaunchConfiguration derived = service.describeLaunchConfigurations(REGION, List.of("asg-from-instance")).getFirst();
        assertAll(
                () -> assertEquals("ami-source", derived.getImageId()),
                () -> assertEquals("t3.small", derived.getInstanceType()),
                () -> assertEquals("source-key", derived.getKeyName()));
    }

    @Test
    void aGroupFromAnInstanceLeavesNoLaunchConfigurationBehindWhenItIsRefused() {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        when(ec2.describeInstances(REGION, List.of("i-missing"), Map.of()))
                .thenThrow(new AwsException("InvalidInstanceID.NotFound", "The instance ID 'i-missing' does not exist", 400));
        stubSourceInstance(ec2, sourceInstance());

        AwsException unknown = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION, "from-missing",
                null, "i-missing", null, null, null, null, 0, 1, 0, 300, List.of("us-east-1a"), List.of(), List.of(),
                List.of(), "EC2", 0, List.of(), Map.of(), Map.of(), AsgOptionalFields.none()));
        assertEquals("InvalidInstanceID.NotFound", unknown.getErrorCode());

        AwsException invalid = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "refused-from-instance", null, "i-source", null, null, null, null, 0, 1, 0, 300, List.of("us-east-1a"),
                List.of(), List.of(), List.of(), "EC2", 0, List.of(), Map.of(), Map.of(),
                new AsgOptionalFields("gpu", null, null, null)));
        assertEquals(AutoScalingService.INVALID_DESIRED_CAPACITY_TYPE_MESSAGE, invalid.getMessage());

        assertTrue(service.describeLaunchConfigurations(REGION,
                List.of("from-missing", "refused-from-instance")).isEmpty());
    }

    @Test
    void anInstanceIdIsRefusedAlongsideAnotherLaunchSource() {
        AwsException withLaunchConfiguration = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(
                REGION, "both-lc", "lc-named", "i-source", null, null, null, null, 0, 1, 0, 300,
                List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0, List.of(), Map.of(), Map.of(),
                AsgOptionalFields.none()));
        assertEquals("ValidationError", withLaunchConfiguration.getErrorCode());

        AwsException withLaunchTemplate = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(
                REGION, "both-lt", null, "i-source", "lt-web", null, null, null, 0, 1, 0, 300,
                List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0, List.of(), Map.of(), Map.of(),
                AsgOptionalFields.none()));
        assertEquals("ValidationError", withLaunchTemplate.getErrorCode());
    }

    @Test
    void aGroupFromAnInstanceTakesTheSubnetAndZoneOfTheInstanceWhenTheRequestNamesNeither() {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        Instance source = sourceInstance();
        source.setSubnetId("subnet-source");
        source.setPlacement(placementIn("us-east-1b"));
        stubSourceInstance(ec2, source);

        AutoScalingGroup group = service.createAutoScalingGroup(REGION, "placed-from-instance", null, "i-source",
                null, null, null, null, 0, 1, 0, 300, List.of(), List.of(), List.of(), List.of(), "EC2", 0,
                List.of(), Map.of(), Map.of(), AsgOptionalFields.none());

        assertAll(
                () -> assertEquals(List.of("subnet-source"), group.getSubnetIds()),
                () -> assertEquals(List.of("us-east-1b"), group.getAvailabilityZones()));
    }

    @Test
    void aGroupFromAnInstanceKeepsTheSubnetAndZoneTheRequestNames() {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        Instance source = sourceInstance();
        source.setSubnetId("subnet-source");
        source.setPlacement(placementIn("us-east-1b"));
        stubSourceInstance(ec2, source);

        AutoScalingGroup group = service.createAutoScalingGroup(REGION, "placed-by-caller", null, "i-source",
                null, null, null, null, 0, 1, 0, 300, List.of("us-east-1a"), List.of("subnet-caller"), List.of(),
                List.of(), "EC2", 0, List.of(), Map.of(), Map.of(), AsgOptionalFields.none());

        assertAll(
                () -> assertEquals(List.of("subnet-caller"), group.getSubnetIds()),
                () -> assertEquals(List.of("us-east-1a"), group.getAvailabilityZones()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theInstancePublicIpSettingIsCopiedToTheDerivedLaunchConfiguration(boolean publicIp) {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        Instance source = sourceInstance();
        source.setAssociatePublicIp(publicIp);
        stubSourceInstance(ec2, source);

        service.createAutoScalingGroup(REGION, "public-from-instance", null, "i-source", null, null, null, null, 0,
                1, 0, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0, List.of(), Map.of(),
                Map.of(), AsgOptionalFields.none());

        assertEquals(Boolean.valueOf(publicIp), service.describeLaunchConfigurations(REGION,
                List.of("public-from-instance")).getFirst().getAssociatePublicIpAddress());
    }

    @Test
    void aStoppedInstanceIsRefusedBeforeAnythingIsCreated() {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        Instance source = sourceInstance();
        source.setState(InstanceState.stopped());
        stubSourceInstance(ec2, source);

        assertRefusedWithoutCreating("stopped-from-instance", "i-source");
    }

    @Test
    void anInstanceAlreadyInAGroupIsRefusedBeforeAnythingIsCreated() {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        stubSourceInstance(ec2, sourceInstance());
        service.createLaunchConfiguration(REGION, "owner-lc", null, "ami-12345678", "t3.micro", null, null, null,
                null, null);
        service.createAutoScalingGroup(REGION, "owner-group", "owner-lc", null, null, null, null, 0, 1, 0, 300,
                List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0, List.of(), Map.of(), Map.of(),
                AsgOptionalFields.none());
        AsgInstance member = new AsgInstance();
        member.setInstanceId("i-source");
        member.setLifecycleState("InService");
        member.setHealthStatus("Healthy");
        service.describeAutoScalingGroups(REGION, List.of("owner-group")).getFirst().getInstances().add(member);

        assertRefusedWithoutCreating("second-from-instance", "i-source");
    }

    @Test
    void anInstanceWhoseImageIsGoneIsRefusedBeforeAnythingIsCreated() {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        Instance source = sourceInstance();
        when(ec2.describeInstances(REGION, List.of("i-source"), Map.of())).thenReturn(List.of(reservationOf(source)));
        when(ec2.describeImages(REGION, List.of("ami-source"), null)).thenReturn(List.of());

        assertRefusedWithoutCreating("image-gone-from-instance", "i-source");
    }

    private void assertRefusedWithoutCreating(String name, String instanceId) {
        AwsException refused = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION, name,
                null, instanceId, null, null, null, null, 0, 1, 0, 300, List.of("us-east-1a"), List.of(), List.of(),
                List.of(), "EC2", 0, List.of(), Map.of(), Map.of(), AsgOptionalFields.none()));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(instanceId), refused.getMessage());
        assertTrue(service.describeAutoScalingGroups(REGION, List.of(name)).isEmpty());
        assertTrue(service.describeLaunchConfigurations(REGION, List.of(name)).isEmpty());
    }

    private static void stubSourceInstance(Ec2Service ec2, Instance source) {
        when(ec2.describeInstances(REGION, List.of(source.getInstanceId()), Map.of()))
                .thenReturn(List.of(reservationOf(source)));
        Image image = new Image();
        image.setImageId(source.getImageId());
        when(ec2.describeImages(REGION, List.of(source.getImageId()), null)).thenReturn(List.of(image));
    }

    private static Placement placementIn(String zone) {
        Placement placement = new Placement();
        placement.setAvailabilityZone(zone);
        return placement;
    }

    private static Instance sourceInstance() {
        Instance source = new Instance();
        source.setInstanceId("i-source");
        source.setImageId("ami-source");
        source.setInstanceType("t3.small");
        source.setKeyName("source-key");
        source.setState(InstanceState.running());
        return source;
    }

    private static Reservation reservationOf(Instance instance) {
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(instance));
        return reservation;
    }

    @Test
    void zoneOnlyGroupAcceptsRealZonesOutsideTheLocalSubnetCatalog() {
        service.ec2Service = mock(Ec2Service.class);
        service.createLaunchConfiguration(REGION, "zone-lc", null, "ami-test", "t3.nano",
                null, List.of(), null, null, null);
        service.createAutoScalingGroup(REGION, "zone-only", "zone-lc", null, null, null, null,
                0, 0, 0, 300, List.of("us-east-1d"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of(), Map.of(), Map.of(), AsgOptionalFields.none());
        assertEquals(List.of("us-east-1d"), service.describeAutoScalingGroups(
                REGION, List.of("zone-only")).getFirst().getAvailabilityZones());
        service.updateAutoScalingGroup(REGION, "zone-only", null, null, null, null, null,
                null, 10, null, null, List.of("us-east-1d", "us-east-1f"), null,
                null, null, null, AsgOptionalFields.none());
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("zone-only")).getFirst();
        assertEquals(List.of("us-east-1d", "us-east-1f"), group.getAvailabilityZones());
        assertEquals(10, group.getMaxSize());
    }

    /** Sizes stored before they were checked stay, and the group takes any update that leaves them alone. */
    @Test
    void aGroupWithStoredSizesNoRequestMaySetTakesOtherUpdates() {
        service.restoreSizes(REGION, "test-asg", 3, 1, 2);

        updateMaxSize(null, 60);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(List.of(3, 1, 2), List.of(group.getMinSize(), group.getMaxSize(), group.getDesiredCapacity()));
        assertEquals(60, group.getDefaultCooldown());

        AwsException error = assertThrows(AwsException.class, () -> updateMaxSize(2, 90));
        assertEquals("Max bound, 2, must be greater than or equal to min bound, 3", error.getMessage());
        assertEquals(60, group.getDefaultCooldown());

        updateMaxSize(4, null);
        assertEquals(List.of(3, 4, 3), List.of(group.getMinSize(), group.getMaxSize(), group.getDesiredCapacity()));
    }

    private void updateMaxSize(Integer maxSize, Integer defaultCooldown) {
        service.updateAutoScalingGroup(REGION, "test-asg", null, null, null, null, null,
                null, maxSize, null, defaultCooldown, null, null, null, null, null, AsgOptionalFields.none());
    }

    @Test
    void rejectedSubnetLookupLeavesTheWholeGroupUpdateUnchanged() {
        service.ec2Service = mock(Ec2Service.class);
        service.createLaunchConfiguration(REGION, "subnet-lc", null, "ami-test", "t3.nano",
                null, List.of(), null, null, null);
        when(service.ec2Service.describeSubnets(REGION, List.of("subnet-missing"), null))
                .thenThrow(new AwsException("InvalidSubnetID.NotFound", "Subnet does not exist.", 400));

        assertThrows(AwsException.class, () -> service.updateAutoScalingGroup(
                REGION, "test-asg", "subnet-lc", null, null, null, null,
                null, 8, null, 60, null, List.of("subnet-missing"),
                null, null, null, AsgOptionalFields.none()));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals("lt-original", group.getLaunchTemplateId());
        assertNull(group.getLaunchConfigurationName());
        assertEquals(3, group.getMaxSize());
        assertEquals(300, group.getDefaultCooldown());
        assertEquals(List.of("us-east-1a"), group.getAvailabilityZones());
        assertEquals(List.of("subnet-12345678"), group.getSubnetIds());
    }

    @Test
    void startInstanceRefreshStoresCompletedRefreshAndAppliesDesiredLaunchTemplate() {
        InstanceRefresh request = new InstanceRefresh();
        request.setStrategy("Rolling");
        request.setDesiredLaunchTemplateId("lt-updated");
        request.setDesiredLaunchTemplateVersion("2");
        request.setMinHealthyPercentage(90);
        request.setMaxHealthyPercentage(120);
        request.setInstanceWarmup(200);
        request.setSkipMatching(true);
        request.setAutoRollback(true);
        request.setCheckpointPercentages(List.of(50, 100));

        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", request);

        assertNotNull(refresh.getInstanceRefreshId());
        assertEquals("test-asg", refresh.getAutoScalingGroupName());
        assertEquals("Rolling", refresh.getStrategy());
        assertEquals("Successful", refresh.getStatus());
        assertEquals(100, refresh.getPercentageComplete());
        assertEquals(0, refresh.getInstancesToUpdate());
        assertEquals("lt-updated", refresh.getDesiredLaunchTemplateId());
        assertEquals("2", refresh.getDesiredLaunchTemplateVersion());
        assertEquals(90, refresh.getMinHealthyPercentage());
        assertEquals(120, refresh.getMaxHealthyPercentage());
        assertEquals(200, refresh.getInstanceWarmup());
        assertEquals(Boolean.TRUE, refresh.getSkipMatching());
        assertEquals(Boolean.TRUE, refresh.getAutoRollback());
        assertEquals(List.of(50, 100), refresh.getCheckpointPercentages());

        AutoScalingService.InstanceRefreshPage page =
                service.describeInstanceRefreshes(REGION, "test-asg", List.of(refresh.getInstanceRefreshId()), null, null);
        assertEquals(1, page.instanceRefreshes().size());
        assertEquals(refresh.getInstanceRefreshId(), page.instanceRefreshes().getFirst().getInstanceRefreshId());
        assertNull(page.nextToken());

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals("lt-updated", group.getLaunchTemplateId());
        assertEquals("2", group.getLaunchTemplateVersion());
        assertNull(group.getLaunchConfigurationName());
    }

    @Test
    void attachInstancesIncreasesDesiredCapacityEvenWhenLaunchesAreStillPending() {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-attached");
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.setMaxSize(5);
        group.setDesiredCapacity(3);

        service.attachInstances(REGION, "test-asg", List.of("i-attached"));

        assertEquals(4, group.getDesiredCapacity());
        assertEquals(List.of("i-attached"), group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        verify(service.ec2Service).createSystemTags(eq(REGION), eq(List.of("i-attached")), anyList());
    }

    @Test
    void attachInstancesRejectsExceedingMaximumSizeBeforeChangingTagsOrMembership() {
        service.ec2Service = mock(Ec2Service.class);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.setDesiredCapacity(0);
        group.setMaxSize(0);

        AwsException failure = assertThrows(AwsException.class,
                () -> service.attachInstances(REGION, "test-asg", List.of("i-attached")));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("AutoScalingGroup test-asg has min-size=0, max-size=0, and desired-size=0. "
                + "To attach 1 instance, please update the AutoScalingGroup sizes appropriately.", failure.getMessage());
        assertEquals(0, group.getDesiredCapacity());
        assertTrue(group.getInstances().isEmpty());
        verifyNoInteractions(service.ec2Service);
    }

    @Test
    void attachInstancesRejectsSuspendedLaunchesBeforeChangingTagsOrMembership() {
        service.ec2Service = mock(Ec2Service.class);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        service.suspendProcesses(REGION, "test-asg", List.of("Launch"));
        int desired = group.getDesiredCapacity();

        AwsException failure = assertThrows(AwsException.class,
                () -> service.attachInstances(REGION, "test-asg", List.of("i-attached")));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Cannot attach instances to AutoScalingGroup test-asg while the Launch process is suspended",
                failure.getMessage());
        assertEquals(desired, group.getDesiredCapacity());
        assertTrue(group.getInstances().isEmpty());
        verifyNoInteractions(service.ec2Service);
    }

    @Test
    void attachedInstancesReceivePropagatingTagsAndActualGroupName() {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-attached");
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.getTags().put("env", "group");
        group.getTags().put("hidden", "group");
        group.getTags().put(AutoScalingService.GROUP_NAME_TAG, "spoofed");
        group.getTagPropagateAtLaunch().putAll(Map.of("env", true, "hidden", false,
                AutoScalingService.GROUP_NAME_TAG, true));

        service.attachInstances(REGION, "test-asg", List.of("i-attached"));

        ArgumentCaptor<List<Tag>> appliedTags = ArgumentCaptor.captor();
        verify(service.ec2Service).createSystemTags(eq(REGION), eq(List.of("i-attached")), appliedTags.capture());
        assertEquals(Map.of("env", "group", AutoScalingService.GROUP_NAME_TAG, "test-asg"),
                appliedTags.getValue().stream().collect(Collectors.toMap(Tag::getKey, Tag::getValue)));
        assertEquals(List.of("i-attached"), group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsAlreadyOwnedInstancesBeforeAttachingAnyOfTheBatch(boolean sameGroup) {
        service.createAutoScalingGroup(REGION, "other-asg", null, "lt-original", null, "1", null,
                0, 3, 0, 300, List.of(REGION + "a"), List.of("subnet-12345678"), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-owned");
        service.attachInstances(REGION, "test-asg", List.of("i-owned"));
        clearInvocations(service.ec2Service);
        String target = sameGroup ? "test-asg" : "other-asg";
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of(target)).getFirst();
        int desired = group.getDesiredCapacity();
        List<String> original = group.getInstances().stream().map(AsgInstance::getInstanceId).toList();

        AwsException failure = assertThrows(AwsException.class,
                () -> service.attachInstances(REGION, target, List.of("i-free", "i-owned")));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals("[The Instance: i-owned is already part of AutoScalingGroup:test-asg]", failure.getMessage());
        assertEquals(original, group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        assertEquals(desired, group.getDesiredCapacity());
        verifyNoInteractions(service.ec2Service);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void detachInstancesRemovesOnlyTheDetachedInstancesMembershipTag(boolean decrementDesiredCapacity) {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-detached", "i-retained");
        service.attachInstances(REGION, "test-asg", List.of("i-detached", "i-retained"));

        service.detachInstances(REGION, "test-asg", List.of("i-detached"), decrementDesiredCapacity);

        verify(service.ec2Service).deleteSystemTag(
                REGION, List.of("i-detached"), "aws:autoscaling:groupName", "test-asg");
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(List.of("i-retained"),
                group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        assertEquals(decrementDesiredCapacity ? 2 : 3, group.getDesiredCapacity());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void detachingAnInstanceTheGroupDoesNotHoldChangesNoTags(boolean decrementDesiredCapacity) {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-member");
        service.attachInstances(REGION, "test-asg", List.of("i-member"));
        int desiredCapacity = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst()
                .getDesiredCapacity();
        clearInvocations(service.ec2Service);

        assertThrows(AwsException.class, () -> service.detachInstances(
                REGION, "test-asg", List.of("i-stranger"), decrementDesiredCapacity));

        verify(service.ec2Service, never()).deleteSystemTag(anyString(), anyList(), anyString(), anyString());
        assertEquals(desiredCapacity, service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst()
                .getDesiredCapacity());
        assertEquals(List.of("i-member"), service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst().getInstances().stream().map(AsgInstance::getInstanceId).toList());
    }

    private void stubRunningAttachments(String... instanceIds) {
        Reservation reservation = new Reservation();
        for (String id : instanceIds) {
            Instance instance = new Instance();
            instance.setInstanceId(id);
            instance.setState(InstanceState.running());
            instance.setPlacement(new Placement(REGION + "a"));
            instance.setInstanceType("t3.nano");
            reservation.getInstances().add(instance);
        }
        when(service.ec2Service.describeInstances(eq(REGION), anyList(), isNull())).thenReturn(List.of(reservation));
        Subnet subnet = new Subnet();
        subnet.setAvailabilityZone(REGION + "a");
        when(service.ec2Service.describeSubnets(eq(REGION), anyList(), isNull())).thenReturn(List.of(subnet));
    }

    @Test
    void attachmentRejectsMissingEc2InstancesBeforeChangingMembershipOrTags() {
        service.ec2Service = mock(Ec2Service.class);
        when(service.ec2Service.describeInstances(REGION, List.of("i-missing"), null))
                .thenThrow(new AwsException("InvalidInstanceID.NotFound", "missing", 400));
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();

        AwsException failure = assertThrows(AwsException.class,
                () -> service.attachInstances(REGION, "test-asg", List.of("i-missing")));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Instance [i-missing] is invalid.", failure.getMessage());
        assertEquals(1, group.getDesiredCapacity());
        assertTrue(group.getInstances().isEmpty());
        verify(service.ec2Service, times(0)).createSystemTags(eq(REGION), anyList(), anyList());
    }

    @ParameterizedTest
    @CsvSource({"80,stopped", "48,terminated", "0,pending", "32,shutting-down", "64,stopping"})
    void attachmentRejectsNonRunningBatchBeforeChangingMembershipOrTags(int code, String state) {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-running", "i-invalid");
        Reservation reservation = service.ec2Service.describeInstances(REGION, List.of("i-running", "i-invalid"), null)
                .getFirst();
        reservation.getInstances().getLast().setState(new InstanceState(code, state));
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();

        AwsException failure = assertThrows(AwsException.class,
                () -> service.attachInstances(REGION, "test-asg", List.of("i-running", "i-invalid")));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Instance i-invalid [{Code: " + code + ",Name: " + state
                + "}] is not in correct state. Instance(s) must be in 'running' state.", failure.getMessage());
        assertEquals(1, group.getDesiredCapacity());
        assertTrue(group.getInstances().isEmpty());
        verify(service.ec2Service, times(0)).createSystemTags(eq(REGION), anyList(), anyList());
    }

    @Test
    void attachmentRejectsZoneOutsideConfiguredSubnets() {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-other-zone");
        service.ec2Service.describeInstances(REGION, List.of("i-other-zone"), null).getFirst()
                .getInstances().getFirst().setPlacement(new Placement(REGION + "b"));

        AwsException failure = assertThrows(AwsException.class,
                () -> service.attachInstances(REGION, "test-asg", List.of("i-other-zone")));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("The list of availability zones [us-east-1a] for the group test-asg"
                + " does not contain the zone occupied by the instance i-other-zone [us-east-1b]", failure.getMessage());
        verify(service.ec2Service, times(0)).createSystemTags(eq(REGION), anyList(), anyList());
    }

    @Test
    void attachmentUsesActualZoneAndAllowsDifferentVpcAndSubnetWithinThatZone() {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-foreign-vpc");
        Instance instance = service.ec2Service.describeInstances(REGION, List.of("i-foreign-vpc"), null).getFirst()
                .getInstances().getFirst();
        instance.setPlacement(new Placement(REGION + "b"));
        instance.setVpcId("vpc-other");
        instance.setSubnetId("subnet-other");
        Subnet subnet = new Subnet();
        subnet.setAvailabilityZone(REGION + "b");
        when(service.ec2Service.describeSubnets(eq(REGION), anyList(), isNull())).thenReturn(List.of(subnet));

        service.attachInstances(REGION, "test-asg", List.of("i-foreign-vpc", "i-foreign-vpc"));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(2, group.getDesiredCapacity());
        assertEquals(1, group.getInstances().size());
        assertEquals(REGION + "b", group.getInstances().getFirst().getAvailabilityZone());
        assertEquals("t3.nano", group.getInstances().getFirst().getInstanceType());
        verify(service.ec2Service).createSystemTags(eq(REGION), eq(List.of("i-foreign-vpc")), anyList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void detachCountsRepeatedIdsOnce(boolean decrement) {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-detached");
        service.attachInstances(REGION, "test-asg", List.of("i-detached"));

        service.detachInstances(REGION, "test-asg", List.of("i-detached", "i-detached"), decrement);

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(decrement ? 1 : 2, group.getDesiredCapacity());
        assertTrue(group.getInstances().isEmpty());
        verify(service.ec2Service).deleteSystemTag(REGION, List.of("i-detached"), AutoScalingService.GROUP_NAME_TAG, "test-asg");
    }

    @Test
    void detachRejectsMissingMemberBeforeChangingTheBatch() {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-member");
        service.attachInstances(REGION, "test-asg", List.of("i-member"));
        clearInvocations(service.ec2Service);

        AwsException failure = assertThrows(AwsException.class,
                () -> service.detachInstances(REGION, "test-asg", List.of("i-member", "i-missing"), true));

        assertEquals("The instance i-missing is not part of Auto Scaling group test-asg.", failure.getMessage());
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(2, group.getDesiredCapacity());
        assertEquals(1, group.getInstances().size());
        verifyNoInteractions(service.ec2Service);
    }

    @Test
    void detachRejectsCapacityBelowMinimumBeforeChangingMembershipOrTags() {
        service.ec2Service = mock(Ec2Service.class);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.setMinSize(1);
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-member");
        instance.setLifecycleState("InService");
        group.getInstances().add(instance);

        AwsException failure = assertThrows(AwsException.class,
                () -> service.detachInstances(REGION, "test-asg", List.of("i-member"), true));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("AutoScalingGroup test-asg has min-size=1, max-size=3, and desired-size=1. "
                + "To detach 1 instance, please update the AutoScalingGroup sizes appropriately.", failure.getMessage());
        assertEquals(1, group.getDesiredCapacity());
        assertEquals(1, group.getInstances().size());
        verifyNoInteractions(service.ec2Service);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void membershipChangesRejectEmptyIdsBeforeChangingCapacity(boolean detach) {
        service.ec2Service = mock(Ec2Service.class);

        AwsException failure = assertThrows(AwsException.class, () -> {
            if (detach) {
                service.detachInstances(REGION, "test-asg", List.of(), true);
            } else {
                service.attachInstances(REGION, "test-asg", List.of());
            }
        });

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Instance ID(s) must be provided", failure.getMessage());
        assertEquals(1, service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst().getDesiredCapacity());
        verifyNoInteractions(service.ec2Service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Pending", "Detaching", "Terminating", "Terminated"})
    void detachRejectsIneligibleLifecycleBeforeChangingMembershipOrTags(String state) {
        service.ec2Service = mock(Ec2Service.class);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-member");
        instance.setLifecycleState(state);
        group.getInstances().add(instance);

        AwsException failure = assertThrows(AwsException.class,
                () -> service.detachInstances(REGION, "test-asg", List.of("i-member"), true));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("The instance i-member is not in InService or Standby or Pending:Retained or Terminating:Retained"
                + " or Warmed:Pending:Retained or Warmed:Terminating:Retained.", failure.getMessage());
        assertEquals(1, group.getDesiredCapacity());
        assertEquals(1, group.getInstances().size());
        verifyNoInteractions(service.ec2Service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Pending:Retained", "Terminating:Retained",
            "Warmed:Pending:Retained", "Warmed:Terminating:Retained"})
    void retainedMembersDetachOnlyWithoutDecrementingCapacity(String state) {
        service.ec2Service = mock(Ec2Service.class);
        AutoScalingGroup group = service.requireGroup(REGION, "test-asg");
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-retained");
        instance.setLifecycleState(state);
        group.getInstances().add(instance);

        AwsException failure = assertThrows(AwsException.class,
                () -> service.detachInstances(REGION, "test-asg", List.of("i-retained"), true));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals(1, group.getDesiredCapacity());
        assertEquals(List.of(instance), group.getInstances());
        verifyNoInteractions(service.ec2Service);

        service.detachInstances(REGION, "test-asg", List.of("i-retained"), false);

        assertEquals(1, group.getDesiredCapacity());
        assertTrue(group.getInstances().isEmpty());
        verify(service.ec2Service).deleteSystemTag(
                REGION, List.of("i-retained"), AutoScalingService.GROUP_NAME_TAG, "test-asg");
    }

    @Test
    void anInstanceRefreshResolvesTheProfileOfTheTemplateItsGroupLaunchesFromOnceItApplies() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-original", null, List.of("1")))
                .thenReturn(List.of(withProfile("version-one")));
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-original", null, List.of("2")))
                .thenReturn(List.of(withProfile("version-two")));
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-other", null, List.of("1")))
                .thenReturn(List.of(withProfile("other-at-one")));

        // The group launches from lt-original version 1: a version alone moves it, a template alone keeps it.
        assertEquals(Optional.of("version-two"),
                service.instanceRefreshInstanceProfile("test-asg", null, null, "2", REGION));
        assertEquals(Optional.of("other-at-one"),
                service.instanceRefreshInstanceProfile("test-asg", "lt-other", null, null, REGION));
        // Without a desired configuration the group keeps the template it was checked for when it named it.
        assertEquals(Optional.empty(), service.instanceRefreshInstanceProfile("test-asg", null, null, null, REGION));
        assertEquals(Optional.empty(),
                service.instanceRefreshInstanceProfile("no-such-group", null, null, "2", REGION));
    }

    @Test
    void aLaunchTemplateLookupNamingNoTemplateFindsNoProfileRatherThanAnyTemplatesProfile() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;

        assertEquals(Optional.empty(), service.launchTemplateInstanceProfile(null, " ", "2", REGION));
        verifyNoInteractions(ec2Service);
    }

    @Test
    void omittedLaunchTemplateVersionLooksUpDefaultProfile() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-original", null, List.of("$Default")))
                .thenReturn(List.of(withProfile("default-profile")));

        assertEquals(Optional.of("default-profile"),
                service.launchTemplateInstanceProfile("lt-original", null, null, REGION));
    }

    private static Stream<Arguments> launchTemplateVersionSelections() {
        return Stream.of(Arguments.of(null, "$Default"), Arguments.of("", "$Default"),
                Arguments.of(" ", "$Default"), Arguments.of("$Default", "$Default"),
                Arguments.of("$Latest", "$Latest"), Arguments.of("2", "2"));
    }

    @ParameterizedTest
    @MethodSource("launchTemplateVersionSelections")
    void launchTemplateProfileUsesTheSelectedVersion(String requested, String resolved) {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-selected", null, List.of()))
                .thenReturn(List.of(withProfile("unselected-profile")));
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-selected", null, List.of(resolved)))
                .thenReturn(List.of(withProfile("selected-profile")));

        assertEquals(Optional.of("selected-profile"),
                service.launchTemplateInstanceProfile("lt-selected", null, requested, REGION));
    }

    @ParameterizedTest
    @MethodSource("launchTemplateVersionSelections")
    void launchTemplateImageValidationAcceptsTheSelectedVersion(String requested, String resolved) {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        LaunchTemplate selected = new LaunchTemplate();
        selected.getData().setImageId("ami-selected");
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-selected", null, List.of()))
                .thenReturn(List.of(new LaunchTemplate()));
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-selected", null, List.of(resolved)))
                .thenReturn(List.of(selected));

        createVersionSelectionGroup(requested);

        assertEquals(1, service.describeAutoScalingGroups(REGION, List.of("version-asg")).size());
    }

    @ParameterizedTest
    @MethodSource("launchTemplateVersionSelections")
    void launchTemplateImageValidationRejectsTheSelectedVersionBeforeMutation(String requested, String resolved) {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        LaunchTemplate unselected = new LaunchTemplate();
        unselected.getData().setImageId("ami-unselected");
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-selected", null, List.of()))
                .thenReturn(List.of(unselected));
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-selected", null, List.of(resolved)))
                .thenReturn(List.of(new LaunchTemplate()));

        AwsException failure = assertThrows(AwsException.class, () -> createVersionSelectionGroup(requested));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals(AutoScalingService.MISSING_LAUNCH_TEMPLATE_IMAGE_ID_MESSAGE, failure.getMessage());
        assertTrue(service.describeAutoScalingGroups(REGION, List.of("version-asg")).isEmpty());
    }

    private void createVersionSelectionGroup(String version) {
        service.createAutoScalingGroup(REGION, "version-asg", null, "lt-selected", null, version,
                null, 0, 1, 0, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
    }

    private static LaunchTemplate withProfile(String profileName) {
        LaunchTemplate version = new LaunchTemplate();
        version.getData().setIamInstanceProfile(new LaunchTemplateData.IamInstanceProfile(null, profileName));
        return version;
    }

    @ParameterizedTest
    @CsvSource(value = {"-,true", "'',true", "$Default,true", "$Latest,false", "2,false"}, nullValues = "-")
    void validationAndPassRoleUseTheSameDefaultTemplateVersion(String requestedVersion, boolean defaultVersion) {
        service.ec2Service = mock(Ec2Service.class);
        LaunchTemplate original = withProfile("default-profile");
        original.getData().setImageId("ami-default");
        LaunchTemplate latest = withProfile("latest-profile");
        when(service.ec2Service.describeLaunchTemplateVersions(eq(REGION), eq("lt-default"), isNull(), anyList()))
                .thenAnswer(invocation -> {
                    List<String> selectors = invocation.getArgument(3);
                    return selectors.equals(List.of("$Default")) ? List.of(original) : List.of(latest);
                });

        assertAll(
                () -> assertEquals(Optional.of(defaultVersion ? "default-profile" : "latest-profile"),
                        service.launchTemplateInstanceProfile("lt-default", null, requestedVersion, REGION)),
                () -> {
                    Runnable create = () -> service.createAutoScalingGroup(REGION, "default-version",
                            null, "lt-default", null, requestedVersion, null, 0, 1, 0, 300,
                            List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0,
                            List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
                    if (defaultVersion) {
                        assertDoesNotThrow(create::run);
                    } else {
                        assertEquals("ValidationError", assertThrows(AwsException.class, create::run).getErrorCode());
                    }
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"target", "classic"})
    void attachedInstancesRetryBothLoadBalancerRegistrationsBeforeBecomingInService(String failingService) {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-attached");
        when(service.ec2Service.instanceContainerLiveness("i-attached")).thenReturn(ContainerLiveness.RUNNING);
        AutoScalingGroup group = service.requireGroup(REGION, "test-asg");
        group.setDesiredCapacity(0);
        group.setTargetGroupARNs(List.of("attached-targets"));
        group.setLoadBalancerNames(List.of("attached-classic"));
        ElbV2Service targets = mock(ElbV2Service.class);
        ElbClassicService classic = mock(ElbClassicService.class);
        AwsException failure = new AwsException("InternalFailure", "registration unavailable", 500);
        if ("target".equals(failingService)) {
            doThrow(failure).doNothing().when(targets).registerTargets(eq(REGION), eq("attached-targets"), anyList());
        } else {
            when(classic.registerInstances(REGION, "attached-classic", List.of("i-attached")))
                    .thenThrow(failure).thenReturn(List.of("i-attached"));
        }
        AutoScalingReconciler reconciler = new AutoScalingReconciler(
                service, service.ec2Service, targets, classic, null);

        service.attachInstances(REGION, "test-asg", List.of("i-attached"));
        assertEquals(1, group.getDesiredCapacity());
        reconciler.reconcile(group);

        assertEquals("Pending", group.getInstances().getFirst().getLifecycleState());
        assertTrue(service.describeScalingActivities(REGION, "test-asg").isEmpty());
        reconciler.reconcile(group);

        assertEquals("InService", group.getInstances().getFirst().getLifecycleState());
        verify(targets, times(2)).registerTargets(eq(REGION), eq("attached-targets"), anyList());
        verify(classic, times("classic".equals(failingService) ? 2 : 1))
                .registerInstances(REGION, "attached-classic", List.of("i-attached"));
        assertEquals(List.of("Attaching an EC2 instance: i-attached"),
                service.describeScalingActivities(REGION, "test-asg").stream()
                        .map(activity -> activity.getDescription()).toList());
    }

    @Test
    void createAutoScalingGroupRejectsResolvedLaunchTemplateWithoutImageId() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        LaunchTemplate version = new LaunchTemplate();
        version.getData().setImageId(null);
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-no-image", null, List.of("1")))
                .thenReturn(List.of(version));

        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "missing-image-asg",
                null,
                "lt-no-image",
                null,
                "1",
                null,
                0,
                1,
                1,
                300,
                List.of("us-east-1a"),
                List.of(),
                List.of(),
                List.of(),
                "EC2",
                0,
                List.of("Default"),
                Map.of(), Map.of(), AsgOptionalFields.none()));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.MISSING_LAUNCH_TEMPLATE_IMAGE_ID_MESSAGE, error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.describeAutoScalingGroups(REGION, List.of("missing-image-asg")).isEmpty());
    }

    static Stream<String> rejectedUserData() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(new byte[10 * 1024 * 1024 + 1]);
        }
        return Stream.of("not base64!", "YQ==\n", "H4sI", Base64.getEncoder().encodeToString(new byte[16385]),
                Base64.getEncoder().encodeToString(bytes.toByteArray()));
    }

    @ParameterizedTest
    @MethodSource("rejectedUserData")
    void createLaunchConfigurationRejectsUnlaunchableDataBeforeSaving(String data) {
        AwsException error = assertThrows(AwsException.class, () -> service.createLaunchConfiguration(REGION,
                "invalid-data", null, "ami-test", "t3.micro", null, List.of(), data, null, null));
        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.describeLaunchConfigurations(REGION, List.of("invalid-data")).isEmpty());
        service.createLaunchConfiguration(REGION, "invalid-data", null, "ami-test", "t3.micro", null,
                List.of(), "YQ==", null, null);
        assertEquals("YQ==", service.describeLaunchConfigurations(REGION, List.of("invalid-data"))
                .getFirst().getUserData());
    }

    @Test
    void createLaunchConfigurationChecksSelectedInheritedDataAndAllowsValidOverride() {
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        Instance source = new Instance();
        source.setImageId("ami-test");
        source.setInstanceType("t3.micro");
        source.setEncodedUserData("not base64!");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(source));
        when(ec2.describeInstances(REGION, List.of("i-source"), Map.of())).thenReturn(List.of(reservation));
        assertThrows(AwsException.class, () -> service.createLaunchConfiguration(REGION, "inherited-invalid",
                "i-source", null, null, null, List.of(), null, null, null));
        assertTrue(service.describeLaunchConfigurations(REGION, List.of("inherited-invalid")).isEmpty());
        LaunchConfiguration overridden = service.createLaunchConfiguration(REGION, "overridden-valid",
                "i-source", null, null, null, List.of(), "Yg==", null, null);
        assertEquals("Yg==", overridden.getUserData());
        assertEquals("not base64!", source.getEncodedUserData());
    }

    @Test
    void createLaunchConfigurationRejectsMissingImageOrInstanceTypeWithoutInstanceId() {
        AwsException missingImage = assertThrows(AwsException.class, () -> service.createLaunchConfiguration(REGION,
                "lc-no-image",
                null,
                "",
                "t3.micro",
                null,
                List.of(),
                null,
                null,
                false));

        assertEquals("ValidationError", missingImage.getErrorCode());
        assertEquals(AutoScalingService.INVALID_LAUNCH_CONFIGURATION_PARAMETERS_MESSAGE, missingImage.getMessage());
        assertEquals(400, missingImage.getHttpStatus());
        assertTrue(service.describeLaunchConfigurations(REGION, List.of("lc-no-image")).isEmpty());

        AwsException missingInstanceType = assertThrows(AwsException.class,
                () -> service.createLaunchConfiguration(REGION,
                        "lc-no-instance-type",
                        null,
                        "ami-12345678",
                        null,
                        null,
                        List.of(),
                        null,
                        null,
                        false));

        assertEquals("ValidationError", missingInstanceType.getErrorCode());
        assertEquals(AutoScalingService.INVALID_LAUNCH_CONFIGURATION_PARAMETERS_MESSAGE,
                missingInstanceType.getMessage());
        assertEquals(400, missingInstanceType.getHttpStatus());
        assertTrue(service.describeLaunchConfigurations(REGION, List.of("lc-no-instance-type")).isEmpty());
    }

    @Test
    void createLaunchConfigurationWithInstanceIdCopiesSourceInstanceLaunchAttributes() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        Instance source = new Instance();
        source.setInstanceId("i-1234567890abcdef0");
        source.setImageId("ami-from-instance");
        source.setInstanceType("m7g.large");
        source.setKeyName("source-key");
        source.setSecurityGroups(List.of(new GroupIdentifier("sg-source", "default")));
        source.setUserData("source-user-data");
        source.setIamInstanceProfileArn("arn:aws:iam::000000000000:instance-profile/source");
        when(ec2Service.resolveIamInstanceProfileName("source"))
                .thenReturn(source.getIamInstanceProfileArn());
        Reservation reservation = new Reservation();
        reservation.getInstances().add(source);
        when(ec2Service.describeInstances(REGION, List.of("i-1234567890abcdef0"), Map.of()))
                .thenReturn(List.of(reservation));

        LaunchConfiguration launchConfiguration = service.createLaunchConfiguration(REGION,
                "lc-from-instance",
                "i-1234567890abcdef0",
                null,
                null,
                null,
                List.of(),
                null,
                null,
                false);

        assertEquals("ami-from-instance", launchConfiguration.getImageId());
        assertEquals("m7g.large", launchConfiguration.getInstanceType());
        assertEquals("source-key", launchConfiguration.getKeyName());
        assertEquals(List.of("sg-source"), launchConfiguration.getSecurityGroups());
        assertEquals("c291cmNlLXVzZXItZGF0YQ==", launchConfiguration.getUserData());
        assertEquals(Boolean.TRUE, launchConfiguration.getUserDataBase64Encoded());
        assertEquals("arn:aws:iam::000000000000:instance-profile/source",
                launchConfiguration.getIamInstanceProfile());
        assertEquals(launchConfiguration,
                service.describeLaunchConfigurations(REGION, List.of("lc-from-instance")).getFirst());
    }

    @Test
    void createLaunchConfigurationDefaultsInstanceMonitoringToEnabled() {
        LaunchConfiguration lc = service.createLaunchConfiguration(REGION, "lc-default-monitoring", null,
                "ami-12345678", "t3.micro", null, List.of(), null, null, null);

        assertEquals(Boolean.TRUE, lc.getInstanceMonitoringEnabled());
        assertEquals(List.of(), lc.getBlockDeviceMappings());
        assertEquals(Boolean.TRUE,
                service.describeLaunchConfigurations(REGION, List.of("lc-default-monitoring"))
                        .getFirst().getInstanceMonitoringEnabled());
    }

    @Test
    void createLaunchConfigurationKeepsAnExplicitInstanceMonitoringOverride() {
        LaunchConfiguration lc = service.createLaunchConfiguration(REGION, "lc-monitoring-off", null,
                "ami-12345678", "t3.micro", null, List.of(), null, null, null, Boolean.FALSE, List.of());

        assertEquals(Boolean.FALSE, lc.getInstanceMonitoringEnabled());
        assertEquals(Boolean.FALSE,
                service.describeLaunchConfigurations(REGION, List.of("lc-monitoring-off"))
                        .getFirst().getInstanceMonitoringEnabled());
    }

    @Test
    void createLaunchConfigurationStoresAndDescribesTheClassicLinkAndPlacementSettings() {
        LaunchConfigurationOptions options = new LaunchConfigurationOptions("vpc-0abc",
                List.of("sg-0abc", "sg-0def"), Boolean.TRUE, "aki-1", "ari-1", "dedicated", "0.05");

        service.createLaunchConfiguration(REGION, "lc-settings", null, "ami-12345678", "t3.micro", null,
                List.of(), null, null, null, null, List.of(), null, options);

        LaunchConfiguration stored = service.describeLaunchConfigurations(REGION, List.of("lc-settings")).getFirst();
        assertEquals("vpc-0abc", stored.getClassicLinkVpcId());
        assertEquals(List.of("sg-0abc", "sg-0def"), stored.getClassicLinkVpcSecurityGroups());
        assertEquals(Boolean.TRUE, stored.getEbsOptimized());
        assertEquals("aki-1", stored.getKernelId());
        assertEquals("ari-1", stored.getRamDiskId());
        assertEquals("dedicated", stored.getPlacementTenancy());
        assertEquals("0.05", stored.getSpotPrice());
    }

    @Test
    void createLaunchConfigurationWithoutSettingsStoresNone() {
        LaunchConfiguration lc = service.createLaunchConfiguration(REGION, "lc-no-settings", null,
                "ami-12345678", "t3.micro", null, List.of(), null, null, null, null, List.of(), null, null);

        assertNull(lc.getClassicLinkVpcId());
        assertEquals(List.of(), lc.getClassicLinkVpcSecurityGroups());
        assertNull(lc.getEbsOptimized());
        assertNull(lc.getKernelId());
        assertNull(lc.getRamDiskId());
        assertNull(lc.getPlacementTenancy());
        assertNull(lc.getSpotPrice());
    }

    @Test
    void createLaunchConfigurationRejectsAnUnknownPlacementTenancy() {
        LaunchConfigurationOptions options = new LaunchConfigurationOptions(null, List.of(), null, null, null,
                "host", null);

        AwsException error = assertThrows(AwsException.class, () -> service.createLaunchConfiguration(REGION,
                "lc-bad-tenancy", null, "ami-12345678", "t3.micro", null, List.of(), null, null, null, null,
                List.of(), null, options));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.INVALID_PLACEMENT_TENANCY_MESSAGE, error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.describeLaunchConfigurations(REGION, List.of("lc-bad-tenancy")).isEmpty());
    }

    @Test
    void createLaunchConfigurationRejectsClassicLinkWithoutSecurityGroups() {
        LaunchConfigurationOptions options = new LaunchConfigurationOptions("vpc-0abc", List.of(), null, null,
                null, null, null);

        AwsException error = assertThrows(AwsException.class, () -> service.createLaunchConfiguration(REGION,
                "lc-no-link-groups", null, "ami-12345678", "t3.micro", null, List.of(), null, null, null, null,
                List.of(), null, options));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.CLASSIC_LINK_SECURITY_GROUPS_REQUIRED_MESSAGE, error.getMessage());
        assertTrue(service.describeLaunchConfigurations(REGION, List.of("lc-no-link-groups")).isEmpty());
    }

    @Test
    void createLaunchConfigurationRejectsAnEmptyOrOversizedSetting() {
        LaunchConfigurationOptions empty = new LaunchConfigurationOptions(null, List.of(), null, "", null, null,
                null);
        LaunchConfigurationOptions oversized = new LaunchConfigurationOptions(null, List.of(), null, null, null,
                null, "x".repeat(256));

        AwsException emptyKernel = assertThrows(AwsException.class, () -> service.createLaunchConfiguration(REGION,
                "lc-empty-kernel", null, "ami-12345678", "t3.micro", null, List.of(), null, null, null, null,
                List.of(), null, empty));
        AwsException longPrice = assertThrows(AwsException.class, () -> service.createLaunchConfiguration(REGION,
                "lc-long-price", null, "ami-12345678", "t3.micro", null, List.of(), null, null, null, null,
                List.of(), null, oversized));

        assertEquals("ValidationError", emptyKernel.getErrorCode());
        assertTrue(emptyKernel.getMessage().contains("kernelId"));
        assertEquals("ValidationError", longPrice.getErrorCode());
        assertTrue(longPrice.getMessage().contains("spotPrice"));
        assertTrue(service.describeLaunchConfigurations(REGION, List.of("lc-empty-kernel", "lc-long-price"))
                .isEmpty());
    }

    @Test
    void createLaunchConfigurationRoundTripsBlockDeviceMappings() {
        LaunchConfigurationBlockDeviceMapping.Ebs ebs = new LaunchConfigurationBlockDeviceMapping.Ebs();
        ebs.setVolumeSize(100);
        ebs.setVolumeType("gp3");
        ebs.setIops(3000);
        ebs.setThroughput(125);
        ebs.setDeleteOnTermination(true);
        LaunchConfigurationBlockDeviceMapping mapping = new LaunchConfigurationBlockDeviceMapping();
        mapping.setDeviceName("/dev/xvda");
        mapping.setEbs(ebs);

        service.createLaunchConfiguration(REGION, "lc-with-root-device", null,
                "ami-12345678", "t3.micro", null, List.of(), null, null, null, null, List.of(mapping));

        List<LaunchConfigurationBlockDeviceMapping> stored = service.describeLaunchConfigurations(REGION, List.of("lc-with-root-device"))
                .getFirst().getBlockDeviceMappings();
        assertEquals(1, stored.size());
        assertEquals("/dev/xvda", stored.getFirst().getDeviceName());
        assertEquals(100, stored.getFirst().getEbs().getVolumeSize());
        assertEquals("gp3", stored.getFirst().getEbs().getVolumeType());
        assertEquals(3000, stored.getFirst().getEbs().getIops());
        assertEquals(125, stored.getFirst().getEbs().getThroughput());
        assertEquals(Boolean.TRUE, stored.getFirst().getEbs().getDeleteOnTermination());
    }

    @Test
    void createAutoScalingGroupRejectsUnresolvedLaunchTemplateBeforeMutation() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-missing", null, List.of("1")))
                .thenReturn(List.of());

        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "missing-template-asg",
                null,
                "lt-missing",
                null,
                "1",
                null,
                0,
                1,
                1,
                300,
                List.of("us-east-1a"),
                List.of(),
                List.of(),
                List.of(),
                "EC2",
                0,
                List.of("Default"),
                Map.of(), Map.of(), AsgOptionalFields.none()));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.INVALID_LAUNCH_TEMPLATE_MESSAGE, error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.describeAutoScalingGroups(REGION, List.of("missing-template-asg")).isEmpty());
    }

    @Test
    void updateAutoScalingGroupRejectsResolvedLaunchTemplateWithoutImageIdBeforeMutation() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        LaunchTemplate version = new LaunchTemplate();
        version.getData().setImageId("");
        when(ec2Service.describeLaunchTemplateVersions(REGION, "lt-no-image", null, List.of("2")))
                .thenReturn(List.of(version));

        AwsException error = assertThrows(AwsException.class, () -> service.updateAutoScalingGroup(
                REGION,
                "test-asg",
                null,
                "lt-no-image",
                null,
                "2",
                null,
                null,
                5,
                null,
                null,
                null,
                null,
                null,
                null,
                null, AsgOptionalFields.none()));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.MISSING_LAUNCH_TEMPLATE_IMAGE_ID_MESSAGE, error.getMessage());
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals("lt-original", group.getLaunchTemplateId());
        assertEquals(3, group.getMaxSize());
    }

    @Test
    void updateAutoScalingGroupRejectsVersionWithoutLaunchTemplateIdentifier() {
        AwsException error = assertThrows(AwsException.class, () -> service.updateAutoScalingGroup(
                REGION,
                "test-asg",
                null,
                null,
                null,
                "2",
                null,
                null,
                5,
                null,
                null,
                null,
                null,
                null,
                null,
                null, AsgOptionalFields.none()));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("LaunchTemplateVersion requires a LaunchTemplateId or LaunchTemplateName.", error.getMessage());
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals("1", group.getLaunchTemplateVersion());
        assertEquals(3, group.getMaxSize());
    }

    @Test
    void updateAutoScalingGroupRejectsDesiredConfigurationChangeDuringActiveInstanceRefresh() {
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");
        InstanceRefresh request = new InstanceRefresh();
        request.setDesiredLaunchTemplateId("lt-refresh");
        request.setDesiredLaunchTemplateVersion("2");
        service.startInstanceRefresh(REGION, "test-asg", request);

        AwsException error = assertThrows(AwsException.class, () -> service.updateAutoScalingGroup(
                REGION,
                "test-asg",
                null,
                "lt-next",
                null,
                "3",
                null,
                null,
                5,
                null,
                null,
                null,
                null,
                null,
                null,
                null, AsgOptionalFields.none()));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.ACTIVE_INSTANCE_REFRESH_DESIRED_CONFIGURATION_MESSAGE, error.getMessage());
        assertEquals(400, error.getHttpStatus());
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals("lt-refresh", group.getLaunchTemplateId());
        assertEquals("2", group.getLaunchTemplateVersion());
        assertEquals(3, group.getMaxSize());
    }

    @Test
    void describeInstanceRefreshesPaginatesNewestFirst() {
        InstanceRefresh first = service.startInstanceRefresh(REGION, "test-asg", new InstanceRefresh());
        InstanceRefresh second = service.startInstanceRefresh(REGION, "test-asg", new InstanceRefresh());
        first.setStartTime(Instant.EPOCH);

        AutoScalingService.InstanceRefreshPage firstPage =
                service.describeInstanceRefreshes(REGION, "test-asg", List.of(), 1, null);
        assertEquals(1, firstPage.instanceRefreshes().size());
        assertEquals(second.getInstanceRefreshId(), firstPage.instanceRefreshes().getFirst().getInstanceRefreshId());
        assertEquals("1", firstPage.nextToken());

        AutoScalingService.InstanceRefreshPage secondPage =
                service.describeInstanceRefreshes(REGION, "test-asg", List.of(), 1, firstPage.nextToken());
        assertEquals(1, secondPage.instanceRefreshes().size());
        assertEquals(first.getInstanceRefreshId(), secondPage.instanceRefreshes().getFirst().getInstanceRefreshId());
        assertNull(secondPage.nextToken());
    }

    @Test
    void startInstanceRefreshMarksActiveInstancesForReplacement() {
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");

        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", new InstanceRefresh());

        assertEquals("InProgress", refresh.getStatus());
        assertEquals("Instance refresh in progress.", refresh.getStatusReason());
        assertEquals(0, refresh.getPercentageComplete());
        assertEquals(1, refresh.getInstancesToUpdate());
        assertNull(refresh.getEndTime());

        AsgInstance instance = service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst()
                .getInstances()
                .getFirst();
        assertEquals("Terminating", instance.getLifecycleState());
    }

    @Test
    void startInstanceRefreshRejectsSecondRefreshWhileFirstIsActive() {
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");
        service.startInstanceRefresh(REGION, "test-asg", new InstanceRefresh());

        AwsException error = assertThrows(AwsException.class,
                () -> service.startInstanceRefresh(REGION, "test-asg", new InstanceRefresh()));

        assertEquals("InstanceRefreshInProgress", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void startInstanceRefreshSkipMatchingLeavesMatchingInstancesInService() {
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-matching", "InService", "lt-original", "1");
        InstanceRefresh request = new InstanceRefresh();
        request.setSkipMatching(true);

        service.startInstanceRefresh(REGION, "test-asg", request);

        AsgInstance instance = service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst()
                .getInstances()
                .getFirst();
        assertEquals("InService", instance.getLifecycleState());
    }

    @Test
    void startInstanceRefreshWithLaunchTemplateAliasDoesNotSkipExistingInstances() {
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.setLaunchTemplateVersion("$Latest");
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");
        InstanceRefresh request = new InstanceRefresh();
        request.setSkipMatching(true);

        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", request);

        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, refresh.getInstancesToUpdate());
        AsgInstance original = group.getInstances().getFirst();
        assertEquals("Terminating", original.getLifecycleState());

        group.getInstances().clear();
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-replacement", "InService", "lt-original", "2");
        refresh.getReplacements().getFirst().setReplacementInstanceId("i-replacement");
        service.completeInstanceRefreshIfSettled(REGION, "test-asg");

        InstanceRefresh completed = service.describeInstanceRefreshes(
                        REGION, "test-asg", List.of(refresh.getInstanceRefreshId()), null, null)
                .instanceRefreshes()
                .getFirst();
        assertEquals("Successful", completed.getStatus());
        assertEquals(0, completed.getInstancesToUpdate());
    }

    @Test
    void startInstanceRefreshWithDefaultLaunchTemplateAliasDoesNotSkipExistingInstances() {
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.setLaunchTemplateVersion("$Default");
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");
        InstanceRefresh request = new InstanceRefresh();
        request.setSkipMatching(true);

        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", request);

        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, refresh.getInstancesToUpdate());
        AsgInstance original = group.getInstances().getFirst();
        assertEquals("Terminating", original.getLifecycleState());

        group.getInstances().clear();
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-replacement", "InService", "lt-original", "2");
        refresh.getReplacements().getFirst().setReplacementInstanceId("i-replacement");
        service.completeInstanceRefreshIfSettled(REGION, "test-asg");

        InstanceRefresh completed = service.describeInstanceRefreshes(
                        REGION, "test-asg", List.of(refresh.getInstanceRefreshId()), null, null)
                .instanceRefreshes()
                .getFirst();
        assertEquals("Successful", completed.getStatus());
        assertEquals(0, completed.getInstancesToUpdate());
    }

    @Test
    void startInstanceRefreshWithDefaultLaunchTemplateVersionDoesNotSkipExistingInstances() {
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.setLaunchTemplateVersion(null);
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");
        InstanceRefresh request = new InstanceRefresh();
        request.setSkipMatching(true);

        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", request);

        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, refresh.getInstancesToUpdate());
        AsgInstance original = group.getInstances().getFirst();
        assertEquals("Terminating", original.getLifecycleState());
    }

    @Test
    void startInstanceRefreshWithBlankLaunchTemplateVersionDoesNotSkipExistingInstances() {
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.setLaunchTemplateVersion("");
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");
        InstanceRefresh request = new InstanceRefresh();
        request.setSkipMatching(true);

        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", request);

        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, refresh.getInstancesToUpdate());
        AsgInstance original = group.getInstances().getFirst();
        assertEquals("Terminating", original.getLifecycleState());
    }

    @Test
    void completeInstanceRefreshMarksSettledReplacementSuccessful() {
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");
        InstanceRefresh request = new InstanceRefresh();
        request.setDesiredLaunchTemplateId("lt-updated");
        request.setDesiredLaunchTemplateVersion("2");
        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", request);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.getInstances().clear();
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-replacement", "InService", "lt-updated", "2");

        refresh.getReplacements().getFirst().setReplacementInstanceId("i-replacement");
        service.completeInstanceRefreshIfSettled(REGION, "test-asg");

        InstanceRefresh completed = service.describeInstanceRefreshes(
                        REGION, "test-asg", List.of(refresh.getInstanceRefreshId()), null, null)
                .instanceRefreshes()
                .getFirst();
        assertEquals("Successful", completed.getStatus());
        assertEquals(100, completed.getPercentageComplete());
        assertEquals(0, completed.getInstancesToUpdate());
        assertNotNull(completed.getEndTime());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removingReadyReplacementSettlesRefresh(boolean terminate) {
        InstanceRefresh refresh = replacementRefresh("InService");
        removeReplacement(terminate);
        assertEquals("Successful", refresh.getStatus());
        assertEquals(100, refresh.getPercentageComplete());
        assertEquals(0, refresh.getInstancesToUpdate());
        assertNotNull(refresh.getEndTime());
        assertTrue(refresh.getReplacements().isEmpty(), "Removal releases ownership even after refresh completion");
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(0, group.getDesiredCapacity());
        if (terminate) {
            assertEquals("Terminating", group.getInstances().getFirst().getLifecycleState());
        } else {
            assertTrue(group.getInstances().isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removingPendingReplacementDoesNotCompleteRefresh(boolean terminate) {
        InstanceRefresh refresh = replacementRefresh("Pending");
        if (terminate) {
            removeReplacement(true);
            assertTrue(refresh.getReplacements().isEmpty(), "Termination releases pending ownership");
        } else {
            assertThrows(AwsException.class, () -> removeReplacement(false));
            assertEquals(1, refresh.getReplacements().size(), "Refused detach retains pending ownership");
        }
        assertEquals("InProgress", refresh.getStatus());
        assertNull(refresh.getEndTime());
    }

    @Test
    void emptyDetachDoesNotSettleReadyRefresh() {
        InstanceRefresh refresh = replacementRefresh("InService");
        assertThrows(AwsException.class, () -> service.detachInstances(REGION, "test-asg", List.of(), true));
        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, refresh.getReplacements().size());
        assertEquals(1, service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst().getDesiredCapacity());
    }

    @Test
    void failedDetachCleanupDoesNotSettleReadyRefresh() {
        InstanceRefresh refresh = replacementRefresh("InService");
        AwsException failure = new AwsException("InternalFailure", "cleanup failed", 500);
        doThrow(failure).when(service.ec2Service).deleteSystemTag(REGION,
                List.of("i-replacement"), AutoScalingService.GROUP_NAME_TAG, "test-asg");
        assertSame(failure, assertThrows(AwsException.class, () -> removeReplacement(false)));
        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, refresh.getReplacements().size());
        assertEquals("InService", service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst().getInstances().getFirst().getLifecycleState());
    }

    @Test
    void refusedDetachDoesNotSettleRefresh() {
        InstanceRefresh refresh = replacementRefresh("EnteringStandby");
        assertThrows(AwsException.class, () -> removeReplacement(false));
        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, refresh.getReplacements().size());
        verifyNoInteractions(service.ec2Service);
    }

    @Test
    void foreignRegionTerminationDoesNotSettleReadyRefresh() {
        InstanceRefresh refresh = replacementRefresh("InService");
        assertThrows(AwsException.class, () -> service.terminateInstanceInAutoScalingGroup(
                "us-west-2", "i-replacement", true));
        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, refresh.getReplacements().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removalPreservesMinimumCapacityAndOtherRefreshes(boolean terminate) {
        service.createAutoScalingGroup(REGION, "other-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of("subnet-12345678"), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        InstanceRefresh refresh = replacementRefresh("InService");
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.setMinSize(1);
        AutoScalingGroupFixture.addInstance(service, REGION, "other-asg", "i-other", "InService",
                "lt-original", "1");
        InstanceRefresh other = service.startInstanceRefresh(REGION, "other-asg", new InstanceRefresh());

        assertThrows(AwsException.class, () -> removeReplacement(terminate));

        assertEquals("InProgress", refresh.getStatus());
        assertEquals(1, group.getDesiredCapacity());

        group.setMinSize(0);
        removeReplacement(terminate);

        assertEquals("Successful", refresh.getStatus());
        assertEquals(0, group.getDesiredCapacity());
        assertEquals("InProgress", other.getStatus());
        assertNull(other.getEndTime());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removalRetainsDesiredCapacityWhenNotRequested(boolean terminate) {
        InstanceRefresh refresh = replacementRefresh("InService");
        if (terminate) {
            service.terminateInstanceInAutoScalingGroup(REGION, "i-replacement", false);
        } else {
            service.detachInstances(REGION, "test-asg", List.of("i-replacement"), false);
        }
        assertEquals("Successful", refresh.getStatus());
        assertEquals(1, service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst().getDesiredCapacity());
    }

    private InstanceRefresh replacementRefresh(String state) {
        service.ec2Service = mock(Ec2Service.class);
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService",
                "lt-original", "1");
        InstanceRefresh request = new InstanceRefresh();
        request.setDesiredLaunchTemplateId("lt-updated");
        request.setDesiredLaunchTemplateVersion("2");
        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", request);
        service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst().getInstances().clear();
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-replacement", state, "lt-updated", "2");
        refresh.getReplacements().getFirst().setReplacementInstanceId("i-replacement");
        return refresh;
    }

    private void removeReplacement(boolean terminate) {
        if (terminate) {
            service.terminateInstanceInAutoScalingGroup(REGION, "i-replacement", true);
        } else {
            service.detachInstances(REGION, "test-asg", List.of("i-replacement"), true);
        }
    }

    @Test
    void completeInstanceRefreshWaitsForReplacementCapacity() {
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-original", "InService", "lt-original", "1");
        InstanceRefresh refresh = service.startInstanceRefresh(REGION, "test-asg", new InstanceRefresh());
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        group.getInstances().clear();

        service.completeInstanceRefreshIfSettled(REGION, "test-asg");

        InstanceRefresh inProgress = service.describeInstanceRefreshes(
                        REGION, "test-asg", List.of(refresh.getInstanceRefreshId()), null, null)
                .instanceRefreshes()
                .getFirst();
        assertEquals("InProgress", inProgress.getStatus());
        assertEquals(0, inProgress.getPercentageComplete());
        assertEquals(1, inProgress.getInstancesToUpdate());
        assertNull(inProgress.getEndTime());
    }

    @Test
    void deleteAutoScalingGroupWithoutForceRejectsActiveInstances() {
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-active", "InService", "lt-original", "1");

        AwsException error = assertThrows(AwsException.class,
                () -> service.deleteAutoScalingGroup(REGION, "test-asg", false));

        assertEquals("ResourceInUse", error.getErrorCode());
    }

    @Test
    void deletingGroupPreservesSameNameGroupsHooksAndPoliciesInOtherRegions() {
        String otherRegion = "us-west-2";
        createGroup(otherRegion, "test-asg");
        createGroup(REGION, "test-asg::other");
        service.putLifecycleHook(REGION, "test-asg::other", "hook", "autoscaling:EC2_INSTANCE_LAUNCHING",
                null, null, null, 300, "CONTINUE");
        service.putScalingPolicy(REGION, "test-asg::other", "policy", "SimpleScaling", "ChangeInCapacity",
                1, 300, null, null);
        for (String region : List.of(REGION, otherRegion)) {
            service.putLifecycleHook(region, "test-asg", "hook", "autoscaling:EC2_INSTANCE_LAUNCHING",
                    null, null, null, 300, "CONTINUE");
            service.putScalingPolicy(region, "test-asg", "policy", "SimpleScaling", "ChangeInCapacity",
                    1, 300, null, null);
        }

        assertEquals(1, service.describeLifecycleHooks(REGION, "test-asg", null).size());
        assertEquals(1, service.describeLifecycleHooks(otherRegion, "test-asg", null).size());

        service.deleteAutoScalingGroup(REGION, "test-asg", false);

        assertEquals(1, service.describeLifecycleHooks(otherRegion, "test-asg", null).size());
        assertEquals(1, service.describePolicies(otherRegion, "test-asg", null).size());
        assertTrue(service.describePolicies(REGION, "test-asg", null).isEmpty());
        assertEquals(1, service.describeLifecycleHooks(REGION, "test-asg::other", null).size());
        assertEquals(1, service.describePolicies(REGION, "test-asg::other", null).size());
    }

    @Test
    void deletingPolicyMatchesRegionAndRequestedGroup() {
        createGroup("us-west-2", "test-asg");
        createGroup(REGION, "other-asg");
        for (String region : List.of(REGION, "us-west-2")) {
            service.putScalingPolicy(region, "test-asg", "policy", "SimpleScaling", "ChangeInCapacity",
                    1, 300, null, null);
        }
        service.putScalingPolicy(REGION, "other-asg", "policy", "SimpleScaling", "ChangeInCapacity",
                1, 300, null, null);

        service.deletePolicy(REGION, "test-asg", "policy");

        assertTrue(service.describePolicies(REGION, "test-asg", null).isEmpty());
        assertEquals(1, service.describePolicies("us-west-2", "test-asg", null).size());
        assertEquals(1, service.describePolicies(REGION, "other-asg", null).size());
        String policyArn = service.describePolicies("us-west-2", "test-asg", null).getFirst().getPolicyArn();
        service.deletePolicy("us-west-2", null, policyArn);
        assertTrue(service.describePolicies("us-west-2", "test-asg", null).isEmpty());
        assertEquals(1, service.describePolicies(REGION, "other-asg", null).size());
    }

    private static ScalingPolicy.StepAdjustment step(Double lower, Double upper, Integer adjustment) {
        ScalingPolicy.StepAdjustment step = new ScalingPolicy.StepAdjustment();
        step.setMetricIntervalLowerBound(lower);
        step.setMetricIntervalUpperBound(upper);
        step.setScalingAdjustment(adjustment);
        return step;
    }

    private static ScalingPolicy.PredictiveScalingConfiguration predictive(Double targetValue) {
        ScalingPolicy.PredefinedMetricSpecification pair = new ScalingPolicy.PredefinedMetricSpecification();
        pair.setPredefinedMetricType("ASGCPUUtilization");
        ScalingPolicy.PredictiveScalingMetricSpecification specification =
                new ScalingPolicy.PredictiveScalingMetricSpecification();
        specification.setTargetValue(targetValue);
        specification.setPredefinedMetricPairSpecification(pair);
        ScalingPolicy.PredictiveScalingConfiguration configuration = new ScalingPolicy.PredictiveScalingConfiguration();
        configuration.setMetricSpecifications(List.of(specification));
        return configuration;
    }

    private ScalingPolicy putPolicy(ScalingPolicyOptions options) {
        return service.putScalingPolicy(REGION, "test-asg", "policy", "StepScaling", "ChangeInCapacity",
                0, 300, null, null, options);
    }

    @Test
    void scalingPolicyStoresAndDescribesTheStepAggregationAndPredictiveSettings() {
        ScalingPolicy.PredictiveScalingConfiguration predictive = predictive(40.0);
        predictive.setMode("ForecastOnly");
        predictive.setMaxCapacityBreachBehavior("IncreaseMaxCapacity");
        predictive.setSchedulingBufferTime(120);
        predictive.setMaxCapacityBuffer(15);

        putPolicy(new ScalingPolicyOptions("Maximum", 3,
                List.of(step(0.0, 10.0, 1), step(10.0, null, 2)), predictive));

        ScalingPolicy stored = service.describePolicies(REGION, "test-asg", null).getFirst();
        assertEquals("Maximum", stored.getMetricAggregationType());
        assertEquals(3, stored.getMinAdjustmentMagnitude());
        assertEquals(2, stored.getStepAdjustments().size());
        assertEquals(10.0, stored.getStepAdjustments().get(1).getMetricIntervalLowerBound());
        assertNull(stored.getStepAdjustments().get(1).getMetricIntervalUpperBound());
        assertEquals("ForecastOnly", stored.getPredictiveScalingConfiguration().getMode());
        assertEquals(15, stored.getPredictiveScalingConfiguration().getMaxCapacityBuffer());
        assertEquals(40.0, stored.getPredictiveScalingConfiguration().getMetricSpecifications().getFirst().getTargetValue());
    }

    @Test
    void aPutThatLeavesTheSettingsOutClearsWhatThePolicyHeld() {
        putPolicy(new ScalingPolicyOptions("Average", 2, List.of(step(0.0, null, 1)), predictive(50.0)));

        putPolicy(null);

        ScalingPolicy stored = service.describePolicies(REGION, "test-asg", null).getFirst();
        assertNull(stored.getMetricAggregationType());
        assertNull(stored.getMinAdjustmentMagnitude());
        assertTrue(stored.getStepAdjustments().isEmpty());
        assertNull(stored.getPredictiveScalingConfiguration());
    }

    @Test
    void scalingPolicyWithAnUnknownAggregationTypeIsRefusedAndStoresNothing() {

        AwsException error = assertThrows(AwsException.class,
                () -> putPolicy(new ScalingPolicyOptions("Median", null, List.of(), null)));

        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("metricAggregationType"), error.getMessage());
        assertTrue(service.describePolicies(REGION, "test-asg", null).isEmpty());
    }

    @Test
    void aStepWithoutAScalingAdjustmentIsRefused() {

        AwsException error = assertThrows(AwsException.class,
                () -> putPolicy(new ScalingPolicyOptions(null, null, List.of(step(0.0, 5.0, null)), null)));

        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("stepAdjustments.1.member.scalingAdjustment"), error.getMessage());
    }

    @Test
    void predictiveSettingsOutsideTheModelAreRefusedTogether() {
        ScalingPolicy.PredictiveScalingConfiguration predictive = predictive(null);
        predictive.setMode("ForecastNow");
        predictive.setMaxCapacityBreachBehavior("Ignore");
        predictive.setSchedulingBufferTime(-1);
        predictive.setMaxCapacityBuffer(101);

        AwsException error = assertThrows(AwsException.class,
                () -> putPolicy(new ScalingPolicyOptions(null, null, List.of(), predictive)));

        assertEquals("ValidationError", error.getErrorCode());
        String message = error.getMessage();
        assertTrue(message.contains("metricSpecifications.1.member.targetValue"), message);
        assertTrue(message.contains("predictiveScalingConfiguration.mode"), message);
        assertTrue(message.contains("predictiveScalingConfiguration.maxCapacityBreachBehavior"), message);
        assertTrue(message.contains("predictiveScalingConfiguration.schedulingBufferTime"), message);
        assertTrue(message.contains("predictiveScalingConfiguration.maxCapacityBuffer"), message);
        assertTrue(service.describePolicies(REGION, "test-asg", null).isEmpty());
    }

    @Test
    void predictiveConfigurationWithoutMetricSpecificationsIsRefused() {
        ScalingPolicy.PredictiveScalingConfiguration predictive = new ScalingPolicy.PredictiveScalingConfiguration();
        predictive.setMode("ForecastAndScale");

        AwsException error = assertThrows(AwsException.class,
                () -> putPolicy(new ScalingPolicyOptions(null, null, List.of(), predictive)));

        assertTrue(error.getMessage().contains("predictiveScalingConfiguration.metricSpecifications"),
                error.getMessage());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("groupMutations")
    void deletionAfterGroupLookupDoesNotResurrectGroup(String name, Consumer<AutoScalingService> mutation)
            throws Exception {
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-active", "InService", "lt-original", "1");
        AtomicReference<Thread> mutator = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        service.groups = new ConcurrentHashMap<>(service.groups) {
            @Override
            public AutoScalingGroup get(Object key) {
                AutoScalingGroup group = super.get(key);
                if (Thread.currentThread() == mutator.get()) {
                    read.countDown();
                    try {
                        assertTrue(resume.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                return group;
            }
        };
        Thread change = new Thread(() -> {
            try {
                mutation.accept(service);
            } catch (Throwable e) {
                failure.compareAndSet(null, e);
            }
        });
        mutator.set(change);
        Thread delete = new Thread(() -> {
            try {
                service.deleteAutoScalingGroup(REGION, "test-asg", true);
            } catch (Throwable e) {
                failure.compareAndSet(null, e);
            }
        });
        try {
            change.start();
            assertTrue(read.await(5, TimeUnit.SECONDS));
            delete.start();
            ThreadStates.awaitState(delete, EnumSet.of(Thread.State.BLOCKED, Thread.State.TERMINATED),
                    Duration.ofSeconds(5), "the delete");
            assertTrue(!delete.isAlive() || delete.getState() == Thread.State.BLOCKED);
            resume.countDown();
            change.join(5000);
            delete.join(5000);
            assertFalse(change.isAlive());
            assertFalse(delete.isAlive());
            assertNull(failure.get());
            assertTrue(service.describeAutoScalingGroups(REGION, List.of("test-asg")).isEmpty());
            createGroup(REGION, "test-asg");
            assertTrue(service.describeLifecycleHooks(REGION, "test-asg", null).isEmpty());
            assertTrue(service.describePolicies(REGION, "test-asg", null).isEmpty());
            assertTrue(service.describeScheduledActions(REGION, "test-asg", null).isEmpty());
            assertNull(service.describeWarmPool(REGION, "test-asg"));
        } finally {
            resume.countDown();
            change.interrupt();
            delete.interrupt();
            change.join(5000);
            delete.join(5000);
        }
    }

    private static Stream<Arguments> groupMutations() {
        return Stream.of(
                Arguments.of("capacity", (Consumer<AutoScalingService>) s -> s.setDesiredCapacity(REGION, "test-asg", 2)),
                Arguments.of("configuration", (Consumer<AutoScalingService>) s -> s.updateAutoScalingGroup(
                        REGION, "test-asg", null, null, null, null, null, null, 4, null, null,
                        null, null, null, null, null, AsgOptionalFields.none())),
                Arguments.of("tags", (Consumer<AutoScalingService>) s -> s.createOrUpdateTags(
                        REGION, "test-asg", "auto-scaling-group", Map.of("k", "v"), Map.of("k", true))),
                Arguments.of("delete-tags", (Consumer<AutoScalingService>) s -> s.deleteTags(
                        REGION, "test-asg", "auto-scaling-group", List.of("k"))),
                Arguments.of("protection", (Consumer<AutoScalingService>) s -> s.setInstanceProtection(
                        REGION, "test-asg", List.of("i-active"), true)),
                Arguments.of("attach-targets", (Consumer<AutoScalingService>) s -> s.attachLoadBalancerTargetGroups(
                        REGION, "test-asg", List.of("target"))),
                Arguments.of("detach-targets", (Consumer<AutoScalingService>) s -> s.detachLoadBalancerTargetGroups(
                        REGION, "test-asg", List.of("target"))),
                Arguments.of("attach-balancers", (Consumer<AutoScalingService>) s -> s.attachLoadBalancers(
                        REGION, "test-asg", List.of("balancer"))),
                Arguments.of("detach-balancers", (Consumer<AutoScalingService>) s -> s.detachLoadBalancers(
                        REGION, "test-asg", List.of("balancer"))),
                Arguments.of("attach-traffic", (Consumer<AutoScalingService>) s -> s.attachTrafficSources(
                        REGION, "test-asg", List.of(new AutoScalingService.TrafficSourceIdentifier("traffic", "elbv2")))),
                Arguments.of("detach-traffic", (Consumer<AutoScalingService>) s -> s.detachTrafficSources(
                        REGION, "test-asg", List.of(new AutoScalingService.TrafficSourceIdentifier("traffic", "elbv2")))),
                Arguments.of("hook", (Consumer<AutoScalingService>) s -> s.putLifecycleHook(REGION, "test-asg", "hook",
                        "autoscaling:EC2_INSTANCE_LAUNCHING", null, null, null, 300, "CONTINUE")),
                Arguments.of("policy", (Consumer<AutoScalingService>) s -> s.putScalingPolicy(REGION, "test-asg", "policy",
                        "SimpleScaling", "ChangeInCapacity", 1, 300, null, null)),
                Arguments.of("schedule", (Consumer<AutoScalingService>) s -> s.putScheduledUpdateGroupAction(
                        REGION, "test-asg", "action", null, null, null, null, 0, 3, 1)),
                Arguments.of("warm-pool", (Consumer<AutoScalingService>) s -> s.putWarmPool(
                        REGION, "test-asg", 3, 1, "Stopped", false)));
    }

    private void createGroup(String region, String name) {
        service.createAutoScalingGroup(region, name, null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of(), List.of(), List.of(), List.of(), "EC2", 0, List.of(),
                Map.of(), Map.of(), AsgOptionalFields.none());
    }

    @Test
    void conditionalSaveDoesNotReinsertDeletedGroup() {
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();

        service.deleteAutoScalingGroup(REGION, "test-asg", false);

        assertFalse(service.saveAutoScalingGroupIfPresent(group));
        assertTrue(service.describeAutoScalingGroups(REGION, List.of("test-asg")).isEmpty());
    }

    @Test
    void forceDeleteAutoScalingGroupTerminatesActiveEc2Instances() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-active", "InService", "lt-original", "1");
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-terminated", "Terminated", "lt-original", "1");

        service.deleteAutoScalingGroup(REGION, "test-asg", true);

        verify(ec2Service).terminateInstances(REGION, List.of("i-active"));
        assertTrue(service.describeAutoScalingGroups(REGION, List.of("test-asg")).isEmpty());
    }

    @Test
    void forceDeleteAutoScalingGroupIgnoresStaleEc2Membership() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-stale", "InService", "lt-original", "1");
        doThrow(new AwsException("InvalidInstanceID.NotFound", "Instance i-stale was not found.", 400))
                .when(ec2Service)
                .terminateInstances(REGION, List.of("i-stale"));

        service.deleteAutoScalingGroup(REGION, "test-asg", true);

        verify(ec2Service).terminateInstances(REGION, List.of("i-stale"));
        assertTrue(service.describeAutoScalingGroups(REGION, List.of("test-asg")).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"OperationNotPermitted", "InternalError"})
    void forceDeleteAutoScalingGroupPreservesOwnershipOnTerminationFailure(String errorCode) {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-active", "InService", "lt-original", "1");
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        service.putLifecycleHook(REGION, "test-asg", "hook", "autoscaling:EC2_INSTANCE_LAUNCHING",
                null, null, null, 300, "CONTINUE");
        AwsException failure = new AwsException(errorCode, "Termination refused", 400);
        when(ec2Service.terminateInstances(REGION, List.of("i-active"))).thenThrow(failure);

        assertSame(failure, assertThrows(AwsException.class,
                () -> service.deleteAutoScalingGroup(REGION, "test-asg", true)));

        assertSame(group, service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst());
        assertEquals(List.of("i-active"), group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        assertEquals(1, service.describeLifecycleHooks(REGION, "test-asg", null).size());
    }

    @Test
    void forceDeleteAutoScalingGroupCanRetryAfterPartialTermination() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        service.ec2Service = ec2Service;
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-first", "InService", "lt-original", "1");
        AutoScalingGroupFixture.addInstance(service, REGION, "test-asg", "i-second", "InService", "lt-original", "1");
        when(ec2Service.terminateInstances(REGION, List.of("i-first"))).thenReturn(List.of())
                .thenThrow(new AwsException("InvalidInstanceID.NotFound", "Already removed", 400));
        AwsException failure = new AwsException("InternalError", "Termination failed", 500);
        when(ec2Service.terminateInstances(REGION, List.of("i-second"))).thenThrow(failure).thenReturn(List.of());

        assertSame(failure, assertThrows(AwsException.class,
                () -> service.deleteAutoScalingGroup(REGION, "test-asg", true)));
        assertEquals(List.of("i-first", "i-second"), service.describeAutoScalingGroups(
                REGION, List.of("test-asg")).getFirst().getInstances().stream().map(AsgInstance::getInstanceId).toList());

        service.deleteAutoScalingGroup(REGION, "test-asg", true);

        verify(ec2Service, times(2)).terminateInstances(REGION, List.of("i-first"));
        verify(ec2Service, times(2)).terminateInstances(REGION, List.of("i-second"));
        assertTrue(service.describeAutoScalingGroups(REGION, List.of("test-asg")).isEmpty());
    }

    @Test
    void createAutoScalingGroupRejectsMixedInstancesPolicyWithoutLaunchTemplate() {
        MixedInstancesPolicy policy = new MixedInstancesPolicy();
        MixedInstancesPolicy.InstancesDistribution distribution =
                new MixedInstancesPolicy.InstancesDistribution();
        distribution.setOnDemandBaseCapacity(1);
        policy.setInstancesDistribution(distribution);

        AwsException error = assertThrows(AwsException.class,
                () -> createWithMixedInstancesPolicy("mixed-no-lt", policy));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void createAutoScalingGroupRejectsMixedInstancesPolicyWithBlankLaunchTemplateIdentifiers() {
        MixedInstancesPolicy policy = new MixedInstancesPolicy();
        MixedInstancesPolicy.LaunchTemplate launchTemplate = new MixedInstancesPolicy.LaunchTemplate();
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                new MixedInstancesPolicy.LaunchTemplateSpecification();
        specification.setLaunchTemplateId("");
        specification.setLaunchTemplateName("  ");
        launchTemplate.setLaunchTemplateSpecification(specification);
        policy.setLaunchTemplate(launchTemplate);

        AwsException error = assertThrows(AwsException.class,
                () -> createWithMixedInstancesPolicy("mixed-blank-lt", policy));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void createAutoScalingGroupAcceptsMixedInstancesPolicyWithLaunchTemplate() {
        MixedInstancesPolicy policy = new MixedInstancesPolicy();
        MixedInstancesPolicy.LaunchTemplate launchTemplate = new MixedInstancesPolicy.LaunchTemplate();
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                new MixedInstancesPolicy.LaunchTemplateSpecification();
        specification.setLaunchTemplateId("lt-mixed");
        launchTemplate.setLaunchTemplateSpecification(specification);
        policy.setLaunchTemplate(launchTemplate);

        createWithMixedInstancesPolicy("mixed-with-lt", policy);

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("mixed-with-lt")).getFirst();
        assertEquals("lt-mixed",
                group.getMixedInstancesPolicy().getLaunchTemplate()
                        .getLaunchTemplateSpecification().getLaunchTemplateId());
    }

    private void createWithMixedInstancesPolicy(String name, MixedInstancesPolicy policy) {
        service.createAutoScalingGroup(REGION,
                name,
                null,
                null,
                null,
                null,
                policy,
                0,
                3,
                1,
                300,
                List.of("us-east-1a"),
                List.of(),
                List.of(),
                List.of(),
                "EC2",
                0,
                List.of("Default"),
                Map.of(), Map.of(), AsgOptionalFields.none());
    }

    @Test
    void putLifecycleHookRejectsNameOutsideModeledPattern() {
        AwsException ex = assertThrows(AwsException.class, () -> service.putLifecycleHook(REGION, "test-asg",
                "bad name!", "autoscaling:EC2_INSTANCE_LAUNCHING", null, null, null, null, null));
        assertEquals("ValidationError", ex.getErrorCode());
    }

    @Test
    void deleteLifecycleHookRejectsNameOutsideModeledPattern() {
        assertThrows(AwsException.class,
                () -> service.deleteLifecycleHook(REGION, "test-asg", "bad name!"));
    }

    @Test
    void completeLifecycleActionRejectsNameOutsideModeledPattern() {
        assertThrows(AwsException.class,
                () -> service.completeLifecycleAction(REGION, "test-asg", "bad name!",
                        "i-0123456789abcdef0", "CONTINUE", "12345678-1234-1234-1234-123456789012"));
    }

    @Test
    void completeLifecycleActionRejectsTokenOfWrongLength() {
        service.putLifecycleHook(REGION, "test-asg", "hook-1", "autoscaling:EC2_INSTANCE_LAUNCHING",
                null, null, null, null, null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.completeLifecycleAction(REGION, "test-asg", "hook-1",
                        "i-0123456789abcdef0", "CONTINUE", "not-a-uuid"));
        assertEquals("ValidationError", ex.getErrorCode());
    }

    @Test
    void completeLifecycleActionAllowsNullTokenWhenInstanceIdIdentifiesTheAction() {
        service.putLifecycleHook(REGION, "test-asg", "hook-1", "autoscaling:EC2_INSTANCE_LAUNCHING",
                null, null, null, null, null);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        AsgInstance pending = new AsgInstance();
        pending.setInstanceId("i-0123456789abcdef0");
        pending.setLifecycleState("Pending");
        group.getInstances().add(pending);
        service.beginLaunchLifecycleActions(group, pending, Instant.now());

        assertDoesNotThrow(() -> service.completeLifecycleAction(REGION, "test-asg", "hook-1",
                "i-0123456789abcdef0", "CONTINUE", null));
        assertEquals("Pending:Proceed", pending.getLifecycleState());
    }

    @Test
    void deleteLifecycleHookByNameRejectsNameOutsideModeledPattern() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.deleteLifecycleHookByName(REGION, "bad name!"));
        assertEquals("ValidationError", ex.getErrorCode());
    }

    @Test
    void deleteLifecycleHookByNameIsIdempotentOnNullPhysicalId() {
        assertDoesNotThrow(() -> service.deleteLifecycleHookByName(REGION, null));
    }

    private static final String LAUNCH = "autoscaling:EC2_INSTANCE_LAUNCH";
    private static final String TERMINATE = "autoscaling:EC2_INSTANCE_TERMINATE";
    private static final String TERMINATE_ERROR = "autoscaling:EC2_INSTANCE_TERMINATE_ERROR";

    private List<String> notificationEntries(String region, String group) {
        return service.describeNotificationConfigurations(region, List.of(group), null, null).items().stream()
                .map(c -> c.getTopicArn() + " " + c.getNotificationType()).toList();
    }

    @Test
    void notificationConfigurationsListOneEntryPerTopicAndEventType() {
        service.putNotificationConfiguration(REGION, "test-asg", "arn:aws:sns:us-east-1:000000000000:one",
                List.of(LAUNCH, TERMINATE));
        service.putNotificationConfiguration(REGION, "test-asg", "arn:aws:sns:us-east-1:000000000000:two",
                List.of(TERMINATE));

        assertEquals(List.of(
                "arn:aws:sns:us-east-1:000000000000:one " + LAUNCH,
                "arn:aws:sns:us-east-1:000000000000:one " + TERMINATE,
                "arn:aws:sns:us-east-1:000000000000:two " + TERMINATE), notificationEntries(REGION, "test-asg"));
    }

    @Test
    void putNotificationConfigurationReplacesWhatTheTopicHad() {
        String topic = "arn:aws:sns:us-east-1:000000000000:one";
        service.putNotificationConfiguration(REGION, "test-asg", topic, List.of(LAUNCH, TERMINATE));
        service.putNotificationConfiguration(REGION, "test-asg", topic, List.of(TERMINATE_ERROR, TERMINATE_ERROR));

        assertEquals(List.of(topic + " " + TERMINATE_ERROR), notificationEntries(REGION, "test-asg"));
    }

    @Test
    void aGroupSendsToTenTopicsAtMost() {
        for (int i = 0; i < 10; i++) {
            service.putNotificationConfiguration(REGION, "test-asg", "arn:aws:sns:us-east-1:000000000000:t" + i,
                    List.of(LAUNCH));
        }

        AwsException error = assertThrows(AwsException.class, () -> service.putNotificationConfiguration(REGION,
                "test-asg", "arn:aws:sns:us-east-1:000000000000:eleven", List.of(LAUNCH)));
        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(10, notificationEntries(REGION, "test-asg").size());
        service.putNotificationConfiguration(REGION, "test-asg", "arn:aws:sns:us-east-1:000000000000:t3",
                List.of(TERMINATE));
        assertEquals(10, notificationEntries(REGION, "test-asg").size());
    }

    @Test
    void putNotificationConfigurationRejectsWhatItCannotStore() {
        String topic = "arn:aws:sns:us-east-1:000000000000:one";

        assertEquals("ValidationError", assertThrows(AwsException.class, () -> service
                .putNotificationConfiguration(REGION, "test-asg", topic, List.of("autoscaling:NO_SUCH"))).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class, () -> service
                .putNotificationConfiguration(REGION, "test-asg", topic, List.of())).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class, () -> service
                .putNotificationConfiguration(REGION, "test-asg", null, List.of(LAUNCH))).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class, () -> service
                .putNotificationConfiguration(REGION, "no-such-asg", topic, List.of(LAUNCH))).getErrorCode());
        assertTrue(notificationEntries(REGION, "test-asg").isEmpty());
    }

    @Test
    void deleteNotificationConfigurationStopsOneTopicAndRefusesAnUnknownOne() {
        String one = "arn:aws:sns:us-east-1:000000000000:one";
        String two = "arn:aws:sns:us-east-1:000000000000:two";
        service.putNotificationConfiguration(REGION, "test-asg", one, List.of(LAUNCH));
        service.putNotificationConfiguration(REGION, "test-asg", two, List.of(LAUNCH, TERMINATE));

        service.deleteNotificationConfiguration(REGION, "test-asg", one);
        String never = "arn:aws:sns:us-east-1:000000000000:never";
        AwsException unknown = assertThrows(AwsException.class,
                () -> service.deleteNotificationConfiguration(REGION, "test-asg", never));

        assertEquals("ValidationError", unknown.getErrorCode());
        assertEquals("Notification Topic '" + never + "' doesn't exist for '000000000000'", unknown.getMessage());
        assertEquals(List.of(two + " " + LAUNCH, two + " " + TERMINATE), notificationEntries(REGION, "test-asg"));
    }

    @Test
    void describeNotificationConfigurationsPagesAndNamesGroups() {
        createGroup(REGION, "other-asg");
        String topic = "arn:aws:sns:us-east-1:000000000000:one";
        service.putNotificationConfiguration(REGION, "test-asg", topic, List.of(LAUNCH, TERMINATE));
        service.putNotificationConfiguration(REGION, "other-asg", topic, List.of(LAUNCH));

        PaginatedResult<NotificationConfiguration> first = service
                .describeNotificationConfigurations(REGION, null, 2, null);
        PaginatedResult<NotificationConfiguration> second = service
                .describeNotificationConfigurations(REGION, null, 2, first.nextToken());

        assertEquals(2, first.items().size());
        assertNotNull(first.nextToken());
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        assertEquals("other-asg", first.items().get(0).getAutoScalingGroupName());
        assertEquals(1, service.describeNotificationConfigurations(REGION, List.of("other-asg"), null, null)
                .items().size());
        assertTrue(service.describeNotificationConfigurations(REGION, List.of("no-such-asg"), null, null)
                .items().isEmpty());
        assertEquals("ValidationError", assertThrows(AwsException.class, () -> service
                .describeNotificationConfigurations(REGION, null, 101, null)).getErrorCode());
    }

    @Test
    void deletingAGroupRemovesItsNotificationConfigurationsAndNoOthers() {
        String topic = "arn:aws:sns:us-east-1:000000000000:one";
        createGroup("us-west-2", "test-asg");
        createGroup(REGION, "test-asg::other");
        for (String region : List.of(REGION, "us-west-2")) {
            service.putNotificationConfiguration(region, "test-asg", topic, List.of(LAUNCH));
        }
        service.putNotificationConfiguration(REGION, "test-asg::other", topic, List.of(LAUNCH));

        service.deleteAutoScalingGroup(REGION, "test-asg", false);

        assertEquals(List.of(topic + " " + LAUNCH), notificationEntries("us-west-2", "test-asg"));
        assertEquals(List.of(topic + " " + LAUNCH), notificationEntries(REGION, "test-asg::other"));
        assertTrue(notificationEntries(REGION, "test-asg").isEmpty());
    }

    @Test
    void putLifecycleHookRejectsNullNameWithNotNullMessage() {
        AwsException ex = assertThrows(AwsException.class, () -> service.putLifecycleHook(REGION, "test-asg",
                null, "autoscaling:EC2_INSTANCE_LAUNCHING", null, null, null, null, null));
        assertTrue(ex.getMessage().contains("must not be null"));
    }

    @Test
    void putLifecycleHookRejectsOverlongNameWithLengthMessage() {
        String tooLong = "h".repeat(256);
        AwsException ex = assertThrows(AwsException.class, () -> service.putLifecycleHook(REGION, "test-asg",
                tooLong, "autoscaling:EC2_INSTANCE_LAUNCHING", null, null, null, null, null));
        assertTrue(ex.getMessage().contains("length less than or equal to 255"),
                "expected a length-specific message, got: " + ex.getMessage());
    }

    @Test
    void putLifecycleHookRejectsBadCharsWithPatternMessage() {
        AwsException ex = assertThrows(AwsException.class, () -> service.putLifecycleHook(REGION, "test-asg",
                "bad name!", "autoscaling:EC2_INSTANCE_LAUNCHING", null, null, null, null, null));
        assertTrue(ex.getMessage().contains("regular expression pattern"));
    }

    @Test
    void setInstanceProtectionValidatesEmptyInstanceIdsBeforeGroupLookup() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.setInstanceProtection(REGION, "no-such-group", List.of(), true));
        assertEquals("ValidationError", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("At least one instance ID is required"),
                "a doubly-bad request (unknown group + empty list) must surface the missing-parameter "
                        + "error, not 'Group not found'; got: " + ex.getMessage());
    }

    @Test
    void setInstanceProtectionReportsAllMissingInstanceIds() {
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-real");
        instance.setLifecycleState("InService");
        instance.setHealthStatus("Healthy");
        service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst().getInstances().add(instance);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.setInstanceProtection(REGION, "test-asg",
                        List.of("i-missing-1", "i-missing-2"), true));
        assertTrue(ex.getMessage().contains("i-missing-1") && ex.getMessage().contains("i-missing-2"),
                "expected both missing IDs in the message, got: " + ex.getMessage());
    }

    @Test
    void setInstanceProtectionUsesSetContainmentAgainstDuplicateStoredInstanceIds() {
        AsgInstance dup1 = new AsgInstance();
        dup1.setInstanceId("i-dup");
        dup1.setLifecycleState("InService");
        dup1.setHealthStatus("Healthy");
        AsgInstance dup2 = new AsgInstance();
        dup2.setInstanceId("i-dup");
        dup2.setLifecycleState("InService");
        dup2.setHealthStatus("Healthy");
        List<AsgInstance> instances = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst().getInstances();
        instances.add(dup1);
        instances.add(dup2);

        assertDoesNotThrow(() -> service.setInstanceProtection(REGION, "test-asg", List.of("i-dup"), true));
        assertTrue(instances.stream().allMatch(AsgInstance::isProtectedFromScaleIn));
    }

    @Test
    void setInstanceHealthMarksAMemberOfAGroupWithoutAGracePeriod() {
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-health");
        instance.setLifecycleState("InService");
        instance.setHealthStatus("Healthy");
        service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst().getInstances().add(instance);

        assertDoesNotThrow(() -> service.setInstanceHealth(REGION, "i-health", "Unhealthy", true));
        assertEquals("Unhealthy", service.describeAutoScalingInstances(REGION, List.of("i-health"))
                .getFirst().instance().getHealthStatus());
    }

    @Test
    void groupDeletedMidIterationIsSkippedNotReturnedAsNull() {
        // A StorageBackedMap snapshots keys, then reads each value lazily; a group deleted between the
        // two reads comes back as a key with no value. Model that with a key the store lists but cannot get.
        InMemoryStorage<String, AutoScalingGroup> storage = new InMemoryStorage<>() {
            @Override
            public Set<String> keys() {
                Set<String> keys = new LinkedHashSet<>();
                keys.add(AutoScalingService.asgKey(REGION, "deleted-asg"));
                keys.addAll(super.keys());
                return keys;
            }
        };
        StorageBackedMap<AutoScalingGroup> groups = new StorageBackedMap<>(storage);
        groups.putAll(service.groups);
        service.groups = groups;
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-live");
        service.attachInstances(REGION, "test-asg", List.of("i-live"));
        service.createOrUpdateTags(REGION, "test-asg", "auto-scaling-group", Map.of("k", "v"), Map.of());

        assertFalse(service.describeAutoScalingGroups(null, null).contains(null));
        assertEquals(List.of("test-asg"), service.describeAutoScalingGroups(REGION, null).stream()
                .map(AutoScalingGroup::getAutoScalingGroupName).toList());
        assertEquals(1, service.describeAutoScalingInstances(REGION, null).size());
        assertEquals(List.of("k"), service.describeTags(REGION, List.of(), null, null).items().stream()
                .map(AutoScalingService.TagDescription::key).toList());

        service.setInstanceHealth(REGION, "i-live", "Unhealthy", false);
        service.terminateInstanceInAutoScalingGroup(REGION, "i-live", false);
        AsgInstance stored = storage.get(AutoScalingService.asgKey(REGION, "test-asg")).orElseThrow()
                .getInstances().getFirst();
        assertEquals("Unhealthy", stored.getHealthStatus());
        assertEquals("Terminating", stored.getLifecycleState());
    }

    private static final class AutoScalingGroupFixture {
        private static void addInstance(AutoScalingService service, String region, String name, String instanceId,
                String lifecycleState, String launchTemplateId, String launchTemplateVersion) {
            AsgInstance instance = new AsgInstance();
            instance.setInstanceId(instanceId);
            instance.setLifecycleState(lifecycleState);
            instance.setHealthStatus("Healthy");
            instance.setLaunchTemplateId(launchTemplateId);
            instance.setLaunchTemplateVersion(launchTemplateVersion);
            service.describeAutoScalingGroups(region, List.of(name))
                    .getFirst()
                    .getInstances()
                    .add(instance);
        }
    }

    // The AWS provider calls SuspendProcesses/ResumeProcesses unconditionally around ASG
    // creation whenever wait_for_capacity_timeout is non-zero (the default), so an
    // unimplemented SuspendProcesses fails ASG creation outright - found crossing
    // terraform-aws-modules/terraform-aws-eks against floci.
    @Test
    void suspendProcessesRecordsNamedProcessesAndResumeClearsThem() {
        service.suspendProcesses(REGION, "test-asg", List.of("Launch", "Terminate"));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(List.of("Launch", "Terminate"), group.getSuspendedProcesses());

        service.resumeProcesses(REGION, "test-asg", List.of("Launch"));
        group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(List.of("Terminate"), group.getSuspendedProcesses());

        service.resumeProcesses(REGION, "test-asg", List.of());
        group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(List.of(), group.getSuspendedProcesses());
    }

    @Test
    void suspendProcessesWithNoNamesSuspendsEveryScalingProcess() {
        service.suspendProcesses(REGION, "test-asg", List.of());

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertTrue(group.getSuspendedProcesses().contains("Launch"));
        assertTrue(group.getSuspendedProcesses().contains("Terminate"));
        assertTrue(group.getSuspendedProcesses().contains("HealthCheck"));
    }

    @Test
    void attachTrafficSourcesRecordsIdentifierAndTypeAndDetachRemovesIt() {
        service.attachTrafficSources(REGION, "test-asg", List.of(
                new AutoScalingService.TrafficSourceIdentifier("arn:aws:elasticloadbalancing:...:tg/ex", "elbv2")));

        assertEquals(Map.of("arn:aws:elasticloadbalancing:...:tg/ex", "elbv2"),
                service.describeTrafficSources(REGION, "test-asg", null, null, null));

        service.detachTrafficSources(REGION, "test-asg", List.of(
                new AutoScalingService.TrafficSourceIdentifier("arn:aws:elasticloadbalancing:...:tg/ex", null)));

        assertEquals(Map.of(), service.describeTrafficSources(REGION, "test-asg", null, null, null));
    }

    @Test
    void describeTrafficSourcesFiltersByType() {
        service.attachTrafficSources(REGION, "test-asg", List.of(
                new AutoScalingService.TrafficSourceIdentifier("arn:elbv2-source", "elbv2"),
                new AutoScalingService.TrafficSourceIdentifier("arn:lattice-source", "vpc-lattice")));

        assertEquals(Map.of("arn:elbv2-source", "elbv2"),
                service.describeTrafficSources(REGION, "test-asg", "elbv2", null, null));
    }

    /**
     * botocore's examples give a policy's ARN an id of its own before the group's name and its own:
     * {@code scalingPolicy:2233f3d7-6290-403b-b632-93c553560106:autoScalingGroupName/my-auto-scaling-group:}
     * {@code policyName/ScaleIn}, and a scheduled action's the same shape under {@code scheduledActionName}. An update
     * keeps the ARN.
     */
    @Test
    void aPolicyAndAScheduledActionCarryAnIdOfTheirOwnThatAnUpdateKeeps() {
        String policyArn = service.putScalingPolicy(REGION, "test-asg", "scale-out", "SimpleScaling",
                "ChangeInCapacity", 1, 0, null, null).getPolicyArn();
        assertTrue(policyArn.matches("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:"
                + UUID_PATTERN + ":autoScalingGroupName/test-asg:"
                + "policyName/scale-out"), policyArn);
        assertEquals(policyArn, service.putScalingPolicy(REGION, "test-asg", "scale-out", "SimpleScaling",
                "ChangeInCapacity", 2, 0, null, null).getPolicyArn());

        String actionArn = service.putScheduledUpdateGroupAction(REGION, "test-asg", "morning",
                null, null, "0 7 * * 1-5", null, 0, 1, 1).getScheduledActionArn();
        assertTrue(actionArn.matches("arn:aws:autoscaling:us-east-1:000000000000:scheduledUpdateGroupAction:"
                + UUID_PATTERN + ":autoScalingGroupName/test-asg:"
                + "scheduledActionName/morning"), actionArn);
        assertEquals(actionArn, service.putScheduledUpdateGroupAction(REGION, "test-asg", "morning",
                null, null, "0 8 * * 1-5", null, 0, 1, 1).getScheduledActionArn());
    }

    /** A policy or scheduled action stored with an ARN of the earlier format keeps that ARN when it is updated. */
    @Test
    void aPolicyAndAScheduledActionStoredBeforeKeepTheirArnWhenUpdated() {
        String policyArn = "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:test-asg:scale-out";
        ScalingPolicy policy = new ScalingPolicy();
        policy.setPolicyArn(policyArn);
        policy.setPolicyName("scale-out");
        policy.setAutoScalingGroupName("test-asg");
        policy.setRegion(REGION);
        InMemoryStorage<String, ScalingPolicy> policies = new InMemoryStorage<>();
        policies.put(REGION + "::test-asg::scale-out", policy);
        service.policies = new StorageBackedMap<>(policies);

        String actionArn = "arn:aws:autoscaling:us-east-1:000000000000:scheduledUpdateGroupAction:test-asg:morning";
        ScheduledAction action = new ScheduledAction();
        action.setScheduledActionArn(actionArn);
        action.setScheduledActionName("morning");
        action.setAutoScalingGroupName("test-asg");
        action.setRegion(REGION);
        InMemoryStorage<String, ScheduledAction> actions = new InMemoryStorage<>();
        actions.put(REGION + "::test-asg::morning", action);
        service.scheduledActions = new StorageBackedMap<>(actions);

        assertEquals(policyArn, service.putScalingPolicy(REGION, "test-asg", "scale-out", "SimpleScaling",
                "ChangeInCapacity", 2, 0, null, null).getPolicyArn());
        assertEquals(policyArn, policies.get(REGION + "::test-asg::scale-out").orElseThrow().getPolicyArn());
        assertEquals(actionArn, service.putScheduledUpdateGroupAction(REGION, "test-asg", "morning",
                null, null, "0 8 * * 1-5", null, 0, 1, 1).getScheduledActionArn());
        assertEquals(actionArn, actions.get(REGION + "::test-asg::morning").orElseThrow().getScheduledActionArn());
    }

    /**
     * A policy deleted and created again while an update of it is writing it back keeps its new ARN: the update
     * finishes first, and is not written over the new policy with the deleted one's ARN.
     */
    @Test
    void anUpdateWritingAPolicyBackNeverRestoresItOverOneCreatedInItsPlace() throws InterruptedException {
        String deleted = service.putScalingPolicy(REGION, "test-asg", "scale-out", "SimpleScaling",
                "ChangeInCapacity", 1, 0, null, null).getPolicyArn();
        PausedWriteBack writeBack = new PausedWriteBack();
        service.policies = writeBack.pausing(service.policies);

        String created = writeBack.recreatedDuring(() -> service.putScalingPolicy(REGION, "test-asg", "scale-out",
                "SimpleScaling", "ChangeInCapacity", 2, 0, null, null), () -> {
            service.deletePolicy(REGION, "test-asg", "scale-out");
            return service.putScalingPolicy(REGION, "test-asg", "scale-out", "SimpleScaling",
                    "ChangeInCapacity", 3, 0, null, null).getPolicyArn();
        });

        assertNotEquals(deleted, created);
        assertEquals(List.of(created), service.describePolicies(REGION, "test-asg", null).stream()
                .map(ScalingPolicy::getPolicyArn).toList());
    }

    /** As {@link #anUpdateWritingAPolicyBackNeverRestoresItOverOneCreatedInItsPlace}, for a scheduled action. */
    @Test
    void anUpdateWritingAScheduledActionBackNeverRestoresItOverOneCreatedInItsPlace() throws InterruptedException {
        String deleted = service.putScheduledUpdateGroupAction(REGION, "test-asg", "morning",
                null, null, "0 7 * * 1-5", null, 0, 1, 1).getScheduledActionArn();
        PausedWriteBack writeBack = new PausedWriteBack();
        service.scheduledActions = writeBack.pausing(service.scheduledActions);

        String created = writeBack.recreatedDuring(() -> service.putScheduledUpdateGroupAction(REGION, "test-asg",
                "morning", null, null, "0 8 * * 1-5", null, 0, 1, 1), () -> {
            service.deleteScheduledAction(REGION, "test-asg", "morning");
            return service.putScheduledUpdateGroupAction(REGION, "test-asg", "morning",
                    null, null, "0 9 * * 1-5", null, 0, 1, 1).getScheduledActionArn();
        });

        assertNotEquals(deleted, created);
        assertEquals(List.of(created), service.describeScheduledActions(REGION, "test-asg", null).stream()
                .map(ScheduledAction::getScheduledActionArn).toList());
    }

    /**
     * Pauses one update where it writes its record back, runs a delete and a create of the same record meanwhile, and
     * lets the update finish once the other has either finished or is blocked waiting for it.
     */
    private static final class PausedWriteBack {
        private final CountDownLatch paused = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private volatile Thread updater;

        /** {@code map}'s records in a map whose write from the update's thread waits until it is let through. */
        <V> Map<String, V> pausing(Map<String, V> map) {
            return new ConcurrentHashMap<>(map) {
                @Override
                public V put(String key, V value) {
                    if (Thread.currentThread() == updater) {
                        paused.countDown();
                        awaitOrFail(resume);
                    }
                    return super.put(key, value);
                }
            };
        }

        /** Runs {@code update}, paused at its write-back, and {@code recreate} meanwhile; gives what recreate gives. */
        String recreatedDuring(Runnable update, Supplier<String> recreate) throws InterruptedException {
            updater = new Thread(update);
            updater.start();
            awaitOrFail(paused);
            AtomicReference<String> recreated = new AtomicReference<>();
            Thread other = new Thread(() -> recreated.set(recreate.get()));
            other.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (other.isAlive() && other.getState() != Thread.State.BLOCKED) {
                assertTrue(System.nanoTime() < deadline, "the delete and create neither finished nor waited");
                Thread.onSpinWait();
            }
            resume.countDown();
            updater.join(TimeUnit.SECONDS.toMillis(10));
            other.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(updater.isAlive() || other.isAlive(), "the update or the recreate never finished");
            return recreated.get();
        }

        private static void awaitOrFail(CountDownLatch latch) {
            try {
                assertTrue(latch.await(10, TimeUnit.SECONDS), "never reached the write-back");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    @Test
    void legacyTrafficSourceDescriptionKeepsAllAndFilteredResults() {
        service.attachTrafficSources(REGION, "test-asg", List.of(
                new AutoScalingService.TrafficSourceIdentifier("arn:elbv2-source", "elbv2"),
                new AutoScalingService.TrafficSourceIdentifier("arn:lattice-source", "vpc-lattice")));

        assertEquals(Map.of("arn:elbv2-source", "elbv2", "arn:lattice-source", "vpc-lattice"),
                service.describeTrafficSources(REGION, "test-asg", null));
        assertEquals(service.describeTrafficSources(REGION, "test-asg", null),
                service.describeTrafficSources(REGION, "test-asg", ""));
        assertEquals(Map.of("arn:elbv2-source", "elbv2"),
                service.describeTrafficSources(REGION, "test-asg", "elbv2"));
        assertEquals(Map.of(), service.describeTrafficSources(REGION, "test-asg", "unknown"));
        assertThrows(AwsException.class, () -> service.describeTrafficSources(REGION, "missing", null));
    }

    @Test
    void putScheduledUpdateGroupActionRecordsScheduleAndDeleteRemovesIt() {
        service.putScheduledUpdateGroupAction(REGION, "test-asg", "morning",
                null, null, "0 7 * * 1-5", "Europe/Rome", 0, 1, 1);

        List<ScheduledAction> actions = service.describeScheduledActions(REGION, "test-asg", List.of());
        assertEquals(1, actions.size());
        assertEquals("morning", actions.getFirst().getScheduledActionName());
        assertEquals("0 7 * * 1-5", actions.getFirst().getRecurrence());
        assertEquals("Europe/Rome", actions.getFirst().getTimeZone());
        assertEquals(0, actions.getFirst().getMinSize());
        assertEquals(1, actions.getFirst().getMaxSize());
        assertEquals(1, actions.getFirst().getDesiredCapacity());
        assertNotNull(actions.getFirst().getScheduledActionArn());

        service.deleteScheduledAction(REGION, "test-asg", "morning");
        assertEquals(List.of(), service.describeScheduledActions(REGION, "test-asg", List.of()));
    }

    @Test
    void putWarmPoolReplacesConfigurationAndMapsTheClearSentinel() {
        service.putWarmPool(REGION, "test-asg", 2, 1, "Running", true);

        WarmPoolConfiguration pool = service.describeWarmPool(REGION, "test-asg");
        assertEquals(2, pool.getMaxGroupPreparedCapacity());
        assertEquals(1, pool.getMinSize());
        assertEquals("Running", pool.getPoolState());
        assertTrue(pool.isReuseOnScaleIn());

        // A Put that omits fields resets them to the wire model's documented defaults,
        // and -1 is the documented sentinel for clearing MaxGroupPreparedCapacity.
        service.putWarmPool(REGION, "test-asg", -1, null, null, null);
        pool = service.describeWarmPool(REGION, "test-asg");
        assertNull(pool.getMaxGroupPreparedCapacity());
        assertEquals(0, pool.getMinSize());
        assertEquals("Stopped", pool.getPoolState());
        assertFalse(pool.isReuseOnScaleIn());

        service.deleteWarmPool(REGION, "test-asg", false);
        assertNull(service.describeWarmPool(REGION, "test-asg"));
    }

    @Test
    void deleteAutoScalingGroupPreservesHooksAndPoliciesInOtherRegions() {
        String name = "test-asg";
        String otherRegion = "us-west-2";
        service.createAutoScalingGroup(otherRegion, name, null, "lt-original", null, "1", null,
                0, 3, 0, 300, List.of("us-west-2a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        for (String region : List.of(REGION, otherRegion)) {
            service.putLifecycleHook(region, name, region, "autoscaling:EC2_INSTANCE_LAUNCHING",
                    null, null, null, 300, "CONTINUE");
            service.putScalingPolicy(region, name, region, "SimpleScaling", "ChangeInCapacity", 1, 0, null, null);
        }
        service.deleteAutoScalingGroup(REGION, name, true);

        assertAll(
                () -> assertEquals(List.of(otherRegion), service.describeLifecycleHooks(otherRegion, name, List.of())
                        .stream().map(hook -> hook.getLifecycleHookName()).toList(),
                        "Lifecycle hook for the group in us-west-2"),
                () -> assertEquals(1, service.describePolicies(otherRegion, name, List.of()).size(),
                        "Scaling policy for the group in us-west-2"),
                () -> assertTrue(service.describePolicies(REGION, name, List.of()).isEmpty()));
    }

    @Test
    void deleteAutoScalingGroupAlsoRemovesItsScheduledActionsAndWarmPool() {
        service.putScheduledUpdateGroupAction(REGION, "test-asg", "morning",
                null, null, "0 7 * * 1-5", null, 0, 1, 1);
        service.putWarmPool(REGION, "test-asg", null, 1, "Stopped", false);
        service.createAutoScalingGroup("eu-west-1", "test-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("eu-west-1a"), List.of("subnet-12345678"), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        service.putScheduledUpdateGroupAction("eu-west-1", "test-asg", "morning",
                null, null, "0 7 * * 1-5", null, 0, 1, 1);

        service.deleteAutoScalingGroup(REGION, "test-asg", true);

        assertEquals(List.of(), service.describeScheduledActions(REGION, "test-asg", List.of()));
        assertThrows(AwsException.class, () -> service.describeWarmPool(REGION, "test-asg"));
        assertEquals(1, service.describeScheduledActions("eu-west-1", "test-asg", List.of()).size());
    }

    @Test
    void createAutoScalingGroupStoresTheOptionalFieldsAndLeavesUnsetOnesNull() {
        service.createAutoScalingGroup(REGION, "optional-asg", null, null, null, null,
                attributeBasedPolicy(2, 2048),
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields("vcpu", true, 604800, 120));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("optional-asg")).getFirst();

        assertEquals("vcpu", group.getDesiredCapacityType());
        assertEquals(Boolean.TRUE, group.getCapacityRebalance());
        assertEquals(604800, group.getMaxInstanceLifetime());
        assertEquals(120, group.getDefaultInstanceWarmup());
    }

    @Test
    void aFreshAutoScalingGroupCarriesNoInitialiserForTheOptionalFields() {
        AutoScalingGroup group = new AutoScalingGroup();

        assertNull(group.getDesiredCapacityType());
        assertNull(group.getCapacityRebalance());
        assertNull(group.getMaxInstanceLifetime());
        assertNull(group.getDefaultInstanceWarmup());
    }

    @Test
    void createAutoScalingGroupLeavesEveryOptionalFieldNullWhenTheRequestOmitsThem() {
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();

        assertNull(group.getDesiredCapacityType());
        assertNull(group.getCapacityRebalance());
        assertNull(group.getMaxInstanceLifetime());
        assertNull(group.getDefaultInstanceWarmup());
    }

    @Test
    void updateAutoScalingGroupOverwritesOnlyTheOptionalFieldsTheRequestCarries() {
        service.createAutoScalingGroup(REGION, "partial-update-asg", null, null, null, null,
                attributeBasedPolicy(2, 2048),
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields("vcpu", true, 604800, 120));

        service.updateAutoScalingGroup(REGION, "partial-update-asg", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                new AsgOptionalFields(null, null, 86400, null));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("partial-update-asg")).getFirst();

        assertEquals(86400, group.getMaxInstanceLifetime());
        assertEquals("vcpu", group.getDesiredCapacityType());
        assertEquals(Boolean.TRUE, group.getCapacityRebalance());
        assertEquals(120, group.getDefaultInstanceWarmup());
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "3, -, -, 3",
            "-, 1, -, 1",
            "0, 1, -, 1",
            "-, 5, -, 2",
            "3, 4, 4, 4",
    })
    void updateAutoScalingGroupMovesTheDesiredCapacityToALimitThatItDoesNotKeep(
            Integer minSize, Integer maxSize, Integer desiredCapacity, int expected) {
        service.createAutoScalingGroup(REGION, "limits-asg", null, "lt-original", null, "1", null,
                0, 4, 2, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), null);

        service.updateAutoScalingGroup(REGION, "limits-asg", null, null, null, null, null,
                minSize, maxSize, desiredCapacity, null, null, null, null, null, null, null);

        assertEquals(expected, service.describeAutoScalingGroups(REGION, List.of("limits-asg")).getFirst()
                .getDesiredCapacity());
    }

    @Test
    void updateAutoScalingGroupClearsDefaultInstanceWarmupOnTheRemovalSentinel() {
        service.createAutoScalingGroup(REGION, "warmup-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields(null, null, null, 300));

        service.updateAutoScalingGroup(REGION, "warmup-asg", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                new AsgOptionalFields(null, null, null, -1));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("warmup-asg")).getFirst();

        assertNull(group.getDefaultInstanceWarmup());
    }

    @Test
    void createAutoScalingGroupRejectsAnUnknownDesiredCapacityType() {
        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "bad-capacity-type-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields("gpu", null, null, null)));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.INVALID_DESIRED_CAPACITY_TYPE_MESSAGE, error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void createAutoScalingGroupRejectsAMaxInstanceLifetimeUnderOneDayButAcceptsZero() {
        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "short-lifetime-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields(null, null, 3600, null)));

        assertEquals(AutoScalingService.INVALID_MAX_INSTANCE_LIFETIME_MESSAGE, error.getMessage());

        service.createAutoScalingGroup(REGION, "unbounded-lifetime-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields(null, null, 0, null));

        assertEquals(0, service.describeAutoScalingGroups(REGION, List.of("unbounded-lifetime-asg"))
                .getFirst().getMaxInstanceLifetime());
    }

    @Test
    void createAutoScalingGroupRejectsADefaultInstanceWarmupBelowTheRemovalSentinel() {
        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "bad-warmup-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields(null, null, null, -2)));

        assertEquals(AutoScalingService.INVALID_DEFAULT_INSTANCE_WARMUP_MESSAGE, error.getMessage());
    }

    @Test
    void createAutoScalingGroupRejectsAnOverrideSettingBothInstanceTypeAndInstanceRequirements() {
        MixedInstancesPolicy.InstanceRequirements requirements = new MixedInstancesPolicy.InstanceRequirements();
        MixedInstancesPolicy.IntRange vCpuCount = new MixedInstancesPolicy.IntRange();
        vCpuCount.setMin(2);
        requirements.setVCpuCount(vCpuCount);
        MixedInstancesPolicy.LaunchTemplateOverride override = new MixedInstancesPolicy.LaunchTemplateOverride();
        override.setInstanceType("m6i.large");
        override.setInstanceRequirements(requirements);
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                new MixedInstancesPolicy.LaunchTemplateSpecification();
        specification.setLaunchTemplateId("lt-original");
        MixedInstancesPolicy.LaunchTemplate launchTemplate = new MixedInstancesPolicy.LaunchTemplate();
        launchTemplate.setLaunchTemplateSpecification(specification);
        launchTemplate.setOverrides(List.of(override));
        MixedInstancesPolicy policy = new MixedInstancesPolicy();
        policy.setLaunchTemplate(launchTemplate);

        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "conflicting-override-asg", null, null, null, null, policy,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none()));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.INSTANCE_REQUIREMENTS_AND_INSTANCE_TYPE_MESSAGE, error.getMessage());
    }

    @Test
    void createAutoScalingGroupRejectsVcpuDesiredCapacityTypeWhenInstanceTypesAreNamed() {
        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "fixed-type-vcpu-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields("vcpu", null, null, null)));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.DESIRED_CAPACITY_TYPE_NEEDS_INSTANCE_REQUIREMENTS_MESSAGE,
                error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void createAutoScalingGroupRejectsMemoryMibDesiredCapacityTypeForOverridesNamingInstanceTypes() {
        MixedInstancesPolicy.LaunchTemplateOverride override = new MixedInstancesPolicy.LaunchTemplateOverride();
        override.setInstanceType("m6i.large");

        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "named-override-memory-asg", null, null, null, null, policyWithOverrides(List.of(override)),
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields("memory-mib", null, null, null)));

        assertEquals(AutoScalingService.DESIRED_CAPACITY_TYPE_NEEDS_INSTANCE_REQUIREMENTS_MESSAGE,
                error.getMessage());
    }

    @Test
    void createAutoScalingGroupAcceptsUnitsDesiredCapacityTypeWithoutInstanceRequirements() {
        service.createAutoScalingGroup(REGION, "units-asg", null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields("units", null, null, null));

        assertEquals("units", service.describeAutoScalingGroups(REGION, List.of("units-asg"))
                .getFirst().getDesiredCapacityType());
    }

    @Test
    void updateAutoScalingGroupRejectsVcpuDesiredCapacityTypeWhenInstanceTypesAreNamed() {
        AwsException error = assertThrows(AwsException.class, () -> service.updateAutoScalingGroup(REGION,
                "test-asg", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                new AsgOptionalFields("vcpu", null, null, null)));

        assertEquals(AutoScalingService.DESIRED_CAPACITY_TYPE_NEEDS_INSTANCE_REQUIREMENTS_MESSAGE,
                error.getMessage());
        assertNull(service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst().getDesiredCapacityType());
    }

    @Test
    void updateAutoScalingGroupAcceptsVcpuWhenTheSameRequestSuppliesInstanceRequirements() {
        service.updateAutoScalingGroup(REGION, "test-asg", null, null, null, null,
                attributeBasedPolicy(4, 8192),
                null, null, null, null, null, null, null, null, null,
                new AsgOptionalFields("vcpu", null, null, null));

        assertEquals("vcpu", service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst().getDesiredCapacityType());
    }

    @Test
    void updateAutoScalingGroupRejectsDroppingInstanceRequirementsWhileVcpuStaysInEffect() {
        service.createAutoScalingGroup(REGION, "drop-requirements-asg", null, null, null, null,
                attributeBasedPolicy(2, 2048),
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(),
                new AsgOptionalFields("vcpu", null, null, null));

        AwsException error = assertThrows(AwsException.class, () -> service.updateAutoScalingGroup(REGION,
                "drop-requirements-asg", null, "lt-replacement", null, "1", null,
                null, null, null, null, null, null, null, null, null,
                AsgOptionalFields.none()));

        assertEquals(AutoScalingService.DESIRED_CAPACITY_TYPE_NEEDS_INSTANCE_REQUIREMENTS_MESSAGE,
                error.getMessage());
    }

    @Test
    void createAutoScalingGroupRejectsAnOverrideMissingMemoryMiB() {
        MixedInstancesPolicy.InstanceRequirements requirements = new MixedInstancesPolicy.InstanceRequirements();
        requirements.setVCpuCount(intRange(2));
        MixedInstancesPolicy.LaunchTemplateOverride override = new MixedInstancesPolicy.LaunchTemplateOverride();
        override.setInstanceRequirements(requirements);

        AwsException error = assertThrows(AwsException.class, () -> service.createAutoScalingGroup(REGION,
                "partial-requirements-asg", null, null, null, null, policyWithOverrides(List.of(override)),
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none()));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(AutoScalingService.INSTANCE_REQUIREMENTS_MISSING_RANGES_MESSAGE, error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void updateAutoScalingGroupRejectsAnOverrideMissingVCpuCount() {
        MixedInstancesPolicy.InstanceRequirements requirements = new MixedInstancesPolicy.InstanceRequirements();
        requirements.setMemoryMiB(intRange(2048));
        MixedInstancesPolicy.LaunchTemplateOverride override = new MixedInstancesPolicy.LaunchTemplateOverride();
        override.setInstanceRequirements(requirements);

        AwsException error = assertThrows(AwsException.class, () -> service.updateAutoScalingGroup(REGION,
                "test-asg", null, null, null, null, policyWithOverrides(List.of(override)),
                null, null, null, null, null, null, null, null, null, AsgOptionalFields.none()));

        assertEquals(AutoScalingService.INSTANCE_REQUIREMENTS_MISSING_RANGES_MESSAGE, error.getMessage());
    }

    @Test
    void createAndUpdateCarryTheOptionalStructuresAndUpdateLeavesUnsetOnesAlone() {
        CapacityReservationSpecification reservation = new CapacityReservationSpecification();
        reservation.setCapacityReservationPreference("capacity-reservations-first");
        reservation.setCapacityReservationResourceGroupArns(List.of("arn:aws:resource-groups:us-east-1:000000000000:group/cr"));
        createWithStructures("structures-asg", new AsgOptionalFields(null, null, null, null,
                "role-arn", new InstanceMaintenancePolicy(90, 120),
                new AvailabilityZoneDistribution("balanced-only"), reservation));

        service.updateAutoScalingGroup(REGION, "structures-asg", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                new AsgOptionalFields(null, null, null, null, "other-role-arn", null, null, null));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("structures-asg")).getFirst();
        assertEquals("other-role-arn", group.getServiceLinkedRoleArn());
        assertEquals(90, group.getInstanceMaintenancePolicy().getMinHealthyPercentage());
        assertEquals(120, group.getInstanceMaintenancePolicy().getMaxHealthyPercentage());
        assertEquals("balanced-only", group.getAvailabilityZoneDistribution().getCapacityDistributionStrategy());
        assertEquals("capacity-reservations-first",
                group.getCapacityReservationSpecification().getCapacityReservationPreference());
    }

    @Test
    void instanceMaintenancePolicyRemovalSentinelClearsTheStoredPolicy() {
        createWithStructures("maintenance-asg", new AsgOptionalFields(null, null, null, null,
                null, new InstanceMaintenancePolicy(100, 110), null, null));

        service.updateAutoScalingGroup(REGION, "maintenance-asg", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                new AsgOptionalFields(null, null, null, null, null,
                        new InstanceMaintenancePolicy(-1, -1), null, null));

        assertNull(service.describeAutoScalingGroups(REGION, List.of("maintenance-asg"))
                .getFirst().getInstanceMaintenancePolicy());
    }

    @Test
    void instanceMaintenancePolicyEnforcesTheModelBounds() {
        assertMaintenancePolicyRejected(null, 110, AutoScalingService.INSTANCE_MAINTENANCE_POLICY_BOTH_REQUIRED_MESSAGE);
        assertMaintenancePolicyRejected(-1, 110, AutoScalingService.INSTANCE_MAINTENANCE_POLICY_PARTIAL_CLEAR_MESSAGE);
        assertMaintenancePolicyRejected(101, 150, AutoScalingService.INVALID_MIN_HEALTHY_PERCENTAGE_MESSAGE);
        assertMaintenancePolicyRejected(50, 99, AutoScalingService.INVALID_MAX_HEALTHY_PERCENTAGE_MESSAGE);
        assertMaintenancePolicyRejected(50, 201, AutoScalingService.INVALID_MAX_HEALTHY_PERCENTAGE_MESSAGE);
        assertMaintenancePolicyRejected(0, 101, AutoScalingService.INSTANCE_MAINTENANCE_POLICY_RANGE_MESSAGE);

        createWithStructures("maintenance-bounds-asg", new AsgOptionalFields(null, null, null, null,
                null, new InstanceMaintenancePolicy(0, 100), null, null));
        assertEquals(0, service.describeAutoScalingGroups(REGION, List.of("maintenance-bounds-asg"))
                .getFirst().getInstanceMaintenancePolicy().getMinHealthyPercentage());
    }

    @Test
    void capacityStructuresRejectValuesOutsideTheirEnums() {
        AwsException strategy = assertThrows(AwsException.class, () -> createWithStructures("bad-strategy-asg",
                new AsgOptionalFields(null, null, null, null, null, null,
                        new AvailabilityZoneDistribution("round-robin"), null)));
        assertEquals(AutoScalingService.INVALID_CAPACITY_DISTRIBUTION_STRATEGY_MESSAGE, strategy.getMessage());

        CapacityReservationSpecification badPreference = new CapacityReservationSpecification();
        badPreference.setCapacityReservationPreference("open");
        AwsException preference = assertThrows(AwsException.class, () -> createWithStructures("bad-preference-asg",
                new AsgOptionalFields(null, null, null, null, null, null, null, badPreference)));
        assertEquals(AutoScalingService.INVALID_CAPACITY_RESERVATION_PREFERENCE_MESSAGE, preference.getMessage());
    }

    @Test
    void capacityReservationPreferenceNoneRejectsATarget() {
        CapacityReservationSpecification specification = new CapacityReservationSpecification();
        specification.setCapacityReservationPreference("none");
        specification.setCapacityReservationIds(List.of("cr-0123456789abcdef0"));

        AwsException error = assertThrows(AwsException.class, () -> createWithStructures("none-target-asg",
                new AsgOptionalFields(null, null, null, null, null, null, null, specification)));

        assertEquals(AutoScalingService.CAPACITY_RESERVATION_TARGET_WITH_NONE_MESSAGE, error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ids", "groups", "mixed"})
    void capacityReservationRejectsMultipleTargetsBeforeCreateOrUpdate(String kind) {
        CapacityReservationSpecification specification = new CapacityReservationSpecification();
        specification.setCapacityReservationPreference("capacity-reservations-only");
        if ("ids".equals(kind)) {
            specification.setCapacityReservationIds(List.of("cr-one", "cr-two"));
        } else if ("groups".equals(kind)) {
            specification.setCapacityReservationResourceGroupArns(List.of("group-one", "group-two"));
        } else {
            specification.setCapacityReservationIds(List.of("cr-one"));
            specification.setCapacityReservationResourceGroupArns(List.of("group-one"));
        }
        AsgOptionalFields options = new AsgOptionalFields(null, null, null, null, null, null, null, specification);
        AwsException create = assertThrows(AwsException.class, () -> createWithStructures("multi-target", options));
        assertEquals("ValidationError", create.getErrorCode());
        String expected = "mixed".equals(kind) ? AutoScalingService.MIXED_CAPACITY_RESERVATION_TARGETS_MESSAGE
                : AutoScalingService.MULTIPLE_CAPACITY_RESERVATION_TARGETS_MESSAGE;
        assertEquals(expected, create.getMessage());
        assertTrue(service.describeAutoScalingGroups(REGION, List.of("multi-target")).isEmpty());
        AutoScalingGroup before = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        int desired = before.getDesiredCapacity();
        AwsException update = assertThrows(AwsException.class, () -> service.updateAutoScalingGroup(REGION,
                "test-asg", null, null, null, null, null, null, null, 2, null, null, null, null, null, null, options));
        assertEquals("ValidationError", update.getErrorCode());
        assertEquals(expected, update.getMessage());
        AutoScalingGroup after = service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst();
        assertEquals(desired, after.getDesiredCapacity());
        assertNull(after.getCapacityReservationSpecification());
    }

    @Test
    void capacityReservationTargetMembersFollowTheirModelShapes() {
        CapacityReservationSpecification badId = new CapacityReservationSpecification();
        badId.setCapacityReservationPreference("capacity-reservations-only");
        badId.setCapacityReservationIds(List.of("cr 0123"));
        AwsException idError = assertThrows(AwsException.class, () -> createWithStructures("bad-id-asg",
                new AsgOptionalFields(null, null, null, null, null, null, null, badId)));
        assertEquals("ValidationError", idError.getErrorCode());

        CapacityReservationSpecification longId = new CapacityReservationSpecification();
        longId.setCapacityReservationPreference("capacity-reservations-only");
        longId.setCapacityReservationIds(List.of("c".repeat(256)));
        assertThrows(AwsException.class, () -> createWithStructures("long-id-asg",
                new AsgOptionalFields(null, null, null, null, null, null, null, longId)));

        CapacityReservationSpecification longArn = new CapacityReservationSpecification();
        longArn.setCapacityReservationPreference("capacity-reservations-only");
        longArn.setCapacityReservationResourceGroupArns(List.of("a".repeat(1601)));
        assertThrows(AwsException.class, () -> createWithStructures("long-arn-asg",
                new AsgOptionalFields(null, null, null, null, null, null, null, longArn)));
    }

    @Test
    void serviceLinkedRoleArnMustBeOneTo1600Characters() {
        AwsException empty = assertThrows(AwsException.class, () -> createWithStructures("empty-role-asg",
                new AsgOptionalFields(null, null, null, null, "", null, null, null)));
        assertEquals(AutoScalingService.INVALID_SERVICE_LINKED_ROLE_ARN_MESSAGE, empty.getMessage());

        AwsException tooLong = assertThrows(AwsException.class, () -> createWithStructures("long-role-asg",
                new AsgOptionalFields(null, null, null, null, "a".repeat(1601), null, null, null)));
        assertEquals(AutoScalingService.INVALID_SERVICE_LINKED_ROLE_ARN_MESSAGE, tooLong.getMessage());
    }

    @Test
    void weightedCapacityMustBeOneTo999AndSetOnEveryOverrideOrNone() {
        AwsException outOfRange = assertThrows(AwsException.class, () -> createWithStructures("weight-range-asg",
                AsgOptionalFields.none(), weightedPolicy("0", "2")));
        assertEquals(AutoScalingService.INVALID_WEIGHTED_CAPACITY_MESSAGE, outOfRange.getMessage());

        AwsException notANumber = assertThrows(AwsException.class, () -> createWithStructures("weight-text-asg",
                AsgOptionalFields.none(), weightedPolicy("two", "2")));
        assertEquals(AutoScalingService.INVALID_WEIGHTED_CAPACITY_MESSAGE, notANumber.getMessage());

        AwsException tooLong = assertThrows(AwsException.class, () -> createWithStructures("weight-long-asg",
                AsgOptionalFields.none(), weightedPolicy("0".repeat(32) + "1", "2")));
        assertEquals(AutoScalingService.INVALID_WEIGHTED_CAPACITY_MESSAGE, tooLong.getMessage());

        AwsException partial = assertThrows(AwsException.class, () -> createWithStructures("weight-partial-asg",
                AsgOptionalFields.none(), weightedPolicy("2", null)));
        assertEquals(AutoScalingService.PARTIAL_WEIGHTED_CAPACITY_MESSAGE, partial.getMessage());

        createWithStructures("weight-ok-asg", AsgOptionalFields.none(), weightedPolicy("1", "999"));
        assertEquals("999", service.describeAutoScalingGroups(REGION, List.of("weight-ok-asg")).getFirst()
                .getMixedInstancesPolicy().getLaunchTemplate().getOverrides().get(1).getWeightedCapacity());
    }

    @Test
    void enableAndDisableMetricsCollectionMaintainEnabledMetrics() {
        service.enableMetricsCollection(REGION, "test-asg", List.of("GroupMinSize", "GroupMaxSize"), "1Minute");
        service.enableMetricsCollection(REGION, "test-asg", List.of("GroupMaxSize", "GroupTotalInstances"), "1Minute");
        assertEquals(List.of("GroupMinSize", "GroupMaxSize", "GroupTotalInstances"), enabledMetrics());

        service.disableMetricsCollection(REGION, "test-asg", List.of("GroupMaxSize"));
        assertEquals(List.of("GroupMinSize", "GroupTotalInstances"), enabledMetrics());

        service.disableMetricsCollection(REGION, "test-asg", List.of());
        assertEquals(List.of(), enabledMetrics());

        service.enableMetricsCollection(REGION, "test-asg", List.of(), "1Minute");
        assertEquals(AutoScalingService.GROUP_METRICS, enabledMetrics());
    }

    @Test
    void enableMetricsCollectionRequiresOneMinuteGranularityAndKnownMetrics() {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.enableMetricsCollection(REGION, "test-asg", List.of(), null));
        assertEquals(AutoScalingService.MISSING_GRANULARITY_MESSAGE, missing.getMessage());

        AwsException wrong = assertThrows(AwsException.class,
                () -> service.enableMetricsCollection(REGION, "test-asg", List.of(), "5Minute"));
        assertEquals(AutoScalingService.INVALID_GRANULARITY_MESSAGE, wrong.getMessage());

        AwsException unknown = assertThrows(AwsException.class,
                () -> service.enableMetricsCollection(REGION, "test-asg", List.of("CPUUtilization"), "1Minute"));
        assertEquals("ValidationError", unknown.getErrorCode());
        assertEquals(List.of(), enabledMetrics());
    }

    @Test
    void createStoresTheSettingsADescribeReturns() {
        createWithStructures("settings-asg", settings("spread-1", true, "none", "ctx-a",
                new AvailabilityZoneImpairmentPolicy(true, "IgnoreUnhealthy"),
                new InstanceLifecyclePolicy("terminate"), null));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("settings-asg")).getFirst();
        assertEquals("spread-1", group.getPlacementGroup());
        assertEquals(Boolean.TRUE, group.getNewInstancesProtectedFromScaleIn());
        assertEquals("none", group.getDeletionProtection());
        assertEquals("ctx-a", group.getContext());
        assertEquals(Boolean.TRUE, group.getAvailabilityZoneImpairmentPolicy().getZonalShiftEnabled());
        assertEquals("IgnoreUnhealthy",
                group.getAvailabilityZoneImpairmentPolicy().getImpairedZoneHealthCheckBehavior());
        assertEquals("terminate", group.getInstanceLifecyclePolicy().getTerminateHookAbandon());
    }

    @Test
    void createWithoutTheSettingsLeavesThemUnset() {
        createWithStructures("plain-asg", AsgOptionalFields.none());

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("plain-asg")).getFirst();
        assertNull(group.getPlacementGroup());
        assertNull(group.getNewInstancesProtectedFromScaleIn());
        assertNull(group.getDeletionProtection());
        assertNull(group.getContext());
        assertNull(group.getAvailabilityZoneIds());
        assertNull(group.getAvailabilityZoneImpairmentPolicy());
        assertNull(group.getInstanceLifecyclePolicy());
    }

    @Test
    void availabilityZoneIdsJoinTheZonesTheirIdsNameAndAnUnmodelledIdIsRejected() {
        createWithStructures("zone-id-asg", settings(null, null, null, null, null, null, List.of("use1-az2")));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("zone-id-asg")).getFirst();
        assertEquals(List.of("us-east-1a", "us-east-1b"), group.getAvailabilityZones());
        assertEquals(List.of("use1-az2"), group.getAvailabilityZoneIds());

        for (String zoneId : List.of("euw1-az1", "use1-az99", "not-a-zone-id")) {
            AwsException error = assertThrows(AwsException.class, () -> createWithStructures("bad-zone-id-asg",
                    settings(null, null, null, null, null, null, List.of(zoneId))));
            assertEquals("ValidationError", error.getErrorCode());
            assertEquals("Invalid availability zone ID: '" + zoneId + "'.", error.getMessage());
        }
        assertEquals(List.of(), service.describeAutoScalingGroups(REGION, List.of("bad-zone-id-asg")));
    }

    @Test
    void createRejectsAnUnknownDeletionProtectionImpairmentBehaviorOrHookAbandon() {
        AwsException protection = assertThrows(AwsException.class, () -> createWithStructures("bad-protection-asg",
                settings(null, null, "always", null, null, null, null)));
        assertEquals(AutoScalingService.INVALID_DELETION_PROTECTION_MESSAGE, protection.getMessage());

        AwsException behavior = assertThrows(AwsException.class, () -> createWithStructures("bad-behavior-asg",
                settings(null, null, null, null, new AvailabilityZoneImpairmentPolicy(true, "Ignore"), null, null)));
        assertEquals(AutoScalingService.INVALID_IMPAIRED_ZONE_HEALTH_CHECK_BEHAVIOR_MESSAGE, behavior.getMessage());

        AwsException abandon = assertThrows(AwsException.class, () -> createWithStructures("bad-abandon-asg",
                settings(null, null, null, null, null, new InstanceLifecyclePolicy("keep"), null)));
        assertEquals(AutoScalingService.INVALID_TERMINATE_HOOK_ABANDON_MESSAGE, abandon.getMessage());

        assertEquals(List.of(), service.describeAutoScalingGroups(REGION,
                List.of("bad-protection-asg", "bad-behavior-asg", "bad-abandon-asg")));
    }

    @Test
    void updateChangesTheSettingsItCarriesAndLeavesTheOthersAlone() {
        createWithStructures("update-settings-asg", settings("spread-1", true, "none", "ctx-a", null, null, null));

        service.updateAutoScalingGroup(REGION, "update-settings-asg", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                settings(null, false, "prevent-force-deletion", "ctx-b", null, null, null));

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("update-settings-asg")).getFirst();
        assertEquals("spread-1", group.getPlacementGroup());
        assertEquals(Boolean.FALSE, group.getNewInstancesProtectedFromScaleIn());
        assertEquals("prevent-force-deletion", group.getDeletionProtection());
        assertEquals("ctx-b", group.getContext());
    }

    @Test
    void preventAllDeletionRefusesEveryDeleteUntilTheGroupIsUpdatedToNone() {
        createWithStructures("protected-asg", settings(null, null, "prevent-all-deletion", null, null, null, null));

        for (boolean force : List.of(false, true)) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.deleteAutoScalingGroup(REGION, "protected-asg", force));
            assertEquals("ValidationError", refused.getErrorCode());
        }
        assertEquals(1, service.describeAutoScalingGroups(REGION, List.of("protected-asg")).size());

        service.updateAutoScalingGroup(REGION, "protected-asg", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                settings(null, null, "none", null, null, null, null));
        service.deleteAutoScalingGroup(REGION, "protected-asg", true);

        assertEquals(List.of(), service.describeAutoScalingGroups(REGION, List.of("protected-asg")));
    }

    @Test
    void preventForceDeletionRefusesOnlyAForcedDelete() {
        createWithStructures("force-protected-asg",
                settings(null, null, "prevent-force-deletion", null, null, null, null));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.deleteAutoScalingGroup(REGION, "force-protected-asg", true));
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(1, service.describeAutoScalingGroups(REGION, List.of("force-protected-asg")).size());

        service.deleteAutoScalingGroup(REGION, "force-protected-asg", false);

        assertEquals(List.of(), service.describeAutoScalingGroups(REGION, List.of("force-protected-asg")));
    }

    private static AsgOptionalFields settings(String placementGroup, Boolean newInstancesProtected,
                                              String deletionProtection, String context,
                                              AvailabilityZoneImpairmentPolicy impairmentPolicy,
                                              InstanceLifecyclePolicy lifecyclePolicy, List<String> zoneIds) {
        return new AsgOptionalFields(null, null, null, null, null, null, null, null, placementGroup,
                newInstancesProtected, deletionProtection, context, zoneIds, impairmentPolicy, lifecyclePolicy);
    }

    private List<String> enabledMetrics() {
        return service.describeAutoScalingGroups(REGION, List.of("test-asg")).getFirst().getEnabledMetrics();
    }

    private void assertMaintenancePolicyRejected(Integer min, Integer max, String message) {
        AwsException error = assertThrows(AwsException.class, () -> createWithStructures("maintenance-bad-asg",
                new AsgOptionalFields(null, null, null, null, null,
                        new InstanceMaintenancePolicy(min, max), null, null)));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(message, error.getMessage());
    }

    private void createWithStructures(String name, AsgOptionalFields optionalFields) {
        service.createAutoScalingGroup(REGION, name, null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), optionalFields);
    }

    private void createWithStructures(String name, AsgOptionalFields optionalFields, MixedInstancesPolicy policy) {
        service.createAutoScalingGroup(REGION, name, null, null, null, null, policy,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), optionalFields);
    }

    private static MixedInstancesPolicy weightedPolicy(String firstWeight, String secondWeight) {
        MixedInstancesPolicy.LaunchTemplateOverride first = new MixedInstancesPolicy.LaunchTemplateOverride();
        first.setInstanceType("t3.micro");
        first.setWeightedCapacity(firstWeight);
        MixedInstancesPolicy.LaunchTemplateOverride second = new MixedInstancesPolicy.LaunchTemplateOverride();
        second.setInstanceType("t3.small");
        second.setWeightedCapacity(secondWeight);
        return policyWithOverrides(List.of(first, second));
    }

    private static MixedInstancesPolicy attributeBasedPolicy(int minVCpuCount, int minMemoryMiB) {
        MixedInstancesPolicy.InstanceRequirements requirements = new MixedInstancesPolicy.InstanceRequirements();
        requirements.setVCpuCount(intRange(minVCpuCount));
        requirements.setMemoryMiB(intRange(minMemoryMiB));
        MixedInstancesPolicy.LaunchTemplateOverride override = new MixedInstancesPolicy.LaunchTemplateOverride();
        override.setInstanceRequirements(requirements);
        return policyWithOverrides(List.of(override));
    }

    private static MixedInstancesPolicy policyWithOverrides(
            List<MixedInstancesPolicy.LaunchTemplateOverride> overrides) {
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                new MixedInstancesPolicy.LaunchTemplateSpecification();
        specification.setLaunchTemplateId("lt-original");
        MixedInstancesPolicy.LaunchTemplate launchTemplate = new MixedInstancesPolicy.LaunchTemplate();
        launchTemplate.setLaunchTemplateSpecification(specification);
        launchTemplate.setOverrides(overrides);
        MixedInstancesPolicy policy = new MixedInstancesPolicy();
        policy.setLaunchTemplate(launchTemplate);
        return policy;
    }

    private static MixedInstancesPolicy.IntRange intRange(int min) {
        MixedInstancesPolicy.IntRange range = new MixedInstancesPolicy.IntRange();
        range.setMin(min);
        return range;
    }

    @Test
    void attachCountsARepeatedInstanceOnce() {
        service.ec2Service = mock(Ec2Service.class);
        stubRunningAttachments("i-repeated");

        service.attachInstances(REGION, "test-asg", List.of("i-repeated", "i-repeated"));

        verify(service.ec2Service).createSystemTags(eq(REGION), eq(List.of("i-repeated")), anyList());
        assertEquals(List.of("i-repeated"), service.describeAutoScalingGroups(REGION, List.of("test-asg"))
                .getFirst().getInstances().stream().map(AsgInstance::getInstanceId).toList());
    }

}
