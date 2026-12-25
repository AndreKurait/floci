package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a participant may do with a subnet another account shares through AWS RAM that runs instances: launch into it
 * with groups of its own, hold addresses in the owner's range that the owner never hands out again, and keep the owner
 * from deleting the subnet or the VPC while what it made is there.
 */
class Ec2RamSharedLaunchTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "333333333333";
    private static final String PARTICIPANT = "444444444444";
    private static final String OUTSIDER = "555555555555";
    private static final String VPC = "vpc-0aaaaaaaaaaaaaaa1";
    private static final String DEFAULT_VPC = "vpc-0aaaaaaaaaaaaaaa3";
    private static final String SHARED = "subnet-0bbbbbbbbbbbbbbb1";
    private static final String NOT_SHARED = "subnet-0bbbbbbbbbbbbbbb2";
    private static final String IN_DEFAULT_VPC = "subnet-0bbbbbbbbbbbbbbb4";

    private RequestContext context;
    private RamService ramService;
    private Ec2Service service;

    @BeforeEach
    void setUp() {
        context = new RequestContext();
        context.setAccountId(PARTICIPANT);
        // The model's Instance takes the simple name here.
        jakarta.enterprise.inject.Instance<RequestContext> contexts = Ec2ServiceFixtures.requestContexts(context);

        InMemoryStorageFactory storage = new InMemoryStorageFactory(OWNER, contexts);
        AccountAwareStorageBackend<Vpc> vpcs = storage.create("ec2", "ec2-vpcs.json",
                new TypeReference<Map<String, Vpc>>() {});
        vpcs.putForAccount(OWNER, key(VPC), vpc(VPC, "10.60.0.0/16", false));
        vpcs.putForAccount(OWNER, key(DEFAULT_VPC), vpc(DEFAULT_VPC, "172.31.0.0/16", true));
        AccountAwareStorageBackend<Subnet> subnets = storage.create("ec2", "ec2-subnets.json",
                new TypeReference<Map<String, Subnet>>() {});
        subnets.putForAccount(OWNER, key(SHARED), subnet(SHARED, VPC, "10.60.1.0/24"));
        subnets.putForAccount(OWNER, key(NOT_SHARED), subnet(NOT_SHARED, VPC, "10.60.2.0/24"));
        subnets.putForAccount(OWNER, key(IN_DEFAULT_VPC), subnet(IN_DEFAULT_VPC, DEFAULT_VPC, "172.31.1.0/24"));

        ramService = mock(RamService.class);
        when(ramService.resourceArnsSharedWithinOrganization(PARTICIPANT, REGION))
                .thenReturn(Set.of(arn(SHARED), arn(IN_DEFAULT_VPC)));
        service = Ec2ServiceFixtures.mockModeService(storage, contexts, ramService);
    }

    @Test
    void aParticipantLaunchesIntoTheSharedSubnetWithAGroupOfItsOwn() {
        String group = groupOf(PARTICIPANT, "mine");

        Instance launched = launch(group, SHARED);

        assertEquals(SHARED, launched.getSubnetId());
        assertEquals(VPC, launched.getVpcId());
        assertEquals(REGION + "a", launched.getPlacement().getAvailabilityZone());
        assertTrue(inSubnet(launched.getPrivateIpAddress(), "10.60.1."), launched.getPrivateIpAddress());
        assertEquals(List.of(group), launched.getSecurityGroups().stream().map(GroupIdentifier::getGroupId).toList());
        assertEquals(List.of(launched.getInstanceId()), instanceIdsSeenBy(PARTICIPANT));
    }

    @Test
    void theOwnerNeitherSeesNorTouchesWhatTheParticipantRuns() {
        Instance launched = launch(groupOf(PARTICIPANT, "mine"), SHARED);

        assertEquals(List.of(), instanceIdsSeenBy(OWNER));
        context.setAccountId(OWNER);
        assertEquals("InvalidInstanceID.NotFound", assertThrows(AwsException.class,
                () -> service.terminateInstances(REGION, List.of(launched.getInstanceId()))).getErrorCode());
        context.setAccountId(PARTICIPANT);
        assertEquals(List.of(launched.getInstanceId()), instanceIdsSeenBy(PARTICIPANT));
    }

    @Test
    void theOwnerAndTheParticipantNeverHoldTheSameAddress() {
        String owners = groupOf(OWNER, "owners");
        String mine = groupOf(PARTICIPANT, "mine");
        Set<String> addresses = new HashSet<>();

        for (int round = 0; round < 3; round++) {
            context.setAccountId(PARTICIPANT);
            assertTrue(addresses.add(launch(mine, SHARED).getPrivateIpAddress()));
            context.setAccountId(OWNER);
            assertTrue(addresses.add(launch(owners, SHARED).getPrivateIpAddress()));
        }

        assertEquals(6, addresses.size());
        assertEquals(251 - 6, service.describeSubnetsWithShared(REGION, List.of(SHARED), List.of()).getFirst()
                .getAvailableIpAddressCount());
    }

    @Test
    void aLaunchNamingNoGroupIsRefusedForTheOwnersDefaultGroupIsNotTheParticipants() {
        AwsException refused = assertThrows(AwsException.class, () -> launch(null, SHARED));

        assertEquals("InvalidGroup.NotFound", refused.getErrorCode());
        assertEquals(List.of(), instanceIdsSeenBy(PARTICIPANT));
    }

    @Test
    void aLaunchNamingAGroupOfTheOwnerIsRefused() {
        String owners = groupOf(OWNER, "owners");
        context.setAccountId(PARTICIPANT);

        assertEquals("InvalidGroup.NotFound", assertThrows(AwsException.class,
                () -> launch(owners, SHARED)).getErrorCode());
        assertEquals(List.of(), instanceIdsSeenBy(PARTICIPANT));
    }

    @Test
    void aSubnetNobodySharedWithTheCallerStaysUnusable() {
        String mine = groupOf(PARTICIPANT, "mine");

        for (String hidden : List.of(NOT_SHARED, IN_DEFAULT_VPC)) {
            assertEquals("InvalidSubnetID.NotFound", assertThrows(AwsException.class,
                    () -> launch(mine, hidden)).getErrorCode());
        }
        context.setAccountId(OUTSIDER);
        assertEquals("InvalidSubnetID.NotFound", assertThrows(AwsException.class,
                () -> launch(null, SHARED)).getErrorCode());
    }

    @Test
    void aGroupCanBeMadeOnlyInAVpcWithASubnetSharedWithTheCaller() {
        SecurityGroup made = service.createSecurityGroup(REGION, "mine", "of the participant", VPC);

        assertEquals(VPC, made.getVpcId());
        assertEquals(PARTICIPANT, made.getOwnerId());
        assertEquals("InvalidVpcID.NotFound", assertThrows(AwsException.class,
                () -> service.createSecurityGroup(REGION, "mine", "elsewhere", DEFAULT_VPC)).getErrorCode());
        context.setAccountId(OUTSIDER);
        assertEquals("InvalidVpcID.NotFound", assertThrows(AwsException.class,
                () -> service.createSecurityGroup(REGION, "mine", "outsider", VPC)).getErrorCode());
        context.setAccountId(OWNER);
        assertEquals(List.of(), service.describeSecurityGroups(REGION, List.of(made.getGroupId()), List.of(),
                Map.of()));
    }

    @Test
    void theOwnerCannotDeleteTheSubnetOrTheVpcWhileTheParticipantRunsInstancesInIt() {
        Instance launched = launch(groupOf(PARTICIPANT, "mine"), SHARED);

        context.setAccountId(OWNER);
        assertEquals("DependencyViolation", assertThrows(AwsException.class,
                () -> service.deleteSubnet(REGION, SHARED)).getErrorCode());
        assertEquals("DependencyViolation", assertThrows(AwsException.class,
                () -> service.deleteVpc(REGION, VPC)).getErrorCode());

        context.setAccountId(PARTICIPANT);
        service.terminateInstances(REGION, List.of(launched.getInstanceId()));
        context.setAccountId(OWNER);
        service.deleteSubnet(REGION, SHARED);
        assertFalse(service.describeSubnets(REGION, List.of(), Map.of()).stream()
                .anyMatch(found -> SHARED.equals(found.getSubnetId())));
    }

    @Test
    void theOwnerCannotDeleteTheVpcWhileAParticipantGroupIsInIt() {
        service.createSecurityGroup(REGION, "mine", "of the participant", VPC);

        context.setAccountId(OWNER);
        service.deleteSubnet(REGION, SHARED);
        service.deleteSubnet(REGION, NOT_SHARED);
        assertEquals("DependencyViolation", assertThrows(AwsException.class,
                () -> service.deleteVpc(REGION, VPC)).getErrorCode());
    }

    @Test
    void onceTheShareEndsTheParticipantKeepsWhatItRunsButLaunchesNoMore() {
        String mine = groupOf(PARTICIPANT, "mine");
        Instance launched = launch(mine, SHARED);
        when(ramService.resourceArnsSharedWithinOrganization(PARTICIPANT, REGION)).thenReturn(Set.of());

        assertEquals("InvalidSubnetID.NotFound", assertThrows(AwsException.class,
                () -> launch(mine, SHARED)).getErrorCode());
        assertEquals(List.of(launched.getInstanceId()), instanceIdsSeenBy(PARTICIPANT));
        service.stopInstances(REGION, List.of(launched.getInstanceId()));
        service.startInstances(REGION, List.of(launched.getInstanceId()));
        context.setAccountId(OWNER);
        assertEquals("DependencyViolation", assertThrows(AwsException.class,
                () -> service.deleteSubnet(REGION, SHARED)).getErrorCode());
        context.setAccountId(PARTICIPANT);
        service.terminateInstances(REGION, List.of(launched.getInstanceId()));
        context.setAccountId(OWNER);
        service.deleteSubnet(REGION, SHARED);
    }

    @Test
    void theVpcOfASharedSubnetHasItsOwnersArnAndAccountForTheParticipant() {
        assertEquals(Optional.of(vpcArn(VPC)), service.sharedResourceArn(PARTICIPANT, REGION, "vpc", VPC));
        assertEquals(Optional.of(OWNER), service.sharedOwnerAccount(REGION, "vpc", VPC));
    }

    @Test
    void theOwnerAndAnAccountWithNoShareFindNoOwnerOfThatVpc() {
        context.setAccountId(OWNER);
        assertEquals(Optional.empty(), service.sharedOwnerAccount(REGION, "vpc", VPC));
        context.setAccountId(OUTSIDER);
        assertEquals(Optional.empty(), service.sharedOwnerAccount(REGION, "vpc", VPC));
    }

    @Test
    void aVpcIsSharedNoFurtherThanOneOfItsSubnetsIs() {
        assertEquals(Optional.empty(), service.sharedOwnerAccount(REGION, "vpc", DEFAULT_VPC));
        // RAM takes any ARN, the VPC's too, and a share of that names no subnet.
        when(ramService.resourceArnsSharedWithinOrganization(OUTSIDER, REGION))
                .thenReturn(Set.of(vpcArn(VPC), vpcArn(DEFAULT_VPC)));
        context.setAccountId(OUTSIDER);
        assertEquals(Optional.empty(), service.sharedOwnerAccount(REGION, "vpc", VPC));
        assertEquals(Optional.empty(), service.sharedResourceArn(OUTSIDER, REGION, "vpc", VPC));
    }

    @Test
    void theOwnerOfASharedSubnetIsTheAccountStoringIt() {
        when(ramService.isResourceSharedWithAccount(arn(SHARED), PARTICIPANT, REGION)).thenReturn(true);

        assertEquals(Optional.of(OWNER), service.sharedOwnerAccount(REGION, "subnet", SHARED));
        assertEquals(Optional.empty(), service.sharedOwnerAccount(REGION, "subnet", NOT_SHARED));
        context.setAccountId(OWNER);
        assertEquals(Optional.empty(), service.sharedOwnerAccount(REGION, "subnet", SHARED));
    }

    @Test
    void onlyASubnetOrAVpcHasAnOwnerOfItsShare() {
        String group = groupOf(OWNER, "owners");
        context.setAccountId(PARTICIPANT);

        assertEquals(Optional.empty(), service.sharedOwnerAccount(REGION, "security-group", group));
        assertEquals(Optional.empty(), service.sharedOwnerAccount(REGION, "instance", "i-0aaaaaaaaaaaaaaa1"));
    }

    private Instance launch(String groupId, String subnetId) {
        return service.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null,
                groupId == null ? List.of() : List.of(groupId), subnetId, null, List.of(), null, null)
                .getInstances().getFirst();
    }

    /** A group made in the shared VPC by {@code account}, which the service then answers as that account again. */
    private String groupOf(String account, String name) {
        context.setAccountId(account);
        return service.createSecurityGroup(REGION, name, "of " + account, VPC).getGroupId();
    }

    private List<String> instanceIdsSeenBy(String account) {
        String before = context.getAccountId();
        context.setAccountId(account);
        try {
            return service.describeInstances(REGION, List.of(), Map.of()).stream()
                    .flatMap(reservation -> reservation.getInstances().stream())
                    .filter(found -> !"terminated".equals(found.getState().getName()))
                    .map(Instance::getInstanceId).toList();
        } finally {
            context.setAccountId(before);
        }
    }

    private static boolean inSubnet(String address, String prefix) {
        return address != null && address.startsWith(prefix);
    }

    private static String key(String id) {
        return REGION + "::" + id;
    }

    private static String arn(String subnetId) {
        return AwsArnUtils.Arn.of("ec2", REGION, OWNER, "subnet/" + subnetId).toString();
    }

    private static String vpcArn(String vpcId) {
        return AwsArnUtils.Arn.of("ec2", REGION, OWNER, "vpc/" + vpcId).toString();
    }

    private static Vpc vpc(String id, String cidr, boolean isDefault) {
        Vpc vpc = new Vpc();
        vpc.setVpcId(id);
        vpc.setCidrBlock(cidr);
        vpc.setState("available");
        vpc.setRegion(REGION);
        vpc.setOwnerId(OWNER);
        vpc.setDefault(isDefault);
        vpc.setTags(new ArrayList<>(List.of(new Tag("Name", "owners-vpc"))));
        return vpc;
    }

    private static Subnet subnet(String id, String vpcId, String cidr) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(id);
        subnet.setVpcId(vpcId);
        subnet.setCidrBlock(cidr);
        subnet.setState("available");
        subnet.setAvailabilityZone(REGION + "a");
        subnet.setAvailabilityZoneId("use1-az1");
        subnet.setRegion(REGION);
        subnet.setOwnerId(OWNER);
        subnet.setSubnetArn(arn(id));
        subnet.setTags(new ArrayList<>(List.of(new Tag("Name", "owners-secret"))));
        return subnet;
    }
}
