package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2Service.NetworkInterfaceAttributeChange;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfacePrivateIpAddress;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/** {@code AWS::EC2::NetworkInterface} and its attachment to an instance, over the real EC2 service. */
class Ec2NetworkInterfaceCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String INTERFACE = "AWS::EC2::NetworkInterface";
    private static final String ATTACHMENT = "AWS::EC2::NetworkInterfaceAttachment";
    private static final AwsException LATER = new AwsException("RequestLimitExceeded", "later", 503);

    private final Ec2Service ec2 = spy(Ec2ServiceFixtures.mockModeService());
    private final Ec2NetworkInterfaceCfnProvisioner provisioner = new Ec2NetworkInterfaceCfnProvisioner(ec2);
    private final String vpc = ec2.createVpc(REGION, "10.0.0.0/16", false, true).getVpcId();
    private final String block = ec2.describeVpcs(REGION, List.of(vpc), Map.of()).getFirst()
            .getIpv6CidrBlockAssociationSet().getFirst().getIpv6CidrBlock().replace("::/56", "::");
    private final String subnet = ec2.createSubnet(REGION, vpc, "10.0.1.0/24", null, null, block + "/64")
            .getSubnetId();
    private final String one = ec2.createSecurityGroup(REGION, "one", "one", vpc).getGroupId();
    private final String two = ec2.createSecurityGroup(REGION, "two", "two", vpc).getGroupId();
    private final String old = """
            {"SubnetId": "%s", "Description": "before", "SourceDestCheck": false, "GroupSet": ["%s"],
             "PrivateIpAddresses": [{"PrivateIpAddress": "10.0.1.20", "Primary": true},
               {"PrivateIpAddress": "10.0.1.21", "Primary": false}],
             "Ipv6Addresses": [{"Ipv6Address": "%s10"}, {"Ipv6Address": "%s11"}],
             "Tags": [{"Key": "team", "Value": "a"}]}""".formatted(subnet, one, block, block);
    private final String changed = old.replace("before", "after").replace(" \"SourceDestCheck\": false,", "")
            .replace(one, two).replace(block + "10", block + "0:12").replace("team", "stage");

    @Test
    void anInterfaceHasWhatTheTemplateSays() {
        StackResource made = provisioned(old);

        NetworkInterface held = held(made);
        assertBefore(held);
        assertEquals(List.of("10.0.1.20", "10.0.1.21"), held.getPrivateIpAddresses().stream()
                .map(NetworkInterfacePrivateIpAddress::getPrivateIpAddress).toList());
        assertEquals("10.0.1.20", held.getPrivateIpAddress());
        assertEquals(List.of(held.getNetworkInterfaceId(), vpc, "10.0.1.20", "10.0.1.21"),
                List.of("Id", "VpcId", "PrimaryPrivateIpAddress", "SecondaryPrivateIpAddresses").stream()
                        .map(made.getAttributes()::get).toList());
    }

    @Test
    void anUpdateStaysOnTheInterfaceAndARollbackPutsEverythingBack() {
        StackResource made = provisioned(old);
        ec2.createTags(REGION, List.of(made.getPhysicalId()), List.of(new Tag("hand", "made")));

        StackResource updated = updated(made, old, changed);

        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        NetworkInterface held = held(updated);
        assertEquals(List.of("after", true, List.of(two), List.of(block + "11", block + "12")),
                List.of(held.getDescription(), held.isSourceDestCheck(), groups(held), held.getIpv6Addresses()));
        assertEquals(Map.of("stage", "a", "hand", "made"), tags(updated));

        provisioner.rollbackUpdate(updated);

        assertEquals(made.getAttributes(), updated.getAttributes());
        ec2.deleteTags(REGION, List.of(made.getPhysicalId()), List.of(new Tag("hand", "made")));
        assertBefore(held(updated));
    }

    @Test
    void anUpdateThatFailsAtItsLastStepPutsEverythingBack() {
        StackResource made = provisioned(old);
        doThrow(LATER).doCallRealMethod().when(ec2).assignIpv6Addresses(any(), any(), any(), any());

        assertEquals("CREATE_FAILED", updated(made, old, changed).getStatus());

        assertBefore(held(made));
    }

    /** What the template does not change may have been changed outside the stack since. */
    @Test
    void anUpdateLeavesWhatItDoesNotChange() {
        StackResource made = provisioned(old);
        String id = made.getPhysicalId();
        ec2.modifyNetworkInterfaceAttribute(REGION, id,
                new NetworkInterfaceAttributeChange(List.of(two), "by hand", true, null, null), false);
        ec2.unassignIpv6Addresses(REGION, id, List.of(block + "10"));

        provisioner.rollbackUpdate(updated(made, old, old.replace("team", "stage")));
        updated(made, old, old.replace("team", "stage"));

        NetworkInterface held = held(made);
        assertEquals(List.of("by hand", true, List.of(two), List.of(block + "11")),
                List.of(held.getDescription(), held.isSourceDestCheck(), groups(held), held.getIpv6Addresses()));
        assertEquals(Map.of("stage", "a"), tags(made));
    }

    @Test
    void theNumberOfIpv6AddressesGrowsAndShrinks() {
        String counted = "{\"SubnetId\": \"" + subnet + "\", \"Ipv6AddressCount\": 1}";
        StackResource made = provisioned(counted);
        List<String> first = List.copyOf(held(made).getIpv6Addresses());

        StackResource more = updated(made, counted, counted.replace("1}", "3}"));
        List<String> three = List.copyOf(held(more).getIpv6Addresses());
        assertEquals(List.of(1, 3), List.of(first.size(), three.size()));
        assertEquals(first, three.subList(0, 1));

        StackResource fewer = updated(more, counted.replace("1}", "3}"), counted.replace("1}", "2}"));
        assertEquals(three.subList(0, 2), held(fewer).getIpv6Addresses());
        provisioner.rollbackUpdate(fewer);
        assertEquals(three, held(fewer).getIpv6Addresses());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "PrivateIpAddresses             | 10.0.1.21     | 10.0.1.22",
            "SecondaryPrivateIpAddressCount | \"SubnetId\"  | \"SecondaryPrivateIpAddressCount\": 2, \"SubnetId\""})
    void otherSecondaryAddressesAreRefusedBeforeAnythingChanges(String property, String from, String to) {
        StackResource made = provisioned(old);

        StackResource refused = updated(made, old, changed.replace(from, to));

        assertEquals("Updating " + property + " of a network interface is not supported.", refused.getStatusReason());
        assertBefore(held(made));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Id                          | "mine"
            PrimaryIpv6Address          | "mine"
            PrimaryPrivateIpAddress     | "mine"
            PublicIpDnsNameOptions      | {}
            SecondaryPrivateIpAddresses | ["mine"]
            VpcId                       | "mine"
            """)
    void aTemplateThatSetsAReadOnlyPropertyMakesNoInterface(String property, String value) {
        int before = interfaces();

        ProvisionContexts.assertReadOnlyRefused(provisioner, INTERFACE, old, property, value);

        assertEquals(before, interfaces());
    }

    @Test
    void aTemplateThatSetsTheReadOnlyAttachmentIdAttachesNothing() {
        StackResource made = provisioned(old);

        ProvisionContexts.assertReadOnlyRefused(provisioner, ATTACHMENT, plugged(made, instance(), 1, ""),
                "AttachmentId", "\"mine\"");

        assertNull(held(made).getAttachment());
    }

    @Test
    void anInterfaceWhoseCheckFailsIsNotLeftBehind() {
        int before = interfaces();
        doThrow(LATER).when(ec2).modifyNetworkInterfaceAttribute(any(), any(), any(), anyBoolean());

        AwsRefusals.assertRefused("RequestLimitExceeded", 503, "later", () -> provisioned(old));

        assertEquals(before, interfaces());
    }

    @Test
    void anotherSubnetReplacesTheInterface() {
        int before = interfaces();
        StackResource made = provisioned("{\"SubnetId\": \"" + subnet + "\"}");
        String other = ec2.createSubnet(REGION, vpc, "10.0.2.0/24", null).getSubnetId();

        StackResource moved = updated(made, "{\"SubnetId\": \"" + subnet + "\"}", "{\"SubnetId\": \"" + other + "\"}");

        assertNotEquals(made.getPhysicalId(), moved.getPhysicalId());
        assertEquals(other, held(moved).getSubnetId());
        provisioner.rollbackUpdate(moved);
        assertEquals(made.getPhysicalId(), moved.getPhysicalId());
        assertEquals(made.getAttributes(), moved.getAttributes());
        provisioner.delete(moved, REGION);
        provisioner.delete(moved, REGION);
        assertEquals(before, interfaces());
    }

    @Test
    void theTerminationSettingChangesOnTheAttachment() {
        StackResource made = provisioned(old);
        String plugged = plugged(made, instance(), 1, "");
        StackResource attachment = provisioned(ATTACHMENT, plugged);
        assertEquals(attachment.getPhysicalId(), attachment.getAttributes().get("AttachmentId"));
        assertEquals(attachment.getPhysicalId(), held(made).getAttachment().getAttachmentId());
        assertEquals(List.of(1, true), List.of(held(made).getAttachment().getDeviceIndex(),
                held(made).getAttachment().isDeleteOnTermination()));

        StackResource kept = updated(attachment, plugged,
                plugged.replace("}", ", \"DeleteOnTermination\": \"false\"}"));

        assertEquals(attachment.getPhysicalId(), kept.getPhysicalId());
        assertFalse(held(made).getAttachment().isDeleteOnTermination());
        provisioner.rollbackUpdate(kept);
        assertTrue(held(made).getAttachment().isDeleteOnTermination());
        assertEquals(attachment.getAttributes(), kept.getAttributes());

        provisioner.delete(kept, REGION);
        provisioner.delete(kept, REGION);
        assertNull(held(made).getAttachment());
    }

    /** The published schema replaces an attachment by deleting it first, so its interface is free for the next one. */
    @Test
    void anotherDeviceIndexAttachesTheSameInterfaceAgainAndARollbackPutsItBack() {
        StackResource made = provisioned(old);
        String instance = instance();
        String first = plugged(made, instance, 1, "");
        StackResource attachment = provisioned(ATTACHMENT, first);

        StackResource moved = updated(attachment, first, plugged(made, instance, 2, ""));

        assertEquals(2, held(made).getAttachment().getDeviceIndex());
        assertEquals(moved.getPhysicalId(), held(made).getAttachment().getAttachmentId());
        provisioner.rollbackUpdate(moved);
        assertEquals(1, held(made).getAttachment().getDeviceIndex());
        assertEquals(moved.getPhysicalId(), held(made).getAttachment().getAttachmentId());
        assertEquals(moved.getPhysicalId(), moved.getAttributes().get("AttachmentId"));

        StackResource again = updated(moved, first, plugged(made, instance, 2, ""));
        provisioner.completeUpdate(again);
        assertEquals(again.getPhysicalId(), held(made).getAttachment().getAttachmentId());
    }

    /** Index 0 is the interface the instance was launched with. */
    @Test
    void anAttachmentThatCannotBeMadeLeavesTheFormerOne() {
        StackResource made = provisioned(old);
        String instance = instance();
        String first = plugged(made, instance, 1, "");
        StackResource attachment = provisioned(ATTACHMENT, first);

        StackResource refused = updated(attachment, first, plugged(made, instance, 0, ""));

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals(attachment.getPhysicalId(), held(made).getAttachment().getAttachmentId());
        assertEquals(List.of(0, 1), ec2.describeInstances(REGION, List.of(instance), Map.of()).getFirst()
                .getInstances().getFirst().getNetworkInterfaces().stream().map(eni -> eni.getDeviceIndex()).toList());
    }

    private void assertBefore(NetworkInterface held) {
        assertEquals(List.of("before", false, List.of(one), List.of(block + "10", block + "11")),
                List.of(held.getDescription(), held.isSourceDestCheck(), groups(held),
                        held.getIpv6Addresses().stream().sorted().toList()));
        assertEquals(Map.of("team", "a"), Ec2Tags.current(ec2, REGION, held.getNetworkInterfaceId()));
    }

    private NetworkInterface held(StackResource resource) {
        return ec2.getNetworkInterface(REGION, resource.getPhysicalId());
    }

    private int interfaces() {
        return ec2.describeNetworkInterfaces(REGION, List.of(), Map.of()).networkInterfaces().size();
    }

    private Map<String, String> tags(StackResource resource) {
        return new TreeMap<>(Ec2Tags.current(ec2, REGION, resource.getPhysicalId()));
    }

    private static List<String> groups(NetworkInterface held) {
        return held.getGroups().stream().map(GroupIdentifier::getGroupId).toList();
    }

    /** A running one: the launch settles as soon as somebody looks at it. */
    private String instance() {
        String id = ec2.runInstances(REGION, "ami-12345678", "t3.micro", 1, 1, null, List.of(), subnet, null, List.of(),
                null, null, null, null, 0).getInstances().getFirst().getInstanceId();
        ec2.describeInstances(REGION, List.of(id), Map.of());
        return id;
    }

    private static String plugged(StackResource networkInterface, String instance, int index, String more) {
        return "{\"NetworkInterfaceId\": \"%s\", \"InstanceId\": \"%s\", \"DeviceIndex\": \"%d\"%s}"
                .formatted(networkInterface.getPhysicalId(), instance, index, more);
    }

    private StackResource provisioned(String properties) {
        return provisioned(INTERFACE, properties);
    }

    private StackResource provisioned(String type, String properties) {
        return ProvisionContexts.provisionCreate(provisioner, type, properties);
    }

    private StackResource updated(StackResource current, String before, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, before, properties);
    }
}
