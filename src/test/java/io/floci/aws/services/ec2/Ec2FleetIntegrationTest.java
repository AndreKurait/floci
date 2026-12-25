package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.MutableClock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.ActiveInstance;
import software.amazon.awssdk.services.ec2.model.CreateFleetRequest;
import software.amazon.awssdk.services.ec2.model.DeleteFleetErrorItem;
import software.amazon.awssdk.services.ec2.model.DeleteFleetsResponse;
import software.amazon.awssdk.services.ec2.model.DescribeFleetHistoryResponse;
import software.amazon.awssdk.services.ec2.model.DescribeFleetsInstances;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.FleetData;
import software.amazon.awssdk.services.ec2.model.FleetLaunchTemplateOverridesRequest;
import software.amazon.awssdk.services.ec2.model.FleetStateCode;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceLifecycleType;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateTagSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fleets of the types {@code maintain} and {@code request}, and the operations that find, change and delete a fleet. */
@QuarkusTest
class Ec2FleetIntegrationTest {

    private static final String ACCOUNT = "555566668137";
    private static final String IMAGE = "ami-12345678";
    /** Two sweeps, and room for a busy machine. */
    private static final Duration SWEPT = Duration.ofSeconds(40);

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    MutableClock clock;

    private Ec2Client ec2;
    private String template;

