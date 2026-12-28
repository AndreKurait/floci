package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreatePlacementGroupRequest;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateSpecification;
import software.amazon.awssdk.services.ec2.model.Placement;
import software.amazon.awssdk.services.ec2.model.PlacementGroup;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The placement group a launch puts its instances into, and the partition of it each of them is in. */
@QuarkusTest
class Ec2InstancePlacementGroupIntegrationTest {
    private static final String ACCOUNT = "555566668190";
    private static final Region REGION = Region.EU_CENTRAL_1;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private String latest;

    @BeforeEach
    void client() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
    }

    @Test
    void aLaunchPutsItsInstancesIntoTheGroupItsNameOrItsIdNames() {
        PlacementGroup group = group(request -> request.strategy("cluster"));

        for (Consumer<Placement.Builder> named : List.<Consumer<Placement.Builder>>of(
                placement -> placement.groupName(group.groupName()),
                placement -> placement.groupId(group.groupId()),
                placement -> placement.groupName("").groupId(group.groupId()).tenancy("dedicated"))) {
            for (Placement placed : List.of(launch(named).placement(), last().placement())) {
                assertEquals(group.groupName(), placed.groupName());
                assertEquals(group.groupId(), placed.groupId());
                assertNull(placed.partitionNumber());
            }
        }

        assertEquals(3, inGroups(group.groupName()));
        Placement none = launch(placement -> placement.availabilityZone("eu-central-1a")).placement();
        assertEquals("", none.groupName());
        assertNull(none.groupId());
    }

    @Test
    void instancesAreSpreadOverThePartitionsUnlessTheLaunchNamesOne() {
        PlacementGroup group = group(request -> request.strategy("partition").partitionCount(3));
        String name = group.groupName();

        assertEquals(List.of(1, 2), run(request -> request.minCount(2).maxCount(2)
                .placement(placement -> placement.groupName(name))).stream()
                .map(instance -> instance.placement().partitionNumber()).sorted().toList());
        assertEquals(1, launch(placement -> placement.groupName(name).partitionNumber(1)).placement()
                .partitionNumber());
        assertEquals(3, launch(placement -> placement.groupId(group.groupId())).placement().partitionNumber());
        assertEquals(2, launch(placement -> placement.groupName(name)).placement().partitionNumber());
        assertEquals(2, ec2.describeInstances(request -> request.filters(
                filter -> filter.name("placement-group-name").values(name),
                filter -> filter.name("placement-partition-number").values("2"))).reservations().size());

        for (int outside : List.of(0, 4)) {
            assertAwsError("InvalidParameterValue", 400,
                    () -> launch(placement -> placement.groupName(name).partitionNumber(outside)));
        }
        assertAwsError("InvalidParameterCombination", 400, () -> launch(placement -> placement.partitionNumber(1)));
        PlacementGroup spread = group(request -> request.strategy("spread"));
        assertEquals("rack", spread.spreadLevelAsString());
        assertAwsError("InvalidParameterCombination", 400, () -> launch(placement -> placement
                .groupName(spread.groupName()).partitionNumber(1)));
        assertEquals(5, inGroups(name));
        assertEquals(0, inGroups(spread.groupName()));
    }

    @Test
    void aGroupTakesNoInstanceOfATypeOrTenancyItExcludes() {
        String cluster = group(request -> request.strategy("cluster")).groupName();
        String spread = group(request -> request.strategy("spread")).groupName();
        String partitions = group(request -> request.strategy("partition").partitionCount(3)).groupName();

        for (InstanceType type : List.of(InstanceType.T3_MICRO, InstanceType.T4_G_MICRO,
                InstanceType.M7_I_FLEX_LARGE)) {
            for (boolean dryRun : List.of(true, false)) {
                assertEquals("Cluster placement groups are not supported by the '" + type + "' instance type. Specify"
                        + " a supported instance type or change the placement group strategy, and try again.",
                        assertAwsError("InvalidParameterCombination", 400, () -> run(request -> request
                                .instanceType(type).dryRun(dryRun).placement(placement -> placement
                                        .groupName(cluster)))).awsErrorDetails().errorMessage(), type.toString());
            }
        }
        assertEquals(spread, run(request -> request.instanceType(InstanceType.T3_MICRO)
                .placement(placement -> placement.groupName(spread))).getFirst().placement().groupName());

        for (String group : List.of(spread, partitions)) {
            assertAwsError("InvalidParameterCombination", 400,
                    () -> launch(placement -> placement.groupName(group).tenancy("dedicated")));
        }
        assertAwsError("InvalidParameterCombination", 400,
                () -> launch(placement -> placement.groupName(cluster).tenancy("host")));
        assertAwsError("InvalidParameterValue", 400, () -> launch(placement -> placement.tenancy("shared")));
        assertEquals(1, inGroups(cluster, spread, partitions));
    }

    @Test
    void aLaunchNamesOneGroupThatExists() {
        PlacementGroup group = group(request -> request.strategy("cluster"));

        assertAwsError("InvalidParameterCombination", 400, () -> launch(placement -> placement
                .groupName(group.groupName()).groupId(group.groupId())));
        assertAwsError("InvalidPlacementGroupId.Malformed", 400,
                () -> launch(placement -> placement.groupId("sg-0123456789abcdef0")));
        for (Consumer<Placement.Builder> unknown : List.<Consumer<Placement.Builder>>of(
                placement -> placement.groupName("missing"), placement -> placement.groupId("pg-0123456789abcdef0"))) {
            assertAwsError("InvalidPlacementGroup.Unknown", 400, () -> launch(unknown));
        }
        // Another Region's group is none of this one's.
        try (Ec2Client elsewhere = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.EU_WEST_1)) {
            assertAwsError("InvalidPlacementGroup.Unknown", 400, () -> elsewhere.runInstances(request -> request
                    .imageId("ami-0abcdef1234567890").instanceType(InstanceType.C5_LARGE).minCount(1).maxCount(1)
                    .placement(placement -> placement.groupId(group.groupId()))));
        }
        assertEquals(0, inGroups(group.groupName()));
    }

    @Test
    void aGroupIsNotDeletedWhileAnInstanceIsInIt() {
        PlacementGroup group = group(request -> request.strategy("cluster"));
        String instance = launch(placement -> placement.groupId(group.groupId())).instanceId();

        for (boolean dryRun : List.of(true, false)) {
            assertAwsError("InvalidPlacementGroup.InUse", 400, () -> ec2.deletePlacementGroup(request -> request
                    .groupName(group.groupName()).dryRun(dryRun)));
        }
        ec2.stopInstances(request -> request.instanceIds(instance));
        assertAwsError("InvalidPlacementGroup.InUse", 400,
                () -> ec2.deletePlacementGroup(request -> request.groupName(group.groupName())));

        terminate(instance);
        ec2.deletePlacementGroup(request -> request.groupName(group.groupName()));
        assertAwsError("InvalidPlacementGroup.Unknown", 400,
                () -> ec2.describePlacementGroups(request -> request.groupIds(group.groupId())));
    }

    @Test
    void aLaunchTakesTheGroupAndPartitionOfItsTemplateUnlessItNamesAGroup() {
        PlacementGroup group = group(request -> request.strategy("partition").partitionCount(4));
        PlacementGroup own = group(request -> request.strategy("spread"));
        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName("placed-" + UUID.randomUUID())
                .launchTemplateData(data -> data.placement(placement -> placement.groupId(group.groupId())
                        .partitionNumber(4)))).launchTemplate().launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));
        LaunchTemplateSpecification from = LaunchTemplateSpecification.builder().launchTemplateId(template).build();

        Placement taken = run(request -> request.launchTemplate(from)).getFirst().placement();
        assertEquals(group.groupName(), taken.groupName());
        assertEquals(4, taken.partitionNumber());
        assertEquals(2, run(request -> request.launchTemplate(from).placement(placement -> placement
                .partitionNumber(2))).getFirst().placement().partitionNumber());
        Placement named = run(request -> request.launchTemplate(from).placement(placement -> placement
                .groupName(own.groupName()))).getFirst().placement();
        assertEquals(own.groupId(), named.groupId());
        assertNull(named.partitionNumber());
    }

    @Test
    void aRepeatedLaunchLeavesItsInstanceInItsPartition() {
        String name = group(request -> request.strategy("partition").partitionCount(2)).groupName();
        Consumer<RunInstancesRequest.Builder> launch = request -> request.clientToken("placed-once")
                .placement(placement -> placement.groupName(name));
        Instance first = run(launch).getFirst();
        launch(placement -> placement.groupName(name).partitionNumber(1));

        Instance again = run(launch).getFirst();

        assertEquals(first.instanceId(), again.instanceId());
        assertEquals(1, again.placement().partitionNumber());
        assertEquals(2, inGroups(name));
    }

    private PlacementGroup group(Consumer<CreatePlacementGroupRequest.Builder> settings) {
        String name = "placed-" + UUID.randomUUID();
        PlacementGroup made = ec2.createPlacementGroup(request -> settings.accept(request.groupName(name)))
                .placementGroup();
        cleanup.register(() -> {
            if (!ec2.describePlacementGroups(request -> request.filters(filter -> filter.name("group-name")
                    .values(name))).placementGroups().isEmpty()) {
                ec2.deletePlacementGroup(request -> request.groupName(name));
            }
        });
        return made;
    }

    private Instance launch(Consumer<Placement.Builder> placement) {
        return run(request -> request.placement(placement)).getFirst();
    }

    private List<Instance> run(Consumer<RunInstancesRequest.Builder> settings) {
        List<Instance> launched = ec2.runInstances(request -> settings.accept(request.imageId("ami-0abcdef1234567890")
                .instanceType(InstanceType.C5_LARGE).minCount(1).maxCount(1))).instances();
        launched.forEach(instance -> cleanup.register(() -> terminate(instance.instanceId())));
        latest = launched.getLast().instanceId();
        return launched;
    }

    /** The instance of the last launch, as DescribeInstances gives it. */
    private Instance last() {
        return describe(latest);
    }

    private Instance describe(String id) {
        return ec2.describeInstances(request -> request.instanceIds(id)).reservations().getFirst().instances()
                .getFirst();
    }

    private void terminate(String id) {
        ec2.terminateInstances(request -> request.instanceIds(id));
        await().atMost(Duration.ofSeconds(30))
                .until(() -> describe(id).state().name() == InstanceStateName.TERMINATED);
    }

    /** How many instances the filter finds in the groups of these names. */
    private int inGroups(String... names) {
        return ec2.describeInstances(request -> request.filters(each -> each.name("placement-group-name")
                        .values(names))).reservations().stream()
                .collect(Collectors.summingInt(each -> each.instances().size()));
    }
}
