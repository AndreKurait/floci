package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcResources;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.memorydb.model.ParameterGroup;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link MemoryDbGroupService} over a real {@link Ec2Service}: which VPC a group, and so a cluster, is in. */
class MemoryDbGroupServiceTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String FAMILY = "memorydb_redis6";

    private Ec2Service ec2;
    private MemoryDbGroupService groups;
    private String vpc;
    private String first;
    private String second;

    @BeforeEach
    void setUp() {
        ec2 = Ec2ServiceFixtures.mockModeService();
        groups = new MemoryDbGroupService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), ec2,
                new VpcResources(ec2));
        vpc = ec2.createVpc(REGION, "10.61.0.0/16", false).getVpcId();
        first = ec2.createSubnet(REGION, vpc, "10.61.1.0/24", REGION + "a").getSubnetId();
        second = ec2.createSubnet(REGION, vpc, "10.61.2.0/24", REGION + "b").getSubnetId();
    }

    @Test
    void aSubnetGroupIsInTheVpcOfItsSubnetsAndStoredInLowerCase() {
        SubnetGroup created = groups.createSubnetGroup("Orders-Cache", "Testing", List.of(second, first),
                Map.of("team", "a"), REGION);

        assertEquals("orders-cache", created.name());
        assertEquals("arn:aws:memorydb:us-east-1:" + ACCOUNT + ":subnetgroup/orders-cache", created.arn());
        assertEquals("Testing", created.description());
        assertEquals(vpc, created.vpcId());
        assertEquals(List.of(new SubnetGroup.Member(second, REGION + "b"), new SubnetGroup.Member(first, REGION + "a")),
                created.subnets());
        assertEquals(List.of(created), groups.describeSubnetGroups("ORDERS-cache", REGION));
        assertFault("SubnetGroupNotFoundFault", () -> groups.describeSubnetGroups("orders-cache", "eu-west-1"));
    }

    @Test
    void aSubnetGroupThatIsThereIsNotCreatedAgain() {
        subnetGroup("orders");

        assertFault("SubnetGroupAlreadyExistsFault", () -> subnetGroup("ORDERS"));
        assertFault("SubnetGroupAlreadyExistsFault", () -> subnetGroup("Default"));
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "1orders", "orders-", "orders--cache", "orders_cache", "orders\n", "é"})
    void aNameMemoryDbDoesNotTakeIsRefused(String name) {
        assertFault("InvalidParameterValueException", () -> subnetGroup(name));
        assertFault("InvalidParameterValueException", () -> parameterGroup(name, Map.of()));
    }

    // Catches: a group, and so its clusters, in a VPC that its subnets do not tell, or in two.
    @Test
    void aSubnetGroupTakesOnlySubnetsThatAreThereInOneVpc() {
        String other = ec2.createVpc(REGION, "10.62.0.0/16", false).getVpcId();
        String elsewhere = ec2.createSubnet(REGION, other, "10.62.1.0/24", REGION + "a").getSubnetId();

        assertFault("InvalidParameterValueException",
                () -> groups.createSubnetGroup("g", null, List.of(), Map.of(), REGION));
        assertEquals("The provided input subnet ids are invalid : [subnet-gone].",
                assertFault("InvalidParameterValueException",
                        () -> groups.createSubnetGroup("g", null, List.of(first, "subnet-gone"), Map.of(), REGION)));
        assertFault("InvalidSubnet",
                () -> groups.createSubnetGroup("g", null, List.of(first, elsewhere), Map.of(), REGION));

        groups.createSubnetGroup("orders", "before", List.of(first), Map.of(), REGION);
        assertFault("InvalidSubnet", () -> groups.updateSubnetGroup("orders", "after", List.of(elsewhere), REGION));
        assertEquals("before", subnetsOf("orders").description());
        assertEquals(List.of(first), identifiers(subnetsOf("orders")));
    }

    @Test
    void anUpdateLeavesWhatItDoesNotName() {
        groups.createSubnetGroup("orders", "before", List.of(first), Map.of("team", "a"), REGION);

        SubnetGroup described = groups.updateSubnetGroup("orders", "after", List.of(), REGION);
        assertEquals("after", described.description());
        assertEquals(List.of(first), identifiers(described));

        SubnetGroup placed = groups.updateSubnetGroup("orders", null, List.of(second), REGION);
        assertEquals("after", placed.description());
        assertEquals(List.of(second), identifiers(placed));
        assertEquals(Map.of("team", "a"), placed.tags());
    }

    @Test
    void theDefaultSubnetGroupIsTheDefaultVpcsAndStays() {
        List<Subnet> subnets = ec2.describeSubnets(REGION, List.of(), Map.of("default-for-az", List.of("true")));
        subnetGroup("a-first");

        SubnetGroup standard = groups.describeSubnetGroups(null, REGION).getLast();
        assertEquals("default", standard.name());
        assertEquals(subnets.getFirst().getVpcId(), standard.vpcId());
        assertEquals(subnets.stream().map(Subnet::getSubnetId).sorted().toList(), identifiers(standard));
        assertFault("InvalidParameterValueException", () -> groups.deleteSubnetGroup("default", REGION, name -> false));

        groups.updateSubnetGroup("default", "ours", List.of(), REGION);
        assertEquals(List.of("a-first", "default"),
                groups.describeSubnetGroups(null, REGION).stream().map(SubnetGroup::name).toList());
        assertEquals("ours", subnetsOf("default").description());
    }

    // Catches: a cluster of the default group reached from the VPC that was the default one before.
    @Test
    void theDefaultSubnetGroupFollowsADefaultVpcMadeAgain() {
        SubnetGroup before = groups.updateSubnetGroup("default", "ours", List.of(), REGION);
        groups.tags("subnetgroup", "default", REGION, tags -> Map.of("team", "a"));
        assertEquals(VpcResource.in(new VpcNetworkOwner(ACCOUNT, REGION, before.vpcId()), identifiers(before)),
                groups.vpcOf(ACCOUNT, REGION, "cache", "default"));

        String again = Ec2ServiceFixtures.replaceDefaultVpc(ec2, REGION);
        VpcNetworkOwner owner = new VpcNetworkOwner(ACCOUNT, REGION, again);
        assertEquals(VpcResource.in(owner, List.of()), groups.vpcOf(ACCOUNT, REGION, "cache", "default"));
        Set<String> subnets = ec2.describeSubnets(REGION, List.of(), Map.of("vpc-id", List.of(again))).stream()
                .map(Subnet::getSubnetId).collect(Collectors.toSet());
        SubnetGroup now = subnetsOf("default");
        assertEquals(again, now.vpcId());
        assertEquals(3, subnets.size());
        assertEquals(subnets, Set.copyOf(identifiers(now)));
        assertEquals("ours", now.description());
        assertEquals(Map.of("team", "a"), now.tags());

        groups.updateSubnetGroup("default", "stored again", List.of(), REGION);
        assertEquals(VpcResource.in(owner, identifiers(now)), groups.vpcOf(ACCOUNT, REGION, "cache", "default"));
        assertEquals(Map.of("team", "a"), subnetsOf("default").tags());
    }

    // Catches: an IAM check of a request that names the default group creating the Region's default VPC.
    @Test
    void iamsReadOfTheDefaultSubnetGroupsTagsLeavesTheRegionAsItWas() {
        String region = "eu-west-1";
        String defaultVpc = Ec2Service.defaultVpcId(region, ACCOUNT);
        VpcResources vpcs = new VpcResources(ec2);

        assertEquals(Map.of(), groups.storedTags(ACCOUNT, "subnetgroup", "default", region));
        assertSame(VpcNetworkOwner.UNKNOWN, vpcs.vpcOf(ACCOUNT, region, defaultVpc, List.of()));

        groups.tags("subnetgroup", "default", region, tags -> Map.of("team", "a"));
        assertEquals(defaultVpc, vpcs.vpcOf(ACCOUNT, region, defaultVpc, List.of()).vpcId());
        assertEquals(Map.of("team", "a"), groups.storedTags(ACCOUNT, "subnetgroup", "default", region));
        assertEquals(Map.of(), groups.storedTags(OTHER_ACCOUNT, "subnetgroup", "default", region));
    }

    // Catches: a cluster stored in a group that a concurrent request has just found unused, and deletes.
    @Test
    void aGroupAClusterIsBeingPutInIsNotDeleted() {
        subnetGroup("orders");
        parameterGroup("orders", Map.of());

        try (MemoryDbGroupService.Hold held = groups.hold(REGION, "redis", "6.2", "orders", "ORDERS")) {
            assertEquals("orders", held.subnetGroup());
            assertFault("SubnetGroupInUseFault", () -> groups.deleteSubnetGroup("orders", REGION, name -> false));
            assertFault("InvalidParameterGroupStateFault",
                    () -> groups.deleteParameterGroup("orders", REGION, name -> false));
        }
        assertFault("SubnetGroupInUseFault", () -> groups.deleteSubnetGroup("orders", REGION, "orders"::equals));
        assertEquals("orders", groups.deleteSubnetGroup("Orders", REGION, name -> false).name());
        assertEquals("orders", groups.deleteParameterGroup("Orders", REGION, name -> false).name());
        assertFault("InvalidParameterCombinationException", () -> groups.hold(REGION, "redis", "6.2", null, "orders"));
        assertFault("ParameterGroupNotFoundFault", () -> groups.hold(REGION, "redis", "6.2", "orders", null));
    }

    // Catches: a cluster in one VPC reached by the workloads of the account's others.
    @Test
    void aClusterIsInTheVpcOfItsGroup() {
        subnetGroup("orders");
        String defaultVpc = subnetsOf("default").vpcId();

        assertEquals(VpcResource.in(new VpcNetworkOwner(ACCOUNT, REGION, vpc), List.of(first)),
                groups.vpcOf(ACCOUNT, REGION, "cache", "orders"));
        assertEquals(VpcResource.in(new VpcNetworkOwner(ACCOUNT, REGION, defaultVpc), List.of()),
                groups.vpcOf(ACCOUNT, REGION, "cache", "default"));
        assertSame(VpcResource.UNKNOWN, groups.vpcOf(ACCOUNT, REGION, "cache", "gone"));
        assertSame(VpcResource.UNKNOWN, groups.vpcOf(OTHER_ACCOUNT, REGION, "cache", "orders"));
        assertEquals(VpcResource.inAnyVpcOf(ACCOUNT, REGION), groups.vpcOf(ACCOUNT, REGION, "cache", null));
    }

    // Catches: a policy decided on the tags of a group of another account, Region or partition with the same name.
    @Test
    void iamReadsTheTagsOfExactlyTheParameterGroupNamed() {
        String arn = parameterGroup("orders", Map.of("team", "blue")).arn();

        assertEquals(Map.of("team", "blue"), groups.parameterGroupTags(arn, "aws", REGION, ACCOUNT));
        assertEquals(Map.of(), groups.parameterGroupTags(arn, "aws", REGION, OTHER_ACCOUNT));
        assertEquals(Map.of(), groups.parameterGroupTags(arn, "aws", "eu-west-1", ACCOUNT));
        assertEquals(Map.of(), groups.parameterGroupTags(arn, "aws-cn", REGION, ACCOUNT));
        assertEquals(Map.of(), groups.parameterGroupTags(arn.replace(REGION, "eu-west-1"), "aws", "eu-west-1",
                ACCOUNT));
        assertEquals(Map.of(), groups.parameterGroupTags(arn + "/more", "aws", REGION, ACCOUNT));
        assertEquals(Map.of(), groups.parameterGroupTags("*", "aws", REGION, ACCOUNT));
        assertEquals(Map.of(), groups.parameterGroupTags(null, "aws", REGION, ACCOUNT));
    }

    // Catches: a request allowed, as its group seems untagged, while a reset empties the stores.
    @Test
    void aResetHoldsOffChangesAndIamsReads() {
        String arn = parameterGroup("orders", Map.of("team", "blue")).arn();
        groups.beforeReset();

        for (Executable call : List.<Executable>of(
                () -> parameterGroup("late", Map.of()),
                () -> subnetGroup("late"),
                () -> groups.updateParameterGroup("orders", List.of(Map.entry("timeout", "20")), REGION),
                () -> groups.tags("parametergroup", "orders", REGION, tags -> Map.of("team", "red")),
                () -> groups.parameterGroupTags(arn, "aws", REGION, ACCOUNT),
                () -> groups.storedTags(ACCOUNT, "subnetgroup", "orders", REGION))) {
            assertEquals(503, assertThrows(AwsException.class, call).getHttpStatus());
        }

        groups.afterReset();
        assertEquals(Map.of("team", "blue"), groups.parameterGroupTags(arn, "aws", REGION, ACCOUNT));
        assertFalse(groups.describeParameterGroups(null, REGION).stream().anyMatch(group -> group.name().equals("late")));
        assertEquals("late", subnetGroup("late").name());
    }

    @Test
    void aParameterGroupsTagHasAwssLengths() {
        parameterGroup("orders", Map.of("k".repeat(128), "v".repeat(256)));

        assertFault("InvalidParameterValueException", () -> parameterGroup("long-key", Map.of("k".repeat(129), "v")));
        assertFault("InvalidParameterValueException", () -> groups.tags("parametergroup", "orders", REGION,
                tags -> Map.of("k", "v".repeat(257))));
        assertFault("InvalidParameterValueException", () -> groups.tags("parametergroup", "orders", REGION,
                tags -> Map.of("", "v")));
        assertEquals(Map.of("k".repeat(128), "v".repeat(256)),
                groups.storedTags(ACCOUNT, "parametergroup", "orders", REGION));
    }

    @Test
    void aBlankNamesNoGroupAndDoesNotListThem() {
        assertEquals("ParameterGroupNotFoundFault", assertThrows(AwsException.class,
                () -> groups.describeParameterGroups(" ", REGION)).getErrorCode());
        assertEquals("SubnetGroupNotFoundFault", assertThrows(AwsException.class,
                () -> groups.describeSubnetGroups(" ", REGION)).getErrorCode());
        assertFalse(groups.describeParameterGroups("", REGION).isEmpty());
    }

    /** An earlier Floci took a negative slowlog-log-slower-than for Redis 6, and lua-time-limit at all. */
    @Test
    void aRollbackPutsParametersBackThatAnUpdateCannotSet() {
        groups.createParameterGroup("older", "memorydb_redis6", null, Map.of("team", "blue"), REGION);
        Map<String, String> before = Map.of("slowlog-log-slower-than", "-1", "lua-time-limit", "20");
        before.forEach((name, value) -> assertThrows(AwsException.class,
                () -> groups.updateParameterGroup("older", List.of(Map.entry(name, value)), REGION)));

        groups.restoreParameters("older", before, REGION);

        ParameterGroup restored = groups.describeParameterGroups("older", REGION).getFirst();
        assertEquals(before, restored.parameters());
        assertEquals(Map.of("team", "blue"), restored.tags());
    }

    @Test
    void aDefaultParameterGroupIsReadWithoutBeingStored() {
        assertEquals(Map.of(), groups.tags("parametergroup", "default.memorydb-redis7", REGION, tags -> tags)
                .orElseThrow());
        assertTrue(groups.tags("parametergroup", "absent", REGION, tags -> tags).isEmpty());
        assertEquals(1, groups.describeParameterGroups(null, REGION).stream()
                .filter(group -> group.name().equals("default.memorydb-redis7")).count());
    }

    private ParameterGroup parameterGroup(String name, Map<String, String> tags) {
        return groups.createParameterGroup(name, FAMILY, null, tags, REGION);
    }

    private SubnetGroup subnetGroup(String name) {
        return groups.createSubnetGroup(name, null, List.of(first), Map.of(), REGION);
    }

    private SubnetGroup subnetsOf(String name) {
        return groups.describeSubnetGroups(name, REGION).getFirst();
    }

    private static List<String> identifiers(SubnetGroup group) {
        return group.subnets().stream().map(SubnetGroup.Member::identifier).toList();
    }

    private static String assertFault(String code, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        return refused.getMessage();
    }
}