    @BeforeEach
    void template() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        template = ec2.createLaunchTemplate(r -> r.launchTemplateName("fleet-" + UUID.randomUUID())
                .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro").tagSpecifications(tags -> tags
                        .resourceType("instance").tags(tag("from", "template"))))).launchTemplate().launchTemplateId();
    }

    @AfterEach
    void cleanUp() {
        try (Ec2Client client = ec2) {
            List<String> fleets = client.describeFleets(all -> { }).fleets().stream().map(FleetData::fleetId).toList();
            if (!fleets.isEmpty()) {
                client.deleteFleets(r -> r.fleetIds(fleets).terminateInstances(true));
            }
            client.deleteLaunchTemplate(r -> r.launchTemplateId(template));
        }
    }

    @Test
    void aFleetMaintainsItsSpotCapacityUntilItIsDeleted() {
        // Without a type, AWS makes one of type maintain.
        String fleet = create(null, r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(3)
                        .onDemandTargetCapacity(1).defaultTargetCapacityType("spot"))
                .spotOptions(o -> o.allocationStrategy("diversified").maintenanceStrategies(m -> m
                        .capacityRebalance(c -> c.replacementStrategy("launch"))))
                .tagSpecifications(tags -> tags.resourceType("fleet").tags(tag("team", "blue"))));
        FleetData made = awaitFulfilled(fleet, 3);
        assertEquals("maintain", made.typeAsString());
        assertEquals("fulfilled", made.activityStatusAsString());
        assertEquals("termination", made.excessCapacityTerminationPolicyAsString());
        assertEquals(1, made.fulfilledOnDemandCapacity());
        assertEquals(1, made.targetCapacitySpecification().onDemandTargetCapacity());
        assertEquals(2, made.targetCapacitySpecification().spotTargetCapacity());
        assertEquals("diversified", made.spotOptions().allocationStrategyAsString());
        assertEquals("launch", made.spotOptions().maintenanceStrategies().capacityRebalance()
                .replacementStrategyAsString());
        assertEquals("lowestPrice", made.onDemandOptions().allocationStrategyAsString());
        assertEquals(List.of(tag("team", "blue")), made.tags());
        assertEquals(template, made.launchTemplateConfigs().getFirst().launchTemplateSpecification()
                .launchTemplateId());
        assertFalse(made.hasInstances());

        List<Instance> instances = instances(fleet);
        assertEquals(2, instances.stream().filter(Ec2FleetIntegrationTest::spot).count());
        assertTrue(instances.stream().allMatch(instance -> instance.tags().contains(tag("from", "template"))));

        // A Spot Instance that ends is replaced, an On-Demand Instance is not.
        Instance spot = instances.stream().filter(Ec2FleetIntegrationTest::spot).findFirst().orElseThrow();
        Instance onDemand = instances.stream().filter(instance -> !spot(instance)).findFirst().orElseThrow();
        ec2.terminateInstances(r -> r.instanceIds(spot.instanceId(), onDemand.instanceId()));
        await().atMost(SWEPT).untilAsserted(() -> {
            List<Instance> now = instances(fleet);
            assertEquals(2, now.size());
            assertTrue(now.stream().allMatch(Ec2FleetIntegrationTest::spot));
            assertFalse(now.contains(spot));
        });
        assertEquals(0, describe(fleet).fulfilledOnDemandCapacity());

        ec2.modifyFleet(r -> r.fleetId(fleet).targetCapacitySpecification(t -> t.totalTargetCapacity(2)));
        FleetData smaller = awaitFulfilled(fleet, 1);
        assertEquals(1, smaller.targetCapacitySpecification().onDemandTargetCapacity());
        ec2.modifyFleet(r -> r.fleetId(fleet).excessCapacityTerminationPolicy("no-termination")
                .targetCapacitySpecification(t -> t.totalTargetCapacity(1)));
        await().atMost(SWEPT).until(() -> describe(fleet).fleetState() == FleetStateCode.ACTIVE);
        assertEquals(1, instances(fleet).size());
        assertEquals(0, describe(fleet).targetCapacitySpecification().spotTargetCapacity());

        List<String> left = instances(fleet).stream().map(Instance::instanceId).toList();
        DeleteFleetsResponse deleted = ec2.deleteFleets(r -> r.fleetIds(fleet).terminateInstances(true));
        assertEquals("deleted_terminating", deleted.successfulFleetDeletions().getFirst().currentFleetStateAsString());
        assertEquals("active", deleted.successfulFleetDeletions().getFirst().previousFleetStateAsString());
        await().atMost(SWEPT).until(() -> describe(fleet).fleetState() == FleetStateCode.DELETED);
        assertTrue(states(left).stream().allMatch(InstanceStateName.TERMINATED::equals));
        assertEquals("fleetNotInDeletableState", refusedDeletion(fleet, true).error().codeAsString());
        assertEquals("IncorrectState", code(() -> ec2.modifyFleet(r -> r.fleetId(fleet)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(1)))));

        DescribeFleetHistoryResponse history = ec2.describeFleetHistory(r -> r.fleetId(fleet).startTime(Instant.EPOCH));
        List<String> events = history.historyRecords().stream()
                .map(event -> event.eventInformation().eventSubType()).toList();
        assertEquals(List.of("submitted", "active", "launched", "launched", "launched"), events.subList(0, 5));
        assertTrue(events.containsAll(Set.of("terminated", "modify_in_progress", "modify_succeeded")));
        assertEquals("deleted", events.getLast());
        assertTrue(ec2.describeFleetHistory(r -> r.fleetId(fleet).startTime(Instant.EPOCH)
                .eventType("instance-change")).historyRecords().stream().allMatch(event ->
                "instanceChange".equals(event.eventTypeAsString())
                        && event.eventInformation().instanceId().startsWith("i-")));
    }

    @Test
    void aRequestedFleetReplacesNothingAndCanLeaveItsInstances() {
        String fleet = create("request", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(2)
                .defaultTargetCapacityType("spot")));
        awaitFulfilled(fleet, 2);
        List<String> instances = instances(fleet).stream().map(Instance::instanceId).toList();
        ec2.terminateInstances(r -> r.instanceIds(instances.getFirst()));
        FleetData after = describe(fleet);
        assertEquals(1, after.fulfilledCapacity());
        assertEquals("fulfilled", after.activityStatusAsString());
        assertNull(after.excessCapacityTerminationPolicy());
        assertEquals("InvalidParameterValue", code(() -> ec2.modifyFleet(r -> r.fleetId(fleet)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(3)))));

        ec2.deleteFleets(r -> r.fleetIds(fleet).terminateInstances(false));
        assertEquals(FleetStateCode.DELETED_RUNNING, describe(fleet).fleetState());
        assertEquals(List.of(InstanceStateName.RUNNING), states(List.of(instances.getLast())));
        ec2.terminateInstances(r -> r.instanceIds(instances.getLast()));
        assertEquals(FleetStateCode.DELETED, describe(fleet).fleetState());
    }

    @Test
    void anInstantFleetIsFoundByItsIdAloneAndAlwaysEndsItsInstances() {
        String fleet = create("instant", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(2)
                .onDemandTargetCapacity(1).defaultTargetCapacityType("spot")));
        assertTrue(ec2.describeFleets(all -> { }).fleets().stream().noneMatch(found -> fleet.equals(found.fleetId())));
        FleetData made = describe(fleet);
        assertEquals(FleetStateCode.ACTIVE, made.fleetState());
        assertEquals(Set.of("spot", "on-demand"), made.instances().stream()
                .map(DescribeFleetsInstances::lifecycleAsString).collect(Collectors.toSet()));
        List<String> instances = made.instances().stream().flatMap(set -> set.instanceIds().stream()).toList();
        assertEquals("InvalidParameterValue", code(() -> ec2.describeFleetInstances(r -> r.fleetId(fleet))));

        assertEquals("NoTerminateInstancesNotSupported", refusedDeletion(fleet, false).error().codeAsString());
        assertEquals(2, states(instances).stream().filter(InstanceStateName.RUNNING::equals).count());
        ec2.deleteFleets(r -> r.fleetIds(fleet).terminateInstances(true));
        await().atMost(SWEPT).until(() -> describe(fleet).fleetState() == FleetStateCode.DELETED);
        assertTrue(states(instances).stream().allMatch(InstanceStateName.TERMINATED::equals));

        // One whose instances ended by themselves leaves no record.
        String over = create("instant", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(1)));
        ec2.terminateInstances(r -> r.instanceIds(describe(over).instances().getFirst().instanceIds()));
        assertEquals("InvalidFleetId.NotFound", code(() -> describe(over)));
        assertEquals("fleetIdDoesNotExist", refusedDeletion(over, true).error().codeAsString());
        assertEquals("fleetIdMalformed", refusedDeletion("fleet-none", true).error().codeAsString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"instant", "maintain"})
    void aClientTokenAnswersTheFleetItMade(String type) {
        String token = UUID.randomUUID().toString();
        Consumer<CreateFleetRequest.Builder> one = r -> r.clientToken(token)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(1));
        String fleet = create(type, one);
        assertEquals(fleet, create(type, one));
        assertEquals("IdempotentParameterMismatch", code(() -> create(type, r -> r.clientToken(token)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(2)))));
        assertEquals("DryRunOperation", code(() -> create(type, one.andThen(r -> r.dryRun(true)))));
        assertEquals(1, awaitFulfilled(fleet, 1).fulfilledCapacity());
        ec2.deleteFleets(r -> r.fleetIds(fleet).terminateInstances(true));
    }

    @Test
    void aRequestForTooManyFleetsDeletesNone() {
        List<String> fleets = new ArrayList<>();
        for (int count = 0; count < 26; count++) {
            fleets.add(create("instant", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(1))));
        }
        String lasting = create("maintain", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(0)));
        fleets.add(lasting);
        DeleteFleetsResponse refused = ec2.deleteFleets(r -> r.fleetIds(fleets).terminateInstances(true));
        assertTrue(refused.successfulFleetDeletions().isEmpty());
        assertEquals(27, refused.unsuccessfulFleetDeletions().size());
        assertEquals("ExceededInstantFleetNumForDeletion",
                refused.unsuccessfulFleetDeletions().getFirst().error().codeAsString());
        assertEquals(FleetStateCode.ACTIVE, describe(fleets.getFirst()).fleetState());
        assertEquals(FleetStateCode.ACTIVE, describe(lasting).fleetState());

        ec2.deleteFleets(r -> r.fleetIds(fleets.removeFirst()).terminateInstances(true));
        assertEquals(26, ec2.deleteFleets(r -> r.fleetIds(fleets).terminateInstances(true))
                .successfulFleetDeletions().size());
    }

    @Test
    void weightsFillTheCapacityAndPrioritiesOrderTheLaunches() {
        String fleet = create("request", r -> r.onDemandOptions(o -> o.allocationStrategy("prioritized"))
                .targetCapacitySpecification(t -> t.totalTargetCapacity(10)),
                override("t3.small").priority(2.0).weightedCapacity(1.0).build(),
                override("t3.large").priority(1.0).weightedCapacity(4.0).build());
        assertEquals(12, awaitFulfilled(fleet, 12).fulfilledCapacity());
        List<ActiveInstance> instances = ec2.describeFleetInstances(r -> r.fleetId(fleet)).activeInstances();
        assertEquals(List.of("t3.large", "t3.large", "t3.large"), instances.stream()
                .map(ActiveInstance::instanceType).toList());
        assertTrue(ec2.describeFleetInstances(r -> r.fleetId(fleet).filters(f -> f.name("instance-type")
                .values("t3.small"))).activeInstances().isEmpty());
        assertEquals(List.of(1.0, 4.0), describe(fleet).launchTemplateConfigs().getFirst().overrides().stream()
                .map(override -> override.weightedCapacity()).toList());
    }

    @Test
    void aFleetExpiresAndTriesAgainWhatFailed() {
        String expiring = create("maintain", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(1))
                .validUntil(clock.instant().plusSeconds(3600)).terminateInstancesWithExpiration(true));
        List<String> instances = List.of(awaitInstance(expiring));
        clock.advance(Duration.ofHours(1));
        await().atMost(SWEPT).until(() -> describe(expiring).fleetState() == FleetStateCode.DELETED);
        assertTrue(states(instances).stream().allMatch(InstanceStateName.TERMINATED::equals));

        // The fleet ends no instance that is protected, and does so once it no longer is.
        String fleet = create("maintain", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(1)));
        String kept = awaitInstance(fleet);
        ec2.modifyInstanceAttribute(r -> r.instanceId(kept).disableApiTermination(v -> v.value(true)));
        ec2.deleteFleets(r -> r.fleetIds(fleet).terminateInstances(true));
        await().atMost(SWEPT).until(() -> "error".equals(describe(fleet).activityStatusAsString()));
        assertEquals(List.of(InstanceStateName.RUNNING), states(List.of(kept)));
        ec2.modifyInstanceAttribute(r -> r.instanceId(kept).disableApiTermination(v -> v.value(false)));
        await().atMost(SWEPT).until(() -> describe(fleet).fleetState() == FleetStateCode.DELETED);
    }

    /** The request's tags go over the launch template's, each on what the launch makes of its type. */
    @Test
    void anInstantFleetTagsWhatItLaunches() {
        templateTagsEverything();
        String fleet = create("instant", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(2)
                .onDemandTargetCapacity(1).defaultTargetCapacityType("spot")).tagSpecifications(
                        Stream.of("fleet", "instance", "volume", "network-interface").map(type ->
                                TagSpecification.builder().resourceType(type).tags(tag("from", type)).build())
                                .toList()));

        assertEquals(Map.of("from", "fleet"), tags(describe(fleet).tags()));
        List<Instance> launched = byId(describe(fleet).instances().stream()
                .flatMap(set -> set.instanceIds().stream()).toList());
        assertEquals(2, launched.size());
        for (Instance instance : launched) {
            assertEquals(Map.of("from", "instance", "kept", "yes"), tags(instance.tags()));
            assertEquals(List.of(Map.of("from", "volume", "kept", "yes")), volumeTags(instance));
            assertEquals(List.of(Map.of("from", "network-interface", "kept", "yes")), interfaceTags(instance));
        }
    }

    /** AWS: "For request or maintain fleet types, you can only tag volumes ... attached to On-Demand Instances." */
    @Test
    void aLastingFleetTagsTheVolumesOfItsOnDemandInstances() {
        templateTagsEverything();
        String fleet = create("maintain", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(2)
                .onDemandTargetCapacity(1).defaultTargetCapacityType("spot")));
        awaitFulfilled(fleet, 2);

        Map<String, String> given = Map.of("from", "template", "kept", "yes");
        List<Instance> launched = instances(fleet);
        assertEquals(Set.of(true, false), launched.stream().map(Ec2FleetIntegrationTest::spot)
                .collect(Collectors.toSet()));
        for (Instance instance : launched) {
            assertEquals(given, tags(instance.tags()));
            assertEquals(List.of(spot(instance) ? Map.of() : given), volumeTags(instance));
            assertEquals(List.of(Map.of()), interfaceTags(instance));
        }
    }

    @ParameterizedTest
    @CsvSource({"instant, snapshot", "request, instance", "maintain, volume", "maintain, network-interface"})
    void aFleetIsRefusedTagsOfATypeItDoesNotTag(String type, String resourceType) {
        assertEquals("InvalidParameterValue", code(() -> create(type, r -> r.targetCapacitySpecification(t ->
                t.totalTargetCapacity(1)).tagSpecifications(tags -> tags.resourceType(resourceType)
                        .tags(tag("a", "b"))))));
    }

    @Test
    void whatALastingFleetCannotDoIsRefused() {
        Consumer<CreateFleetRequest.Builder> one = r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(1));
        assertEquals("UnsupportedOperation", code(() -> create("maintain", one, override("t3.micro")
                .imageId(IMAGE).build())));
        assertEquals("InvalidParameterValue", code(() -> create("request", one.andThen(r ->
                r.excessCapacityTerminationPolicy("termination")))));
        assertEquals("InvalidParameterValue", code(() -> create("maintain", r -> r.targetCapacitySpecification(t ->
                t.totalTargetCapacity(1).spotTargetCapacity(2)))));
        assertEquals("MissingParameter", code(() -> create("request", r -> r.targetCapacitySpecification(t ->
                t.totalTargetCapacity(0)))));
        assertEquals("DryRunOperation", code(() -> create("maintain", one.andThen(r -> r.dryRun(true)))));
        assertEquals("UnsupportedOperation", code(() -> create("instant", one, override("t3.micro")
                .instanceRequirements(i -> i.vCpuCount(v -> v.min(2)).memoryMiB(m -> m.min(512))).build())));
        assertTrue(ec2.describeFleets(r -> r.filters(f -> f.name("fleet-state").values("submitted", "active")))
                .fleets().isEmpty());

        String empty = create("maintain", r -> r.targetCapacitySpecification(t -> t.totalTargetCapacity(0)));
        assertEquals("UnsupportedOperation", code(() -> ec2.modifyFleet(r -> r.fleetId(empty)
                .launchTemplateConfigs(c -> c.launchTemplateSpecification(s -> s.launchTemplateId(template))))));
        ec2.modifyFleet(r -> r.fleetId(empty).targetCapacitySpecification(t -> t.totalTargetCapacity(1)));
        awaitFulfilled(empty, 1);
        assertEquals(List.of(empty), ec2.describeFleets(r -> r.filters(f -> f.name("type").values("maintain"),
                f -> f.name("fleet-state").values("active"))).fleets().stream().map(FleetData::fleetId).toList());
    }

    private String create(String type, Consumer<CreateFleetRequest.Builder> more,
                          FleetLaunchTemplateOverridesRequest... overrides) {
        return ec2.createFleet(r -> more.accept(r.type(type).launchTemplateConfigs(c -> c
                .launchTemplateSpecification(s -> s.launchTemplateId(template).version("$Latest"))
                .overrides(overrides)))).fleetId();
    }

    /** Gives the launch template a version that tags the instance, its volumes and its network interface alike. */
    private void templateTagsEverything() {
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(d -> d.imageId(IMAGE)
                .instanceType("t3.micro").tagSpecifications(Stream.of("instance", "volume", "network-interface")
                        .map(type -> LaunchTemplateTagSpecificationRequest.builder().resourceType(type)
                                .tags(tag("from", "template"), tag("kept", "yes")).build()).toList())));
    }

    private List<Map<String, String>> volumeTags(Instance instance) {
        return ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.instance-id")
                .values(instance.instanceId()))).volumes().stream().map(volume -> tags(volume.tags())).toList();
    }

    private List<Map<String, String>> interfaceTags(Instance instance) {
        return ec2.describeNetworkInterfaces(r -> r.filters(f -> f.name("attachment.instance-id")
                .values(instance.instanceId()))).networkInterfaces().stream().map(made -> tags(made.tagSet())).toList();
    }

    private static Map<String, String> tags(List<Tag> tags) {
        return tags.stream().collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static FleetLaunchTemplateOverridesRequest.Builder override(String type) {
        return FleetLaunchTemplateOverridesRequest.builder().instanceType(type);
    }

    private FleetData describe(String fleet) {
        return ec2.describeFleets(r -> r.fleetIds(fleet)).fleets().getFirst();
    }

    private FleetData awaitFulfilled(String fleet, double units) {
        await().atMost(SWEPT).untilAsserted(() -> {
            FleetData now = describe(fleet);
            assertEquals(units, now.fulfilledCapacity());
            assertEquals(FleetStateCode.ACTIVE, now.fleetState());
        });
        return describe(fleet);
    }

    private String awaitInstance(String fleet) {
        awaitFulfilled(fleet, 1);
        return instances(fleet).getFirst().instanceId();
    }

    private List<Instance> instances(String fleet) {
        List<String> ids = ec2.describeFleetInstances(r -> r.fleetId(fleet)).activeInstances().stream()
                .map(ActiveInstance::instanceId).toList();
        return ids.isEmpty() ? List.of() : byId(ids);
    }

    private List<Instance> byId(List<String> ids) {
        return ec2.describeInstances(r -> r.instanceIds(ids)).reservations().stream()
                .flatMap(reservation -> reservation.instances().stream()).toList();
    }

    private List<InstanceStateName> states(List<String> instances) {
        return ec2.describeInstances(r -> r.instanceIds(instances)).reservations().stream()
                .flatMap(reservation -> reservation.instances().stream())
                .map(instance -> instance.state().name()).toList();
    }

    private DeleteFleetErrorItem refusedDeletion(String fleet, boolean terminates) {
        return ec2.deleteFleets(r -> r.fleetIds(fleet).terminateInstances(terminates)).unsuccessfulFleetDeletions()
                .getFirst();
    }

    private static boolean spot(Instance instance) {
        return instance.instanceLifecycle() == InstanceLifecycleType.SPOT;
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static String code(Runnable call) {
        return assertThrows(Ec2Exception.class, call::run).awsErrorDetails().errorCode();
    }
}
