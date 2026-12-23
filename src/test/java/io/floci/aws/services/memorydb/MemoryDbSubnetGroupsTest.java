package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcResources;
import io.floci.aws.services.ec2.model.Subnet;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link MemoryDbSubnetGroups} over a real {@link Ec2Service}: which VPC a group, and so a cluster, is in. */
class MemoryDbSubnetGroupsTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";

    private Ec2Service ec2;
    private MemoryDbSubnetGroups groups;
    private String vpc;
    private String first;
    private String second;

    @BeforeEach
    void setUp() {
        ec2 = Ec2ServiceFixtures.mockModeService();
        groups = new MemoryDbSubnetGroups(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), ec2,
                new VpcResources(ec2));
        vpc = ec2.createVpc(REGION, "10.61.0.0/16", false).getVpcId();
        first = ec2.createSubnet(REGION, vpc, "10.61.1.0/24", REGION + "a").getSubnetId();
        second = ec2.createSubnet(REGION, vpc, "10.61.2.0/24", REGION + "b").getSubnetId();
    }

    @Test
    void aGroupIsInTheVpcOfItsSubnetsAndStoredInLowerCase() {
        SubnetGroup created = groups.create("Orders-Cache", "Testing", List.of(second, first), Map.of("team", "a"),
                REGION);

        assertEquals("orders-cache", created.getName());
        assertEquals("arn:aws:memorydb:us-east-1:" + ACCOUNT + ":subnetgroup/orders-cache", created.getArn());
        assertEquals("Testing", created.getDescription());
        assertEquals(vpc, created.getVpcId());
        assertEquals(List.of(Map.entry(second, REGION + "b"), Map.entry(first, REGION + "a")),
                List.copyOf(created.getSubnetAvailabilityZones().entrySet()));
        assertEquals(List.of(created), List.copyOf(groups.describe("ORDERS-cache", REGION)));
        assertFault("SubnetGroupNotFoundFault", () -> groups.describe("orders-cache", "eu-west-1"));
    }

    @Test
    void aGroupThatIsThereIsNotCreatedAgain() {
        groups.create("orders", null, List.of(first), Map.of(), REGION);

        assertFault("SubnetGroupAlreadyExistsFault", () -> groups.create("ORDERS", null, List.of(first), Map.of(),
                REGION));
        assertFault("SubnetGroupAlreadyExistsFault", () -> groups.create("Default", null, List.of(first), Map.of(),
                REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "1orders", "orders-", "orders--cache", "orders_cache", "orders\n"})
    void aNameMemoryDbDoesNotTakeIsRefused(String name) {
        assertFault("InvalidParameterValueException", () -> groups.create(name, null, List.of(first), Map.of(),
                REGION));
    }

    // Catches: a group, and so its clusters, in a VPC that its subnets do not tell, or in two.
    @Test
    void aGroupTakesOnlySubnetsThatAreThereInOneVpc() {
        String other = ec2.createVpc(REGION, "10.62.0.0/16", false).getVpcId();
        String elsewhere = ec2.createSubnet(REGION, other, "10.62.1.0/24", REGION + "a").getSubnetId();

        assertFault("InvalidParameterValueException", () -> groups.create("g", null, List.of(), Map.of(), REGION));
        assertEquals("The provided input subnet ids are invalid : [subnet-gone].",
                assertFault("InvalidParameterValueException",
                        () -> groups.create("g", null, List.of(first, "subnet-gone"), Map.of(), REGION)));
        assertFault("InvalidSubnet", () -> groups.create("g", null, List.of(first, elsewhere), Map.of(), REGION));

        groups.create("orders", "before", List.of(first), Map.of(), REGION);
        assertFault("InvalidSubnet", () -> groups.update("orders", "after", List.of(elsewhere), REGION));
        assertEquals("before", groups.get("orders", REGION).getDescription());
        assertEquals(List.of(first), List.copyOf(groups.get("orders", REGION).getSubnetAvailabilityZones().keySet()));
    }

    @Test
    void anUpdateLeavesWhatItDoesNotName() {
        groups.create("orders", "before", List.of(first), Map.of("team", "a"), REGION);

        SubnetGroup described = groups.update("orders", "after", List.of(), REGION);
        assertEquals("after", described.getDescription());
        assertEquals(List.of(first), List.copyOf(described.getSubnetAvailabilityZones().keySet()));

        SubnetGroup placed = groups.update("orders", null, List.of(second), REGION);
        assertEquals("after", placed.getDescription());
        assertEquals(List.of(second), List.copyOf(placed.getSubnetAvailabilityZones().keySet()));
        assertEquals(Map.of("team", "a"), placed.getTags());

        assertEquals("No modifications were requested.", assertFault("InvalidParameterValueException",
                () -> groups.update("orders", null, List.of(), REGION)));
    }

    @Test
    void theDefaultGroupIsTheDefaultVpcsAndStays() {
        List<Subnet> subnets = ec2.describeSubnets(REGION, List.of(), Map.of("default-for-az", List.of("true")));
        groups.create("a-first", null, List.of(first), Map.of(), REGION);

        SubnetGroup standard = groups.describe(null, REGION).iterator().next();
        assertEquals("default", standard.getName());
        assertEquals(subnets.getFirst().getVpcId(), standard.getVpcId());
        assertEquals(subnets.stream().map(Subnet::getSubnetId).sorted().toList(),
                List.copyOf(standard.getSubnetAvailabilityZones().keySet()));
        assertFault("InvalidParameterValueException", () -> groups.delete("default", REGION, () -> false));

        groups.update("default", "ours", List.of(), REGION);
        assertEquals(List.of("default", "a-first"),
                groups.describe(null, REGION).stream().map(SubnetGroup::getName).toList());
        assertEquals("ours", groups.get("default", REGION).getDescription());
    }

    // Catches: a cluster of the default group reached from the VPC that was the default one before.
    @Test
    void theDefaultGroupFollowsADefaultVpcMadeAgain() {
        SubnetGroup before = groups.update("default", "ours", List.of(), REGION);
        before.setTags(Map.of("team", "a"));
        groups.save(before, REGION);
        assertEquals(VpcResource.in(new VpcNetworkOwner(ACCOUNT, REGION, before.getVpcId()),
                List.copyOf(before.getSubnetAvailabilityZones().keySet())),
                groups.vpcOf(ACCOUNT, REGION, "cache", "default"));

        String again = Ec2ServiceFixtures.replaceDefaultVpc(ec2, REGION);
        VpcNetworkOwner owner = new VpcNetworkOwner(ACCOUNT, REGION, again);
        assertEquals(VpcResource.in(owner, List.of()), groups.vpcOf(ACCOUNT, REGION, "cache", "default"));
        Set<String> subnets = ec2.describeSubnets(REGION, List.of(), Map.of("vpc-id", List.of(again))).stream()
                .map(Subnet::getSubnetId).collect(Collectors.toSet());
        SubnetGroup now = groups.get("default", REGION);
        assertEquals(again, now.getVpcId());
        assertEquals(3, subnets.size());
        assertEquals(subnets, now.getSubnetAvailabilityZones().keySet());
        groups.save(now, REGION);
        assertEquals(VpcResource.in(owner, List.copyOf(now.getSubnetAvailabilityZones().keySet())),
                groups.vpcOf(ACCOUNT, REGION, "cache", "default"));
        assertEquals("ours", now.getDescription());
        assertEquals(Map.of("team", "a"), now.getTags());
    }

    // Catches: an IAM check of a request that names the default group creating the Region's default VPC.
    @Test
    void iamsReadOfTheDefaultGroupsTagsLeavesTheRegionAsItWas() {
        String region = "eu-west-1";
        String arn = "arn:aws:memorydb:eu-west-1:" + ACCOUNT + ":subnetgroup/default";
        String defaultVpc = Ec2Service.defaultVpcId(region, ACCOUNT);
        VpcResources vpcs = new VpcResources(ec2);

        assertEquals(Map.of(), groups.storedTags(arn, region));
        assertSame(VpcNetworkOwner.UNKNOWN, vpcs.vpcOf(ACCOUNT, region, defaultVpc, List.of()));

        SubnetGroup standard = groups.get("default", region);
        assertEquals(defaultVpc, vpcs.vpcOf(ACCOUNT, region, defaultVpc, List.of()).vpcId());
        standard.setTags(Map.of("team", "a"));
        groups.save(standard, region);
        assertEquals(Map.of("team", "a"), groups.storedTags(arn, region));
        assertEquals(Map.of(), groups.storedTags(arn.replace(ACCOUNT, "222222222222"), region));
    }

    // Catches: a cluster stored in a group that a concurrent request has just found unused, and deletes.
    @Test
    void aClusterIsStoredInAGroupOnlyWhileThatIsThere() {
        groups.create("orders", null, List.of(first), Map.of(), REGION);
        AtomicInteger stored = new AtomicInteger();

        groups.join("orders", REGION, () -> {
            assertTrue(Thread.holdsLock(groups), "a delete must wait for the cluster to be stored");
            stored.incrementAndGet();
        });
        groups.delete("orders", REGION, () -> !Thread.holdsLock(groups));
        assertFault("SubnetGroupNotFoundFault", () -> groups.join("orders", REGION, stored::incrementAndGet));
        assertEquals(1, stored.get());
    }

    @Test
    void aGroupIsDeletedOnceNoClusterIsInIt() {
        groups.create("orders", null, List.of(first), Map.of(), REGION);

        assertFault("SubnetGroupInUseFault", () -> groups.delete("orders", REGION, () -> true));
        assertEquals("orders", groups.delete("Orders", REGION, () -> false).getName());
        assertFault("SubnetGroupNotFoundFault", () -> groups.delete("orders", REGION, () -> false));
    }

    // Catches: a cluster in one VPC reached by the workloads of the account's others.
    @Test
    void aClusterIsInTheVpcOfItsGroup() {
        groups.create("orders", null, List.of(first), Map.of(), REGION);
        String defaultVpc = groups.get("default", REGION).getVpcId();

        assertEquals(VpcResource.in(new VpcNetworkOwner(ACCOUNT, REGION, vpc), List.of(first)),
                groups.vpcOf(ACCOUNT, REGION, "cache", "orders"));
        assertEquals(VpcResource.in(new VpcNetworkOwner(ACCOUNT, REGION, defaultVpc), List.of()),
                groups.vpcOf(ACCOUNT, REGION, "cache", "default"));
        assertSame(VpcResource.UNKNOWN, groups.vpcOf(ACCOUNT, REGION, "cache", "gone"));
        assertSame(VpcResource.UNKNOWN, groups.vpcOf("222222222222", REGION, "cache", "orders"));
        assertEquals(VpcResource.inAnyVpcOf(ACCOUNT, REGION), groups.vpcOf(ACCOUNT, REGION, "cache", null));
    }

    private static String assertFault(String code, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        return refused.getMessage();
    }
}
