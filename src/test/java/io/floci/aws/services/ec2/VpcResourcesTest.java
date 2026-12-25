package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ContainerVpcSource.Told;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.common.docker.WorkloadGroups;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

/** {@link VpcResources} over a real {@link Ec2Service}: the VPC of a resource or a workload, by what named it. */
class VpcResourcesTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";

    private final RequestContext context = new RequestContext();
    private Ec2Service service;
    private VpcResources resources;
    private String vpc;
    private String subnet;

    @BeforeEach
    void setUp() {
        context.setAccountId(ACCOUNT);
        service = Ec2ServiceFixtures.mockModeService(context, mock(RamService.class));
        resources = new VpcResources(service);
        vpc = service.createVpc(REGION, "10.61.0.0/16", false).getVpcId();
        subnet = service.createSubnet(REGION, vpc, "10.61.1.0/24", REGION + "a").getSubnetId();
    }

    @Test
    void theSubnetsTellTheVpcWhereNoneIsNamed() {
        assertEquals(VpcResource.in(owner(vpc), List.of(subnet)), resources.in(ACCOUNT, REGION, null, List.of(subnet)));
        assertEquals(VpcResource.in(owner(vpc), List.of(subnet)),
                resources.in(ACCOUNT, REGION, " ", Arrays.asList(null, "", subnet)));
        assertEquals(VpcResource.in(owner(vpc), List.of()), resources.in(ACCOUNT, REGION, vpc, null));
    }

    @Test
    void withNeitherItIsInTheDefaultVpc() {
        String defaultVpc = service.describeVpcs(REGION, List.of(), Map.of("is-default", List.of("true"))).getFirst()
                .getVpcId();

        assertEquals(owner(defaultVpc), resources.vpcOf(ACCOUNT, REGION, null, List.of()));
        assertEquals(owner(defaultVpc), resources.vpcOf(ACCOUNT, REGION, "", null));
    }

    // Catches: a workload in the default VPC refused by the resources there until an EC2 call creates that VPC.
    @Test
    void theDefaultVpcIsToldBeforeAnyEc2CallCreatesIt() {
        VpcNetworkOwner workload = resources.vpcOf(OTHER_ACCOUNT, "eu-west-1", null, List.of());

        assertEquals(VpcResource.in(workload, List.of()), resources.in(OTHER_ACCOUNT, "eu-west-1", null, List.of()));
        context.setAccountId(OTHER_ACCOUNT);
        String created = service.describeVpcs("eu-west-1", List.of(), Map.of("is-default", List.of("true"))).getFirst()
                .getVpcId();
        assertEquals(new VpcNetworkOwner(OTHER_ACCOUNT, "eu-west-1", created), workload);
    }

    // Catches: a resource whose subnets tell no VPC, or two, taken for one of the default VPC or for a public one.
    @Test
    void whatCannotBeToldIsUnknown() {
        String second = service.createVpc(REGION, "10.62.0.0/16", false).getVpcId();
        String otherSubnet = service.createSubnet(REGION, second, "10.62.1.0/24", REGION + "a").getSubnetId();

        assertSame(VpcResource.UNKNOWN, resources.in(ACCOUNT, REGION, null, List.of("subnet-gone")));
        assertSame(VpcResource.UNKNOWN, resources.in(ACCOUNT, REGION, null, List.of(subnet, otherSubnet)));
        assertSame(VpcResource.UNKNOWN, resources.in(null, REGION, vpc, List.of(subnet)));
        assertSame(VpcResource.UNKNOWN, resources.in(ACCOUNT, " ", vpc, List.of(subnet)));
        assertSame(VpcResource.UNKNOWN, resources.inAnyVpcOf(ACCOUNT, null));
        assertSame(VpcResource.UNKNOWN, resources.inAnyVpcOf("", REGION));
        assertEquals(VpcResource.inAnyVpcOf(ACCOUNT, REGION), resources.inAnyVpcOf(ACCOUNT, REGION));
    }

    // Catches: a resource in a subnet another account shares with its own taken to be in a VPC of its own account,
    // which no workload of the VPC would then reach.
    @Test
    void aSharedVpcIsItsOwnersWhicheverAccountsResourceIsInIt() {
        assertEquals(VpcResource.in(owner(vpc), List.of()), resources.in(OTHER_ACCOUNT, REGION, vpc, List.of()));
        assertEquals(VpcResource.in(owner(vpc), List.of(subnet)),
                resources.in(OTHER_ACCOUNT, REGION, null, List.of(subnet)));
    }

    // Catches: a workload let into another account's VPC because its request named that VPC or a subnet of it.
    @Test
    void aWorkloadIsInNoVpcOfAnotherAccountByNamingIt() {
        assertEquals(owner(vpc), resources.vpcOf(ACCOUNT, REGION, vpc, List.of()));
        assertEquals(owner(vpc), resources.vpcOf(ACCOUNT, REGION, null, List.of(subnet)));

        assertSame(VpcNetworkOwner.UNKNOWN, resources.vpcOf(OTHER_ACCOUNT, REGION, vpc, List.of()));
        assertSame(VpcNetworkOwner.UNKNOWN, resources.vpcOf(OTHER_ACCOUNT, REGION, vpc, List.of(subnet)));
        assertSame(VpcNetworkOwner.UNKNOWN, resources.vpcOf(OTHER_ACCOUNT, REGION, null, List.of(subnet)));
        assertSame(VpcNetworkOwner.UNKNOWN, resources.vpcOf(ACCOUNT, REGION, "vpc-gone", List.of()));
    }

    // Catches: a build let into the VPC its project names, though the project's subnet is in another.
    @Test
    void aWorkloadThatNamesAVpcWithSubnetsOfAnotherIsInNeither() {
        String second = service.createVpc(REGION, "10.62.0.0/16", false).getVpcId();
        String otherSubnet = service.createSubnet(REGION, second, "10.62.1.0/24", REGION + "a").getSubnetId();

        assertSame(VpcNetworkOwner.UNKNOWN, resources.vpcOf(ACCOUNT, REGION, vpc, List.of(otherSubnet)));
        assertSame(VpcNetworkOwner.UNKNOWN, resources.vpcOf(ACCOUNT, REGION, vpc, List.of(subnet, otherSubnet)));
        assertSame(VpcNetworkOwner.UNKNOWN, resources.vpcOf(ACCOUNT, REGION, vpc, List.of("subnet-gone")));
        assertEquals(owner(vpc), resources.vpcOf(ACCOUNT, REGION, vpc, List.of(subnet, subnet)));
        assertEquals(owner(second), resources.vpcOf(ACCOUNT, REGION, second, List.of(otherSubnet)));
    }

    // Catches: a warning for each connection to a resource whose subnet group is gone.
    @Test
    void aMissingSubnetGroupIsWarnedOfOnceForEachResource() {
        List<String> warnings = LogCapture.formattedFromThisThread(VpcResources.class, () -> {
            for (int i = 0; i < 3; i++) {
                assertSame(VpcResource.UNKNOWN, resources.withoutItsSubnetGroup("cluster one", "gone"));
            }
            resources.withoutItsSubnetGroup("cluster two", "gone");
        });

        assertEquals(2, warnings.size(), warnings.toString());
        assertEquals("cluster one names the subnet group gone, which does not exist, so its VPC cannot be told and"
                + " no workload in a VPC can connect to it. Create the subnet group to let its VPC in",
                warnings.getFirst());
    }

    // Catches: a default VPC that was deleted and made again taken for the first one.
    @Test
    void aDefaultVpcMadeAgainIsTheDefaultVpc() {
        String before = service.resolveDefaultVpcId(REGION);
        String again = Ec2ServiceFixtures.replaceDefaultVpc(service, REGION);

        assertNotEquals(before, again);
        assertEquals(again, service.resolveDefaultVpcId(REGION));
        assertEquals(owner(again), resources.vpcOf(ACCOUNT, REGION, null, List.of()));
        assertEquals(VpcResource.in(owner(again), List.of()), resources.in(ACCOUNT, REGION, null, List.of()));
        assertNotEquals(again, resources.vpcOf(OTHER_ACCOUNT, REGION, null, List.of()).vpcId());
    }

    @Test
    void anInstancesContainerIsInTheInstancesVpc() {
        Instance instance = service.runInstances(REGION, "ami-12345678", "t3.micro", 1, 1, null, List.of(), subnet,
                null, List.of(), null, null).getInstances().getFirst();
        Map<String, String> labels = ContainerStorageHelper.resourceIdentityLabels("ec2", instance.getInstanceId(),
                ACCOUNT, REGION);

        instance.setSecurityGroups(List.of(new GroupIdentifier("sg-1", "web")));
        assertEquals(Optional.of(new Told(owner(vpc), WorkloadGroups.of(ACCOUNT, List.of("sg-1")))),
                resources.vpcOfContainer("container", labels));
        assertEquals(Optional.empty(), resources.vpcOfContainer("container", ContainerStorageHelper
                .resourceIdentityLabels("rds", instance.getInstanceId(), ACCOUNT, REGION)));
        assertEquals(Optional.empty(), resources.vpcOfContainer("container", Map.of()));

        instance.setVpcId(null);
        instance.setSubnetId(null);
        assertEquals(Optional.of(Told.NO_VPC), resources.vpcOfContainer("container", labels));
    }

    // Catches: a container that outlived its instance's record taken for one in no VPC, which is admitted everywhere.
    @Test
    void theVpcOfAnInstancesContainerWithoutARecordCannotBeTold() {
        String instanceId = service.runInstances(REGION, "ami-12345678", "t3.micro", 1, 1, null, List.of(), subnet,
                null, List.of(), null, null).getInstances().getFirst().getInstanceId();

        assertEquals(Optional.of(Told.UNKNOWN), resources.vpcOfContainer("container", ContainerStorageHelper
                .resourceIdentityLabels("ec2", "i-gone", ACCOUNT, REGION)));
        assertEquals(Optional.of(Told.UNKNOWN), resources.vpcOfContainer("container", ContainerStorageHelper
                .resourceIdentityLabels("ec2", instanceId, OTHER_ACCOUNT, REGION)));
    }

    private static VpcNetworkOwner owner(String vpc) {
        return new VpcNetworkOwner(ACCOUNT, REGION, vpc);
    }
}
