package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddPrefixListEntry;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.ManagedPrefixList;
import software.amazon.awssdk.services.ec2.model.PrefixListEntry;
import software.amazon.awssdk.services.ec2.model.PrefixListId;
import software.amazon.awssdk.services.ec2.model.RemovePrefixListEntry;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.ram.RamClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An account that another account shares a customer-managed prefix list with through AWS RAM reads the list as its
 * owner's, with its ranges and without its tags, and never changes it. A share reaches any account, in the owner's
 * organization or outside it, and one that is pending, removed or never made shows the list to no one. The rules of
 * the account's security groups name the list while the share lasts and, as on AWS, keep naming it when the share
 * ends; the owner cannot delete a list those rules name, and a change of its ranges reaches them.
 */
@QuarkusTest
class Ec2RamSharedPrefixListIntegrationTest {

    private static final String REGION = "us-east-1";
    /** None of these is in an organization: a list is shared with any account, unlike a subnet. */
    private static final String OWNER = "919191919101";
    private static final String CONSUMER = "919191919102";
    private static final String STRANGER = "919191919103";
    private static final String NOT_FOUND = "InvalidPrefixListID.NotFound";

    @Inject
    Ec2Service service;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ownerEc2;
    private Ec2Client consumerEc2;
    private Ec2Client strangerEc2;
    private RamClient ownerRam;
    private RamClient consumerRam;

