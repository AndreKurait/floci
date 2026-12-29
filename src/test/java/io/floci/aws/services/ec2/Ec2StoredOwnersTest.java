package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.ReferencedSecurityGroup;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayPeeringAttachment;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a start makes of the EC2 resources of another account than the default one that earlier versions stored: they
 * named the default account as the owner, and no owner on an instance.
 */
class Ec2StoredOwnersTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "111111111111";

    private final RequestContext context = new RequestContext();
    private final jakarta.enterprise.inject.Instance<RequestContext> contexts =
            Ec2ServiceFixtures.requestContexts(context);
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT, contexts);
    private final Ec2Service service = Ec2ServiceFixtures.mockModeService(storage, contexts, null);

    private <T> AccountAwareStorageBackend<T> store(String file) {
        return storage.create("ec2", file, null);
    }

    /** Stores each of {@link #OWNER}'s entries again with the default account's name on it. */
    private <T> void nameTheDefaultAccount(String file, BiConsumer<T, String> rename) {
        AccountAwareStorageBackend<T> store = store(file);
        store.scanAllAccountEntries(key -> true).stream().filter(entry -> OWNER.equals(entry.accountId()))
                .forEach(entry -> {
                    rename.accept(entry.value(), ACCOUNT);
                    store.putForAccount(OWNER, entry.key(), entry.value());
                });
    }

    private void nameTheDefaultAccountInGroups() {
        nameTheDefaultAccount("ec2-security-groups.json", (SecurityGroup group, String account) -> {
            group.setOwnerId(account);
            group.getIpPermissions().forEach(permission ->
                    permission.getUserIdGroupPairs().forEach(pair -> pair.setUserId(account)));
        });
        nameTheDefaultAccount("ec2-security-group-rules.json", (SecurityGroupRule rule, String account) -> {
            rule.setGroupOwnerId(account);
            if (rule.getReferencedGroupInfo() != null) {
                rule.getReferencedGroupInfo().setUserId(account);
            }
        });
    }

    private String group(String name) {
        return service.createSecurityGroup(REGION, name, name, null).getGroupId();
    }

    private static IpPermission httpFrom(String groupId, String accountId) {
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId(groupId);
        pair.setUserId(accountId);
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(80);
        permission.setToPort(80);
        permission.getUserIdGroupPairs().add(pair);
        return permission;
    }

    private List<String> accountsNamedBy(String groupId) {
        return service.describeSecurityGroups(REGION, List.of(groupId), List.of(), Map.of()).getFirst()
                .getIpPermissions().stream().flatMap(permission -> permission.getUserIdGroupPairs().stream())
                .map(UserIdGroupPair::getUserId).toList();
    }

    /** Whether the firewall lets in what an instance of {@link #OWNER} with {@code peerGroup} sends to port 80. */
    private boolean letsIn(String groupId, String peerGroup) {
        SecurityGroup group = service.describeSecurityGroups(REGION, List.of(groupId), List.of(), Map.of()).getFirst();
        return SecurityGroupPolicy.allows(List.of(group), false, "tcp", 80, -1,
                new SecurityGroupPolicy.Peer("10.63.0.10", OWNER, group.getVpcId(), Set.of(peerGroup)), Map.of());
    }

    private List<String> accountsNamedByRulesOf(String groupId) {
        return service.describeSecurityGroupRules(REGION, List.of(groupId), List.of()).stream()
                .map(SecurityGroupRule::getReferencedGroupInfo).filter(peer -> peer != null)
                .map(ReferencedSecurityGroup::getUserId).toList();
    }

    @Test
    void aSecurityGroupAndTheGroupsItsRulesNameAreTheirAccounts() {
        context.setAccountId(OWNER);
        String web = group("web");
        String app = group("app");
        service.authorizeSecurityGroupIngress(REGION, app, List.of(httpFrom(web, null)));
        nameTheDefaultAccountInGroups();

        service.correctOwners();

        assertAll(
                () -> assertEquals(OWNER, service.describeSecurityGroups(REGION, List.of(app), List.of(), Map.of())
                        .getFirst().getOwnerId()),
                () -> assertEquals(List.of(OWNER), accountsNamedBy(app)),
                () -> assertEquals(List.of(OWNER), accountsNamedByRulesOf(app)),
                () -> assertTrue(letsIn(app, web)),
                () -> assertEquals(List.of(OWNER, OWNER), service.describeSecurityGroupRules(REGION, List.of(app),
                        List.of()).stream().map(SecurityGroupRule::getGroupOwnerId).toList()));
        service.revokeSecurityGroupIngress(REGION, app, List.of(httpFrom(web, null)));
        assertEquals(List.of(), accountsNamedBy(app));
        assertEquals(List.of(), accountsNamedByRulesOf(app));
    }

    @Test
    void aGroupOfTheDefaultAccountOrOfNobodyKeepsItsNameInARule() {
        context.setAccountId(ACCOUNT);
        String theirs = group("theirs");
        context.setAccountId(OWNER);
        String app = group("app");
        AccountAwareStorageBackend<SecurityGroup> groups = store("ec2-security-groups.json");
        SecurityGroup stored = groups.get(REGION + "::" + app).orElseThrow();
        stored.getIpPermissions().add(httpFrom(theirs, ACCOUNT));
        stored.getIpPermissions().add(httpFrom("sg-0123456789abcdef0", ACCOUNT));
        groups.put(REGION + "::" + app, stored);

        service.correctOwners();

        assertEquals(List.of(ACCOUNT, ACCOUNT), groups.get(REGION + "::" + app).orElseThrow().getIpPermissions()
                .stream().flatMap(permission -> permission.getUserIdGroupPairs().stream())
                .map(UserIdGroupPair::getUserId).toList());
    }

    @Test
    void aRuleThatWasAuthorizedAgainSinceIsNotThereTwice() {
        context.setAccountId(OWNER);
        String web = group("web");
        String app = group("app");
        service.authorizeSecurityGroupIngress(REGION, app, List.of(httpFrom(web, null)));
        nameTheDefaultAccountInGroups();
        service.authorizeSecurityGroupIngress(REGION, app, List.of(httpFrom(web, null)));

        service.correctOwners();
        service.correctOwners();

        assertEquals(List.of(ACCOUNT, OWNER), accountsNamedBy(app));
        assertEquals(List.of(ACCOUNT, OWNER), accountsNamedByRulesOf(app).stream().sorted().toList());
    }

    @Test
    void snapshotsImagesAndCapacityReservationsAreFoundByTheirAccount() {
        context.setAccountId(OWNER);
        String volume = service.createVolume(REGION, REGION + "a", "gp3", 10, false, 0, null, null, List.of())
                .getVolumeId();
        String snapshot = service.createSnapshot(REGION, volume, "s", List.of(), false).getSnapshotId();
        String image = service.registerImage(REGION, "own", "own", "x86_64", "/dev/xvda", List.of()).getImageId();
        String reservation = service.createCapacityReservation(REGION, "t3.micro", "Linux/UNIX", REGION + "a", null, 1,
                "default", false, false, "unlimited", null, "open", null, null).getCapacityReservationId();
        nameTheDefaultAccount("ec2-snapshots.json", Snapshot::setOwnerId);
        nameTheDefaultAccount("ec2-registered-images.json", Image::setOwnerId);
        nameTheDefaultAccount("ec2-capacity-reservations.json", CapacityReservation::setOwnerId);

        service.correctOwners();

        assertAll(
                () -> assertEquals(List.of(snapshot), service.describeSnapshots(REGION, List.of(), List.of("self"),
                        Map.of()).stream().map(Snapshot::getSnapshotId).toList()),
                () -> assertEquals(List.of(image), service.describeImages(REGION, List.of(), List.of("self")).stream()
                        .map(Image::getImageId).toList()),
                () -> assertEquals(List.of(reservation), service.describeCapacityReservations(REGION, List.of(),
                        Map.of()).stream().map(CapacityReservation::getCapacityReservationId).toList()));
    }

    @Test
    void aRouteToTheAccountsOwnTransitGatewayIsMade() {
        context.setAccountId(OWNER);
        String gateway = service.createTransitGateway(REGION, "own", null, List.of()).getTransitGatewayId();
        TransitGatewayVpcAttachment attachment =
                Ec2ServiceFixtures.attachNewVpc(service, REGION, gateway, "10.61.0.0/16");
        String table = service.createRouteTable(REGION, attachment.getVpcId()).getRouteTableId();
        nameTheDefaultAccount("ec2-transit-gateways.json", TransitGateway::setOwnerId);
        nameTheDefaultAccount("ec2-route-tables.json", RouteTable::setOwnerId);
        nameTheDefaultAccount("ec2-transit-gateway-vpc-attachments.json",
                (TransitGatewayVpcAttachment stored, String account) -> {
                    stored.setVpcOwnerId(account);
                    stored.setTransitGatewayOwnerId(account);
                });

        service.correctOwners();

        assertDoesNotThrow(() -> service.createRoute(REGION, table, "10.62.0.0/16", null, null, null, null, null,
                null, null, null, gateway));
        TransitGatewayVpcAttachment stored = this.<TransitGatewayVpcAttachment>store(
                "ec2-transit-gateway-vpc-attachments.json").get(REGION + "::"
                + attachment.getTransitGatewayAttachmentId()).orElseThrow();
        assertEquals(List.of(OWNER, OWNER), List.of(stored.getVpcOwnerId(), stored.getTransitGatewayOwnerId()));
    }

    @Test
    void aTransitGatewayPeeringIsTheAccountsThatAskedForIt() {
        context.setAccountId(OWNER);
        String gateway = service.createTransitGateway(REGION, "own", null, List.of()).getTransitGatewayId();
        String peering = service.createTransitGatewayPeeringAttachment(REGION, gateway, "tgw-0123456789abcdef0",
                "333333333333", REGION, null, List.of()).getTransitGatewayAttachmentId();
        nameTheDefaultAccount("ec2-transit-gateway-peering-attachments.json",
                (TransitGatewayPeeringAttachment stored, String account) ->
                        stored.getRequesterTgwInfo().setOwnerId(account));

        service.correctOwners();

        context.setAccountId(ACCOUNT);
        assertEquals("InvalidTransitGatewayAttachmentID.NotFound", assertThrows(AwsException.class,
                () -> service.deleteTransitGatewayPeeringAttachment(REGION, peering)).getErrorCode());
        context.setAccountId(OWNER);
        assertDoesNotThrow(() -> service.deleteTransitGatewayPeeringAttachment(REGION, peering));
    }

    @Test
    void aPeeringOfTwoGatewaysOfOneAccountIsAcceptedByIt() {
        String peerRegion = "eu-west-1";
        context.setAccountId(ACCOUNT);
        String defaultAccounts = service.createTransitGateway(peerRegion, "theirs", null, List.of())
                .getTransitGatewayId();
        context.setAccountId(OWNER);
        String gateway = service.createTransitGateway(REGION, "own", null, List.of()).getTransitGatewayId();
        String peer = service.createTransitGateway(peerRegion, "peer", null, List.of()).getTransitGatewayId();
        String own = service.createTransitGatewayPeeringAttachment(REGION, gateway, peer, ACCOUNT, peerRegion, null,
                List.of()).getTransitGatewayAttachmentId();
        String withDefaultAccount = service.createTransitGatewayPeeringAttachment(REGION, gateway, defaultAccounts,
                ACCOUNT, peerRegion, null, List.of()).getTransitGatewayAttachmentId();

        service.correctOwners();

        assertEquals("available", service.acceptTransitGatewayPeeringAttachment(peerRegion, own).getState());
        assertEquals("InvalidTransitGatewayAttachmentID.NotFound", assertThrows(AwsException.class,
                () -> service.acceptTransitGatewayPeeringAttachment(peerRegion, withDefaultAccount)).getErrorCode());
        context.setAccountId(ACCOUNT);
        assertEquals("available",
                service.acceptTransitGatewayPeeringAttachment(peerRegion, withDefaultAccount).getState());
    }

    @Test
    void anInstanceWithoutAnOwnerIsItsAccounts() {
        AccountAwareStorageBackend<Instance> instances = store("ec2-instances.json");
        for (String account : List.of(ACCOUNT, OWNER)) {
            context.setAccountId(account);
            Instance launched = service.runInstances(REGION, "ami-1234567890abcdef0", "t3.micro", 1, 1, null,
                    List.of(), null, null, List.of(), null, null).getInstances().getFirst();
            launched.setOwnerId(null);
            instances.put(REGION + "::" + launched.getInstanceId(), launched);
        }

        service.correctOwners();

        for (String account : List.of(ACCOUNT, OWNER)) {
            assertEquals(List.of(account), instances.scanForAccount(account, key -> true).stream()
                    .map(Instance::getOwnerId).toList());
        }
    }
}
