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
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.ModifyInstancePlacementRequest;
import software.amazon.awssdk.services.ec2.model.Placement;
import software.amazon.awssdk.services.ec2.model.PlacementGroup;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ModifyInstancePlacement: the placement group, tenancy, Dedicated Host and affinity of an instance. */
@QuarkusTest
class Ec2ModifyInstancePlacementIntegrationTest {
    private static final String ACCOUNT = "555566668183";
    private static final Region REGION = Region.EU_NORTH_1;
    private static final String ZONE = "eu-north-1a";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;

    @BeforeEach
    void client() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
    }

    @Test
    void aStoppedInstanceMovesIntoAGroupToAnotherAndOut() {
        PlacementGroup spread = group(request -> request.strategy("spread"));
        PlacementGroup partitions = group(request -> request.strategy("partition").partitionCount(3));
        String instance = launch(InstanceType.T3_MICRO);

        assertRefused("InvalidInstanceState",
                "Placement groups can only be changed for instances in the 'stopped' state.", instance,
                change -> change.groupName(spread.groupName()));
        assertEquals("", placement(instance).groupName());

        stop(instance);
        modify(instance, change -> change.groupName(spread.groupName()));
        assertEquals(spread.groupId(), placement(instance).groupId());
        assertAwsError("InvalidPlacementGroup.InUse", 400,
                () -> ec2.deletePlacementGroup(request -> request.groupName(spread.groupName())));

        modify(instance, change -> change.groupId(partitions.groupId()).partitionNumber(3));
        assertEquals(partitions.groupName(), placement(instance).groupName());
        assertEquals(3, placement(instance).partitionNumber());
        ec2.deletePlacementGroup(request -> request.groupName(spread.groupName()));

        modify(instance, change -> change.groupName(""));
        Placement out = placement(instance);
        assertEquals("", out.groupName());
        assertNull(out.groupId());
        assertNull(out.partitionNumber());
        ec2.deletePlacementGroup(request -> request.groupName(partitions.groupName()));
    }

    @Test
    void aGroupTakesNoInstanceItExcludes() {
        String cluster = group(request -> request.strategy("cluster")).groupName();
        PlacementGroup spreading = group(request -> request.strategy("spread"));
        String spread = spreading.groupName();
        String burstable = launch(InstanceType.T3_MICRO);
        String instance = launch(InstanceType.C5_LARGE);
        assertRefused("UnsupportedPlacementGroupStrategy", "Cluster placement groups are not supported by the"
                + " 't3.micro' instance type.", burstable, change -> change.groupName(cluster));
        stop(instance);

        assertAwsError("InvalidPlacementGroup.Unknown", 400,
                () -> modify(instance, change -> change.groupName("missing")));
        assertAwsError("InvalidPlacementGroup.Unknown", 400, () -> modify(instance, change -> change.groupName(" ")));
        assertAwsError("InvalidParameterCombination", 400,
                () -> modify(instance, change -> change.groupName(" ").groupId(spreading.groupId())));
        assertAwsError("InvalidParameterCombination", 400,
                () -> modify(instance, change -> change.groupName(cluster).partitionNumber(1)));
        assertAwsError("InvalidParameterCombination", 400,
                () -> modify(instance, change -> change.groupName(spread).tenancy("dedicated")));
        modify(instance, change -> change.groupName(cluster).tenancy("dedicated"));
        assertEquals("dedicated", placement(instance).tenancyAsString());
        assertAwsError("InvalidParameterCombination", 400,
                () -> modify(instance, change -> change.tenancy("host")));
        assertEquals(cluster, placement(instance).groupName());

        modify(instance, change -> change.groupName("").tenancy("host"));
        assertEquals("host", placement(instance).tenancyAsString());
    }

    @Test
    void anInstanceMovesOntoAHostAndOffIt() {
        String first = host("m5.large");
        String second = host("m5.large");
        String instance = launch(InstanceType.M5_LARGE);
        stop(instance);

        assertRefused("InvalidTenancy", "Affinity can only be changed for instances that have tenancy of 'Host'.",
                instance, change -> change.affinity("default"));
        assertAwsError("InvalidTenancy", 400, () -> modify(instance, change -> change.hostId(first)));
        assertAwsError("InvalidHostID.NotFound", 400, () -> modify(instance, change -> change.tenancy("host")
                .hostId("h-0123456789abcdef0")));
        assertAwsError("InvalidParameter", 400, () -> modify(instance, change -> change.tenancy("host")
                .hostId(host("c5.large"))));
        modify(instance, change -> change.tenancy("host").hostId(first).affinity("host"));
        assertPlaced(instance, "host", first, "host");
        assertEquals(List.of(instance), onHost(first));

        modify(instance, change -> change.hostId(second));
        assertPlaced(instance, "host", second, "host");
        assertEquals(List.of(), onHost(first));

        ec2.startInstances(request -> request.instanceIds(instance));
        awaitState(instance, InstanceStateName.RUNNING);
        assertPlaced(instance, "host", second, "host");
        for (Consumer<ModifyInstancePlacementRequest.Builder> stopped
                : List.<Consumer<ModifyInstancePlacementRequest.Builder>>of(change -> change.hostId(first),
                        change -> change.tenancy("default"))) {
            assertAwsError("InvalidInstanceState", 400, () -> modify(instance, stopped));
        }
        modify(instance, change -> change.affinity("default"));
        assertPlaced(instance, "host", second, "default");

        stop(instance);
        modify(instance, change -> change.tenancy("default"));
        assertPlaced(instance, "default", null, null);
        assertEquals(List.of(), onHost(second));
    }

    @Test
    void aT3InstanceStaysOnOrOffDedicatedHosts() {
        String instance = launch(InstanceType.T3_MICRO);
        stop(instance);
        assertAwsError("InvalidRequest", 400, () -> modify(instance, change -> change.tenancy("host")));
        modify(instance, change -> change.tenancy("dedicated"));
        assertEquals("dedicated", placement(instance).tenancyAsString());
    }

    @Test
    void aChangeNamesSomethingToChangeAndValidValues() {
        String instance = launch(InstanceType.C5_LARGE);
        stop(instance);

        assertRefused("InvalidTenancy", "Invalid value 'shared' for Tenancy.", instance,
                change -> change.tenancy("shared"));
        assertRefused("InvalidAffinity", "Invalid value 'any' for Affinity.", instance,
                change -> change.affinity("any"));
        for (Consumer<ModifyInstancePlacementRequest.Builder> nothing
                : List.<Consumer<ModifyInstancePlacementRequest.Builder>>of(change -> { },
                        change -> change.partitionNumber(1))) {
            assertAwsError("MissingParameter", 400, () -> modify(instance, nothing));
        }
        assertAwsError("UnsupportedOperation", 400, () -> modify(instance, change -> change.hostResourceGroupArn(
                "arn:aws:resource-groups:eu-north-1:" + ACCOUNT + ":group/hosts")));
        assertAwsError("InvalidInstanceID.NotFound", 400,
                () -> modify("i-0123456789abcdef0", change -> change.tenancy("default")));
        assertPlaced(instance, "default", null, null);
        modify(instance, change -> change.tenancy("default"));
    }

    private void assertRefused(String code, String message, String instance,
                               Consumer<ModifyInstancePlacementRequest.Builder> change) {
        assertEquals(message, assertAwsError(code, 400, () -> modify(instance, change)).awsErrorDetails()
                .errorMessage());
    }

    private void assertPlaced(String instance, String tenancy, String host, String affinity) {
        Placement placement = placement(instance);
        assertEquals(tenancy, placement.tenancyAsString());
        assertEquals(host, placement.hostId());
        assertEquals(affinity, placement.affinity());
    }

    private void modify(String instance, Consumer<ModifyInstancePlacementRequest.Builder> change) {
        assertTrue(ec2.modifyInstancePlacement(request -> change.accept(request.instanceId(instance))).returnValue());
    }

    private Placement placement(String instance) {
        return ec2.describeInstances(request -> request.instanceIds(instance)).reservations().getFirst().instances()
                .getFirst().placement();
    }

    private List<String> onHost(String host) {
        return ec2.describeHosts(request -> request.hostIds(host)).hosts().getFirst().instances().stream()
                .map(each -> each.instanceId()).toList();
    }

    private String host(String type) {
        String host = ec2.allocateHosts(request -> request.instanceType(type).availabilityZone(ZONE).quantity(1))
                .hostIds().getFirst();
        cleanup.register(() -> ec2.releaseHosts(request -> request.hostIds(host)));
        return host;
    }

    private PlacementGroup group(Consumer<CreatePlacementGroupRequest.Builder> settings) {
        String name = "moved-" + UUID.randomUUID();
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

    private String launch(InstanceType type) {
        String launched = ec2.runInstances(request -> request.imageId("ami-0abcdef1234567890").instanceType(type)
                .minCount(1).maxCount(1).placement(placement -> placement.availabilityZone(ZONE))).instances()
                .getFirst().instanceId();
        cleanup.register(() -> {
            ec2.terminateInstances(request -> request.instanceIds(launched));
            awaitState(launched, InstanceStateName.TERMINATED);
        });
        awaitState(launched, InstanceStateName.RUNNING);
        return launched;
    }

    private void stop(String instance) {
        ec2.stopInstances(request -> request.instanceIds(instance));
        awaitState(instance, InstanceStateName.STOPPED);
    }

    private void awaitState(String instance, InstanceStateName state) {
        await().atMost(Duration.ofSeconds(30)).until(() -> ec2.describeInstances(request -> request
                .instanceIds(instance)).reservations().getFirst().instances().getFirst().state().name() == state);
    }
}