    @BeforeEach
    void clients() {
        ownerEc2 = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
        consumerEc2 = AwsTestClients.create(Ec2Client.builder(), CONSUMER, Region.US_EAST_1);
        strangerEc2 = AwsTestClients.create(Ec2Client.builder(), STRANGER, Region.US_EAST_1);
        ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1);
        consumerRam = AwsTestClients.create(RamClient.builder(), CONSUMER, Region.US_EAST_1);
        cleanup.register(() -> {
            ownerEc2.close();
            consumerEc2.close();
            strangerEc2.close();
            ownerRam.close();
            consumerRam.close();
        });
    }

    @Test
    void anAcceptedShareShowsTheListAsItsOwnersWithItsRangesAndWithoutItsTags() {
        String list = ownersList();
        assertAwsError(NOT_FOUND, 400, () -> describe(consumerEc2, list));
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        accept(share);

        ManagedPrefixList seen = describe(consumerEc2, list);

        assertEquals(OWNER, seen.ownerId());
        assertEquals(AwsArnUtils.Arn.of("ec2", REGION, OWNER, "prefix-list/" + list).toString(),
                seen.prefixListArn());
        assertEquals("shared-ranges", seen.prefixListName());
        assertEquals("IPv4", seen.addressFamily());
        assertEquals(5, seen.maxEntries());
        assertEquals(1L, seen.version());
        assertEquals(List.of(), seen.tags());
        assertEquals(List.of("env=prod"), tagsOf(describe(ownerEc2, list)));
        assertEquals(List.of("10.0.0.0/8 corporate", "192.168.0.0/16 lab"), entries(consumerEc2, list));
        assertEquals(1, consumerEc2.describeManagedPrefixLists(request -> request.maxResults(100)).prefixLists()
                .stream().filter(each -> list.equals(each.prefixListId())).count());
        assertEquals(List.of(list), ids(consumerEc2.describeManagedPrefixLists(request -> request
                .filters(Filter.builder().name("owner-id").values(OWNER).build())).prefixLists()));
        assertEquals(List.of(), ids(consumerEc2.describeManagedPrefixLists(request -> request
                .filters(Filter.builder().name("owner-id").values(CONSUMER).build())).prefixLists()));
        assertEquals(List.of(), ids(consumerEc2.describeManagedPrefixLists(request -> request
                .filters(Filter.builder().name("tag:env").values("prod").build())).prefixLists()));
        assertEquals(List.of(list), ids(ownerEc2.describeManagedPrefixLists(request -> request
                .filters(Filter.builder().name("tag:env").values("prod").build())).prefixLists()));
    }

    @Test
    void anAccountTheShareDoesNotNameSeesNothingOfIt() {
        String list = ownersList();
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        accept(share);

        assertAwsError(NOT_FOUND, 400, () -> describe(strangerEc2, list));
        assertAwsError(NOT_FOUND, 400, () -> entries(strangerEc2, list));
        assertEquals(List.of(), ids(strangerEc2.describeManagedPrefixLists(request -> request
                .filters(Filter.builder().name("owner-id").values(OWNER).build())).prefixLists()));
    }

    @Test
    void aShareNobodyAcceptedYetAndOneThatEndedShowNothing() {
        String list = ownersList();
        String share = shareWithConsumer(list);

        assertAwsError(NOT_FOUND, 400, () -> describe(consumerEc2, list));
        assertAwsError(NOT_FOUND, 400, () -> entries(consumerEc2, list));

        accept(share);
        assertEquals(list, describe(consumerEc2, list).prefixListId());

        ownerRam.deleteResourceShare(request -> request.resourceShareArn(share));
        assertAwsError(NOT_FOUND, 400, () -> describe(consumerEc2, list));
        assertAwsError(NOT_FOUND, 400, () -> entries(consumerEc2, list));
    }

    @Test
    void aChangeOfTheOwnerShowsToTheAccountItIsSharedWith() {
        String list = ownersList();
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        accept(share);

        ownerEc2.modifyManagedPrefixList(request -> request.prefixListId(list).currentVersion(1L)
                .addEntries(AddPrefixListEntry.builder().cidr("172.16.0.0/12").description("vpn").build())
                .removeEntries(RemovePrefixListEntry.builder().cidr("192.168.0.0/16").build()));

        assertEquals(2L, describe(consumerEc2, list).version());
        assertEquals(List.of("10.0.0.0/8 corporate", "172.16.0.0/12 vpn"), entries(consumerEc2, list));
    }

    @Test
    void anAccountTheListIsSharedWithNeverChangesDeletesOrTagsIt() {
        String list = ownersList();
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        accept(share);

        assertAwsError(NOT_FOUND, 400, () -> consumerEc2.modifyManagedPrefixList(request -> request
                .prefixListId(list).addEntries(AddPrefixListEntry.builder().cidr("172.16.0.0/12").build())));
        assertAwsError(NOT_FOUND, 400, () -> consumerEc2.modifyManagedPrefixList(request -> request
                .prefixListId(list).prefixListName("renamed")));
        assertAwsError(NOT_FOUND, 400, () -> consumerEc2.deleteManagedPrefixList(request -> request
                .prefixListId(list)));
        assertAwsError(NOT_FOUND, 400, () -> consumerEc2.createTags(request -> request.resources(list)
                .tags(Tag.builder().key("env").value("test").build())));

        ManagedPrefixList kept = describe(ownerEc2, list);
        assertEquals(1L, kept.version());
        assertEquals("shared-ranges", kept.prefixListName());
        assertEquals(List.of("env=prod"), tagsOf(kept));
        assertEquals(List.of("10.0.0.0/8 corporate", "192.168.0.0/16 lab"), entries(ownerEc2, list));
        // What the account was refused left no copy of the list in its own account.
        assertEquals(OWNER, describe(consumerEc2, list).ownerId());
        assertEquals(List.of(), ids(consumerEc2.describeManagedPrefixLists(request -> request
                .filters(Filter.builder().name("owner-id").values(CONSUMER).build())).prefixLists()));
    }

    @Test
    void aRuleOfTheAccountsGroupNamesTheListOnlyWhileItIsSharedWithTheAccount() {
        String list = ownersList();
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        String group = groupOf(consumerEc2);
        String strangersGroup = groupOf(strangerEc2);

        assertAwsError(NOT_FOUND, 400, () -> consumerEc2.authorizeSecurityGroupIngress(request -> request
                .groupId(group).ipPermissions(httpsFrom(list))));
        accept(share);
        consumerEc2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(httpsFrom(list)));
        assertAwsError(NOT_FOUND, 400, () -> strangerEc2.authorizeSecurityGroupIngress(request -> request
                .groupId(strangersGroup).ipPermissions(httpsFrom(list))));

        assertEquals(List.of(list), listsNamedBy(consumerEc2, group));
        assertEquals(List.of(), listsNamedBy(strangerEc2, strangersGroup));
    }

    @Test
    void aRuleKeepsNamingTheListWhenTheShareEnded() {
        String list = ownersList();
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        accept(share);
        String group = groupOf(consumerEc2);
        consumerEc2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(httpsFrom(list)));

        ownerRam.deleteResourceShare(request -> request.resourceShareArn(share));

        assertAwsError(NOT_FOUND, 400, () -> describe(consumerEc2, list));
        assertEquals(List.of(list), listsNamedBy(consumerEc2, group));
        // The group still counts the list against its rules, so it takes another rule and gives up the old one.
        consumerEc2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                        .ipRanges(IpRange.builder().cidrIp("10.9.0.0/16").build()).build()));
        String otherGroup = groupOf(consumerEc2);
        assertAwsError(NOT_FOUND, 400, () -> consumerEc2.authorizeSecurityGroupIngress(request -> request
                .groupId(otherGroup).ipPermissions(httpsFrom(list))));
        consumerEc2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(httpsFrom(list)));
        assertEquals(List.of(), listsNamedBy(consumerEc2, group));
    }

    @Test
    void theFirewallOfTheAccountReadsTheLatestRangesOfTheListAndAfterTheShareEnded() {
        String list = ownersList();
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        accept(share);
        String group = groupOf(consumerEc2);
        consumerEc2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(httpsFrom(list)));
        assertEquals(Map.of(list, List.of("10.0.0.0/8", "192.168.0.0/16")), rangesTheFirewallOf(CONSUMER, group));

        ownerEc2.modifyManagedPrefixList(request -> request.prefixListId(list).currentVersion(1L)
                .addEntries(AddPrefixListEntry.builder().cidr("172.16.0.0/12").description("vpn").build())
                .removeEntries(RemovePrefixListEntry.builder().cidr("192.168.0.0/16").build()));
        assertEquals(Map.of(list, List.of("10.0.0.0/8", "172.16.0.0/12")), rangesTheFirewallOf(CONSUMER, group));

        ownerRam.deleteResourceShare(request -> request.resourceShareArn(share));
        assertEquals(Map.of(list, List.of("10.0.0.0/8", "172.16.0.0/12")), rangesTheFirewallOf(CONSUMER, group));
    }

    @Test
    void theOwnerCannotDeleteAListThatAGroupOfAnotherAccountNames() {
        String list = ownersList();
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        accept(share);
        String group = groupOf(consumerEc2);
        consumerEc2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(httpsFrom(list)));

        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteManagedPrefixList(request -> request
                .prefixListId(list)));
        ownerRam.deleteResourceShare(request -> request.resourceShareArn(share));
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteManagedPrefixList(request -> request
                .prefixListId(list)));
        assertEquals(list, describe(ownerEc2, list).prefixListId());

        consumerEc2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(httpsFrom(list)));
        ownerEc2.deleteManagedPrefixList(request -> request.prefixListId(list));
        assertAwsError(NOT_FOUND, 400, () -> describe(ownerEc2, list));
    }

    @Test
    void theOwnerCannotGrowAListPastTheRuleQuotaOfAGroupOfAnotherAccount() {
        String list = ownersList();
        String share = shareWithConsumer(list);
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        accept(share);
        String group = groupOf(consumerEc2);
        consumerEc2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(httpsFrom(list)));

        assertAwsError("RulesPerSecurityGroupLimitExceeded", 400, () -> ownerEc2.modifyManagedPrefixList(request ->
                request.prefixListId(list).maxEntries(100)));
        assertEquals(5, describe(ownerEc2, list).maxEntries());

        consumerEc2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(httpsFrom(list)));
        ownerEc2.modifyManagedPrefixList(request -> request.prefixListId(list).maxEntries(100));
        assertEquals(100, describe(ownerEc2, list).maxEntries());
    }

    /** The owner's list, tagged, with two ranges, and the delete that goes with it. */
    private String ownersList() {
        String list = ownerEc2.createManagedPrefixList(request -> request.prefixListName("shared-ranges")
                .addressFamily("IPv4").maxEntries(5)
                .entries(AddPrefixListEntry.builder().cidr("10.0.0.0/8").description("corporate").build(),
                        AddPrefixListEntry.builder().cidr("192.168.0.0/16").description("lab").build())
                .tagSpecifications(TagSpecification.builder().resourceType(ResourceType.PREFIX_LIST)
                        .tags(Tag.builder().key("env").value("prod").build()).build()))
                .prefixList().prefixListId();
        cleanup.register(() -> ownerEc2.deleteManagedPrefixList(request -> request.prefixListId(list)));
        return list;
    }

    /** A share of the list with the consumer's account, which is outside the owner's organization: an invitation. */
    private String shareWithConsumer(String list) {
        return ownerRam.createResourceShare(request -> request.name("pl-" + UUID.randomUUID())
                .principals(CONSUMER).resourceArns(AwsArnUtils.Arn.of("ec2", REGION, OWNER, "prefix-list/" + list)
                        .toString()).allowExternalPrincipals(true)).resourceShare().resourceShareArn();
    }

    private void accept(String share) {
        String invitation = consumerRam.getResourceShareInvitations(request -> request.resourceShareArns(share))
                .resourceShareInvitations().getFirst().resourceShareInvitationArn();
        consumerRam.acceptResourceShareInvitation(request -> request.resourceShareInvitationArn(invitation)
                .clientToken(UUID.randomUUID().toString()));
    }

    /** A group of the client's account in its default VPC, which goes with the test. */
    private String groupOf(Ec2Client client) {
        String group = client.createSecurityGroup(request -> request.groupName("uses-" + UUID.randomUUID())
                .description("uses the list")).groupId();
        cleanup.register(() -> client.deleteSecurityGroup(request -> request.groupId(group)));
        return group;
    }

    private static IpPermission httpsFrom(String list) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .prefixListIds(PrefixListId.builder().prefixListId(list).build()).build();
    }

    /** The prefix lists the rules of the group name, as DescribeSecurityGroups shows them. */
    private static List<String> listsNamedBy(Ec2Client client, String group) {
        return client.describeSecurityGroups(request -> request.groupIds(group)).securityGroups().getFirst()
                .ipPermissions().stream().flatMap(permission -> permission.prefixListIds().stream())
                .map(PrefixListId::prefixListId).toList();
    }

    /** The ranges each list a rule of the group names has in the firewall policy of the account. */
    private Map<String, List<String>> rangesTheFirewallOf(String account, String group) {
        List<SecurityGroup> groups = RequestScopes.callAs(account, REGION,
                () -> service.describeSecurityGroups(REGION, List.of(group), List.of(), Map.of()));
        return service.policyPrefixLists(account, REGION, groups);
    }

    private static ManagedPrefixList describe(Ec2Client client, String list) {
        return client.describeManagedPrefixLists(request -> request.prefixListIds(list)).prefixLists().getFirst();
    }

    /** The ranges of the list, each with its description, in the order the list holds them. */
    private static List<String> entries(Ec2Client client, String list) {
        return client.getManagedPrefixListEntries(request -> request.prefixListId(list)).entries().stream()
                .map((PrefixListEntry entry) -> entry.cidr() + " " + entry.description()).toList();
    }

    private static List<String> ids(List<ManagedPrefixList> lists) {
        return lists.stream().map(ManagedPrefixList::prefixListId).toList();
    }

    private static List<String> tagsOf(ManagedPrefixList list) {
        return list.tags().stream().map(tag -> tag.key() + "=" + tag.value()).toList();
    }
}
