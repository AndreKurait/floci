package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The subnets, and the VPCs they are in, that another account shares with the caller through AWS RAM: what
 * DescribeSubnets and DescribeVpcs answer for them, which VPC a new resource's subnet is in as a read tells it, and
 * that every other call still finds only the caller's own.
 */
class Ec2RamSharedSubnetTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "333333333333";
    private static final String PARTICIPANT = "444444444444";
    private static final String VPC = "vpc-0aaaaaaaaaaaaaaa1";
    private static final String OTHER_VPC = "vpc-0aaaaaaaaaaaaaaa2";
    private static final String DEFAULT_VPC = "vpc-0aaaaaaaaaaaaaaa3";
    private static final String SHARED = "subnet-0bbbbbbbbbbbbbbb1";
    private static final String NOT_SHARED = "subnet-0bbbbbbbbbbbbbbb2";
    private static final String IN_OTHER_VPC = "subnet-0bbbbbbbbbbbbbbb3";
    private static final String IN_DEFAULT_VPC = "subnet-0bbbbbbbbbbbbbbb4";

    private RequestContext context;
    private RamService ramService;
    private Ec2Service service;
    private InMemoryStorageFactory storage;
    private Instance<RequestContext> contexts;
    private AccountAwareStorageBackend<Vpc> vpcs;
    private AccountAwareStorageBackend<Subnet> subnets;

    @BeforeEach
    void setUp() {
        context = new RequestContext();
        context.setAccountId(PARTICIPANT);
        contexts = Ec2ServiceFixtures.requestContexts(context);

        storage = new InMemoryStorageFactory(OWNER, contexts);
        vpcs = storage.create("ec2", "ec2-vpcs.json", new TypeReference<Map<String, Vpc>>() {});
        vpcs.putForAccount(OWNER, key(VPC), vpc(VPC, "10.60.0.0/16", false));
        vpcs.putForAccount(OWNER, key(OTHER_VPC), vpc(OTHER_VPC, "10.61.0.0/16", false));
        vpcs.putForAccount(OWNER, key(DEFAULT_VPC), vpc(DEFAULT_VPC, "172.31.0.0/16", true));
        subnets = storage.create("ec2", "ec2-subnets.json", new TypeReference<Map<String, Subnet>>() {});
        subnets.putForAccount(OWNER, key(SHARED), subnet(SHARED, VPC, "10.60.1.0/24"));
        subnets.putForAccount(OWNER, key(NOT_SHARED), subnet(NOT_SHARED, VPC, "10.60.2.0/24"));
        subnets.putForAccount(OWNER, key(IN_OTHER_VPC), subnet(IN_OTHER_VPC, OTHER_VPC, "10.61.1.0/24"));
        subnets.putForAccount(OWNER, key(IN_DEFAULT_VPC), subnet(IN_DEFAULT_VPC, DEFAULT_VPC, "172.31.1.0/24"));

        ramService = mock(RamService.class);
        // AWS shares a subnet of the default VPC with nobody, so the share of one is only a mistaken record.
        when(ramService.resourceArnsSharedWithinOrganization(PARTICIPANT, REGION))
                .thenReturn(Set.of(arn(SHARED), arn(IN_DEFAULT_VPC)));
        service = Ec2ServiceFixtures.mockModeService(storage, contexts, ramService);
    }

    @Test
    void aParticipantSeesTheSharedSubnetAsItsOwnersWithoutTheTagsTheOwnerKeeps() {
        Subnet seen = service.describeSubnetsWithShared(REGION, List.of(SHARED), List.of()).getFirst();

        assertEquals(SHARED, seen.getSubnetId());
        assertEquals(VPC, seen.getVpcId());
        assertEquals(OWNER, seen.getOwnerId());
        assertEquals(arn(SHARED), seen.getSubnetArn());
        assertEquals(List.of(), seen.getTags());
        assertEquals(251, seen.getAvailableIpAddressCount());
        assertEquals(List.of("Name=owners-secret"), tags(ownersStoredSubnet(SHARED).getTags()));
    }

    @Test
    void aListingHoldsTheSharedSubnetAndNoOtherSubnetOfTheOwner() {
        Set<String> listed = ids(service.describeSubnetsWithShared(REGION, List.of(), List.of()));

        assertTrue(listed.contains(SHARED));
        assertFalse(listed.contains(NOT_SHARED));
        assertFalse(listed.contains(IN_OTHER_VPC));
        assertFalse(listed.contains(IN_DEFAULT_VPC));
        assertEquals(Set.of(SHARED), ids(service.describeSubnetsWithShared(REGION, List.of(),
                List.of(Map.entry("owner-id", List.of(OWNER))))));
        assertEquals(Set.of(), ids(service.describeSubnetsWithShared(REGION, List.of(),
                List.of(Map.entry("owner-id", List.of(OWNER)), Map.entry("vpc-id", List.of(OTHER_VPC))))));
    }

    @Test
    void aSubnetNobodyHasSharedWithTheCallerIsNotFound() {
        assertEquals(SHARED, service.requireSubnetOrShared(REGION, SHARED).getSubnetId());
        for (String hidden : List.of(NOT_SHARED, IN_OTHER_VPC, IN_DEFAULT_VPC, "subnet-0bbbbbbbbbbbbbbb9")) {
            assertEquals("InvalidSubnetID.NotFound", assertThrows(AwsException.class,
                    () -> service.requireSubnetOrShared(REGION, hidden)).getErrorCode());
            assertEquals(List.of(), service.describeSubnetsWithShared(REGION, List.of(hidden), List.of()));
        }
    }

    @Test
    void anAccountWithNoShareSeesNone() {
        context.setAccountId("555555555555");

        assertFalse(ids(service.describeSubnetsWithShared(REGION, List.of(), List.of())).contains(SHARED));
        assertEquals("InvalidSubnetID.NotFound", assertThrows(AwsException.class,
                () -> service.requireSubnetOrShared(REGION, SHARED)).getErrorCode());
    }

    @Test
    void aSubnetOfAnotherRegionIsNotSeen() {
        assertEquals(Set.of(), ids(service.describeSubnetsWithShared("us-west-2", List.of(SHARED), List.of())));
        verify(ramService).resourceArnsSharedWithinOrganization(PARTICIPANT, "us-west-2");
    }

    @Test
    void aListingAsksRamOnceHoweverManySubnetsOtherAccountsHold() {
        service.describeSubnetsWithShared(REGION, List.of(), List.of());

        verify(ramService).resourceArnsSharedWithinOrganization(PARTICIPANT, REGION);
        verify(ramService, never()).isResourceSharedWithinOrganization(anyString(), anyString(), anyString());
    }

    @Test
    void theVpcOfASharedSubnetIsReadForANewResourceAndNoOtherOfTheOwnersIs() {
        Map<String, String> read = service.vpcIdsOfSubnetsForNewResources(REGION,
                List.of(SHARED, NOT_SHARED, IN_OTHER_VPC, IN_DEFAULT_VPC, "subnet-0bbbbbbbbbbbbbbb9"));

        assertEquals(Map.of(SHARED, VPC), read);
    }

    @Test
    void theVpcOfTheCallersOwnSubnetIsReadAsWellAsThatOfASharedOne() {
        Subnet own = subnet("subnet-0bbbbbbbbbbbbbbb5", "vpc-0aaaaaaaaaaaaaaa5", "10.70.1.0/24");
        own.setOwnerId(PARTICIPANT);
        subnets.putForAccount(PARTICIPANT, key(own.getSubnetId()), own);

        assertEquals(Map.of(SHARED, VPC, own.getSubnetId(), "vpc-0aaaaaaaaaaaaaaa5"),
                service.vpcIdsOfSubnetsForNewResources(REGION, List.of(own.getSubnetId(), SHARED, NOT_SHARED)));
    }

    @Test
    void theOwnerReadsTheVpcOfEachOfItsOwnSubnets() {
        context.setAccountId(OWNER);

        assertEquals(Map.of(SHARED, VPC, IN_OTHER_VPC, OTHER_VPC, IN_DEFAULT_VPC, DEFAULT_VPC),
                service.vpcIdsOfSubnetsForNewResources(REGION, List.of(SHARED, IN_OTHER_VPC, IN_DEFAULT_VPC)));
    }

    @Test
    void aSubnetWhoseShareHasEndedIsNotReadForANewResource() {
        when(ramService.resourceArnsSharedWithinOrganization(PARTICIPANT, REGION)).thenReturn(Set.of());

        assertEquals(Map.of(), service.vpcIdsOfSubnetsForNewResources(REGION, List.of(SHARED)));
    }

    @Test
    void aSubnetOfAnotherRegionIsNotReadForANewResource() {
        assertEquals(Map.of(), service.vpcIdsOfSubnetsForNewResources("us-west-2", List.of(SHARED)));
    }

    @Test
    void noSubnetIdReadsNothingAndAsksRamNothing() {
        assertEquals(Map.of(), service.vpcIdsOfSubnetsForNewResources(REGION, List.of()));

        verify(ramService, never()).resourceArnsSharedWithinOrganization(anyString(), anyString());
    }

    @Test
    void readingTheVpcsStoresNoDefaultResourceWhereTheLookupOfTheSubnetsDoes() {
        service.vpcIdsOfSubnetsForNewResources(REGION, List.of(SHARED));

        assertEquals(List.of(), AccountAwareStorageBackend.readAllInAccount(subnets, PARTICIPANT, storeKey -> true));

        service.describeSubnetsForNewResources(REGION, List.of(SHARED));

        assertFalse(AccountAwareStorageBackend.readAllInAccount(subnets, PARTICIPANT, storeKey -> true).isEmpty());
    }

    @Test
    void aDefaultSubnetNotStoredYetIsReadInTheDefaultVpcTheListingWouldGiveItAndStoresNothing() {
        String defaultSubnet = Ec2Service.defaultSubnetId(REGION, "b", PARTICIPANT);
        String defaultVpc = Ec2Service.defaultVpcId(REGION, PARTICIPANT);

        assertEquals(Map.of(defaultSubnet, defaultVpc, SHARED, VPC),
                service.vpcIdsOfSubnetsForNewResources(REGION, List.of(defaultSubnet, SHARED)));
        assertEquals(List.of(), AccountAwareStorageBackend.readAllInAccount(subnets, PARTICIPANT, storeKey -> true));
        assertEquals(List.of(), AccountAwareStorageBackend.readAllInAccount(vpcs, PARTICIPANT, storeKey -> true));

        List<Subnet> listed = service.describeSubnetsForNewResources(REGION, List.of(defaultSubnet));
        assertEquals(List.of(defaultVpc), listed.stream().map(Subnet::getVpcId).toList());
        assertEquals(Map.of(defaultSubnet, defaultVpc),
                service.vpcIdsOfSubnetsForNewResources(REGION, List.of(defaultSubnet)));
    }

    @Test
    void aDefaultSubnetIsReadOnlyInTheRegionAndForTheAccountItsIdIsDerivedFrom() {
        String otherRegion = "us-west-2";

        assertEquals(Map.of(), service.vpcIdsOfSubnetsForNewResources(otherRegion,
                List.of(Ec2Service.defaultSubnetId(REGION, "a", PARTICIPANT))));
        assertEquals(Map.of(), service.vpcIdsOfSubnetsForNewResources(REGION, List.of(
                Ec2Service.defaultSubnetId(REGION, "a", OWNER), Ec2Service.defaultSubnetId(REGION, "d", PARTICIPANT))));
    }

    @Test
    void noDefaultSubnetIsReadWhereTheCallerAlreadyHoldsAVpcAsTheListingGivesNone() {
        String held = "vpc-0aaaaaaaaaaaaaaa6";
        vpcs.putForAccount(PARTICIPANT, key(held), vpc(held, "10.80.0.0/16", false));

        assertEquals(Map.of(), service.vpcIdsOfSubnetsForNewResources(REGION,
                List.of(Ec2Service.defaultSubnetId(REGION, "a", PARTICIPANT))));
    }

    @Test
    void aRegionWithNoActiveShareListsNoSharedSubnetAndLooksAtNone() {
        when(ramService.resourceArnsSharedWithinOrganization(PARTICIPANT, REGION)).thenReturn(Set.of());

        assertEquals(Set.of(), ids(service.describeSubnetsWithShared(REGION, List.of(SHARED), List.of())));
        assertEquals(List.of(), service.describeVpcsWithShared(REGION, List.of(VPC), List.of()));
    }

    @Test
    void theOwnerReadsItsSubnetsAsItsOwn() {
        context.setAccountId(OWNER);

        Set<String> listed = ids(service.describeSubnetsWithShared(REGION, List.of(), List.of()));
        assertTrue(listed.containsAll(Set.of(SHARED, NOT_SHARED, IN_OTHER_VPC, IN_DEFAULT_VPC)));
        assertEquals(List.of(OWNER), service.describeSubnetsWithShared(REGION, List.of(SHARED), List.of()).stream()
                .map(Subnet::getOwnerId).toList());
        assertEquals(List.of("Name=owners-secret"),
                tags(service.describeSubnetsWithShared(REGION, List.of(SHARED), List.of()).getFirst().getTags()));
    }

    @Test
    void aServiceThatReadsSubnetsForWhatItMakesInThemKeepsToTheCallersOwn() {
        assertFalse(ids(service.describeSubnets(REGION, List.of(), Map.of())).contains(SHARED));
        assertEquals("InvalidSubnetID.NotFound", assertThrows(AwsException.class,
                () -> service.requireSubnet(REGION, SHARED)).getErrorCode());
        assertEquals("InvalidVpcID.NotFound", assertThrows(AwsException.class,
                () -> service.requireVpc(REGION, VPC)).getErrorCode());
        assertFalse(service.describeVpcs(REGION, List.of(), Map.of()).stream()
                .anyMatch(vpc -> VPC.equals(vpc.getVpcId())));
    }

    @Test
    void aRamLookupThatIsNotThereSharesNothing() {
        Ec2Service withoutRam = Ec2ServiceFixtures.mockModeService(storage, contexts, null);

        assertFalse(ids(withoutRam.describeSubnetsWithShared(REGION, List.of(), List.of())).contains(SHARED));
    }

    @Test
    void aVpcIsSeenAsFarAsASubnetOfItIsShared() {
        List<Vpc> listed = service.describeVpcsWithShared(REGION, List.of(), List.of());
        Vpc seen = listed.stream().filter(vpc -> VPC.equals(vpc.getVpcId())).findFirst().orElseThrow();

        assertEquals(OWNER, seen.getOwnerId());
        assertEquals("10.60.0.0/16", seen.getCidrBlock());
        assertEquals(List.of(), seen.getTags());
        assertFalse(listed.stream().anyMatch(vpc -> OTHER_VPC.equals(vpc.getVpcId())));
        assertFalse(listed.stream().anyMatch(vpc -> DEFAULT_VPC.equals(vpc.getVpcId())));
        assertEquals(List.of(VPC), service.describeVpcsWithShared(REGION, List.of(VPC), List.of()).stream()
                .map(Vpc::getVpcId).toList());
        assertEquals(List.of(), service.describeVpcsWithShared(REGION, List.of(),
                List.of(Map.entry("owner-id", List.of(PARTICIPANT)), Map.entry("vpc-id", List.of(VPC)))));
        assertEquals(VPC, service.requireVpcOrShared(REGION, VPC).getVpcId());
        for (String hidden : List.of(OTHER_VPC, DEFAULT_VPC)) {
            assertEquals("InvalidVpcID.NotFound", assertThrows(AwsException.class,
                    () -> service.requireVpcOrShared(REGION, hidden)).getErrorCode());
        }
    }

    @Test
    void aParticipantCannotChangeWhatItDoesNotOwn() {
        assertEquals("InvalidSubnetID.NotFound", assertThrows(AwsException.class,
                () -> service.deleteSubnet(REGION, SHARED)).getErrorCode());
        assertEquals("InvalidSubnetID.NotFound", assertThrows(AwsException.class,
                () -> service.modifySubnetAttribute(REGION, SHARED, "mapPublicIpOnLaunch", "true")).getErrorCode());
        assertEquals("InvalidVpcID.NotFound", assertThrows(AwsException.class,
                () -> service.createSubnet(REGION, VPC, "10.60.9.0/24", REGION + "a")).getErrorCode());
        assertEquals("InvalidVpcID.NotFound", assertThrows(AwsException.class,
                () -> service.deleteVpc(REGION, VPC)).getErrorCode());

        assertEquals(List.of("Name=owners-secret"), tags(ownersStoredSubnet(SHARED).getTags()));
        assertFalse(ownersStoredSubnet(SHARED).isMapPublicIpOnLaunch());
    }

    private Subnet ownersStoredSubnet(String subnetId) {
        return AccountAwareStorageBackend.readInAccount(subnets, OWNER, key(subnetId)).orElseThrow();
    }

    private static List<String> tags(List<Tag> tags) {
        return tags.stream().map(tag -> tag.getKey() + "=" + tag.getValue()).toList();
    }

    private static Set<String> ids(List<Subnet> described) {
        return described.stream().map(Subnet::getSubnetId).collect(Collectors.toSet());
    }

    private static String key(String id) {
        return REGION + "::" + id;
    }

    private static String arn(String subnetId) {
        return AwsArnUtils.Arn.of("ec2", REGION, OWNER, "subnet/" + subnetId).toString();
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
