package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.DhcpConfiguration;
import io.floci.aws.services.ec2.model.DhcpOptions;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/** {@code AWS::EC2::DHCPOptions} and its association with a VPC, over the real EC2 service. */
class Ec2DhcpCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String OPTIONS = "AWS::EC2::DHCPOptions";
    private static final String ASSOCIATION = "AWS::EC2::VPCDHCPOptionsAssociation";
    private static final String OLD = """
            {"DomainName":"one.example","DomainNameServers":["10.0.0.2","10.0.0.3"],"NtpServers":["10.0.0.4"],
             "NetbiosNameServers":["10.0.0.5"],"NetbiosNodeType":2,"Ipv6AddressPreferredLeaseTime":"140",
             "Tags":[{"Key":"team","Value":"a"}]}""";
    private static final String TAGGED = OLD.replace("{\"Key\":\"team\",\"Value\":\"a\"}",
            "{\"Key\":\"stage\",\"Value\":\"b\"}");

    private final Ec2Service ec2 = spy(Ec2ServiceFixtures.mockModeService());
    private final Ec2DhcpCfnProvisioner provisioner = new Ec2DhcpCfnProvisioner(ec2);
    private final String vpc = ec2.createVpc(REGION, "10.0.0.0/16", false).getVpcId();

    @Test
    void aSetHoldsEveryPropertyUnderEc2sNameForIt() {
        StackResource created = provisioned(OPTIONS, OLD);

        String id = created.getPhysicalId();
        assertEquals(id, created.getAttributes().get("DhcpOptionsId"));
        assertEquals(Map.of("domain-name", List.of("one.example"),
                "domain-name-servers", List.of("10.0.0.2", "10.0.0.3"), "ntp-servers", List.of("10.0.0.4"),
                "netbios-name-servers", List.of("10.0.0.5"), "netbios-node-type", List.of("2"),
                "ipv6-address-preferred-lease-time", List.of("140")),
                options(id).getConfigurations().stream()
                        .collect(Collectors.toMap(DhcpConfiguration::getKey, DhcpConfiguration::getValues)));
        assertEquals(Map.of("team", "a"), tags(id));
    }

    @Test
    void otherTagsStayOnTheSetAndARollbackPutsTheStacksOwnBack() {
        StackResource created = provisioned(OPTIONS, OLD);
        String id = created.getPhysicalId();
        ec2.createTags(REGION, List.of(id), List.of(new Tag("hand", "made")));

        StackResource updated = updated(created, OLD, TAGGED);

        assertEquals(id, updated.getPhysicalId());
        assertEquals(Map.of("stage", "b", "hand", "made"), tags(id));

        provisioner.rollbackUpdate(updated);

        assertEquals(Map.of("team", "a", "hand", "made"), tags(id));
        assertEquals(created.getAttributes(), updated.getAttributes());
    }

    @Test
    void anUpdateWhoseTagsFailPutsTheFormerOnesBack() {
        StackResource created = provisioned(OPTIONS, OLD);
        doThrow(new AwsException("RequestLimitExceeded", "later", 503)).doCallRealMethod()
                .when(ec2).createTags(any(), any(), any());

        assertEquals("CREATE_FAILED", updated(created, OLD, TAGGED).getStatus());

        assertEquals(Map.of("team", "a"), tags(created.getPhysicalId()));
    }

    @Test
    void aSetWhoseTagsFailIsNotLeftBehind() {
        int before = sets();
        doThrow(new AwsException("RequestLimitExceeded", "later", 503)).when(ec2).createTags(any(), any(), any());

        AwsRefusals.assertRefused("RequestLimitExceeded", 503, "later", () -> provisioned(OPTIONS, OLD));

        assertEquals(before, sets());
    }

    /** The association takes the new set before the update commits, so the former set can go then. */
    @Test
    void anotherSetReplacesTheFirstOnItsVpcToo() {
        int before = sets();
        StackResource first = provisioned(OPTIONS, OLD);
        StackResource association = provisioned(ASSOCIATION, pair(first.getPhysicalId(), vpc));
        assertEquals(first.getPhysicalId() + "|" + vpc, association.getPhysicalId());
        assertEquals(first.getPhysicalId(), current(vpc));

        StackResource second = updated(first, OLD, OLD.replace("one.example", "two.example"));
        assertNotEquals(first.getPhysicalId(), second.getPhysicalId());
        StackResource moved = updated(association, pair(first.getPhysicalId(), vpc), pair(second.getPhysicalId(), vpc));

        assertEquals(second.getPhysicalId(), current(vpc));
        provisioner.completeUpdate(moved);
        provisioner.completeUpdate(second);
        assertEquals(second.getPhysicalId(), current(vpc));
        assertEquals(before + 1, sets());

        provisioner.delete(moved, REGION);
        assertEquals("default", current(vpc));
        provisioner.delete(second, REGION);
        provisioner.delete(second, REGION);
        assertEquals(before, sets());
    }

    @Test
    void aRollbackAssociatesTheFormerSetAgain() {
        StackResource first = provisioned(OPTIONS, OLD);
        String before = pair(first.getPhysicalId(), vpc);
        StackResource association = provisioned(ASSOCIATION, before);
        StackResource second = updated(first, OLD, OLD.replace("one.example", "two.example"));
        StackResource moved = updated(association, before, pair(second.getPhysicalId(), vpc));

        doThrow(new AwsException("RequestLimitExceeded", "later", 503)).doCallRealMethod()
                .when(ec2).associateDhcpOptions(REGION, first.getPhysicalId(), vpc);
        AwsRefusals.assertRefused("RequestLimitExceeded", 503, "later", () -> provisioner.rollbackUpdate(moved));
        provisioner.rollbackUpdate(moved);
        provisioner.rollbackUpdate(second);

        assertEquals(association.getPhysicalId(), moved.getPhysicalId());
        assertEquals(association.getAttributes(), moved.getAttributes());
        assertEquals(first.getPhysicalId(), second.getPhysicalId());
        assertEquals(first.getPhysicalId(), current(vpc));
    }

    @Test
    void anotherVpcGetsTheSetAndTheFirstLosesItWithTheCommit() {
        String set = provisioned(OPTIONS, OLD).getPhysicalId();
        String other = ec2.createVpc(REGION, "10.1.0.0/16", false).getVpcId();
        StackResource association = provisioned(ASSOCIATION, pair(set, vpc));

        StackResource moved = updated(association, pair(set, vpc), pair(set, other));
        assertEquals(List.of(set, set), List.of(current(vpc), current(other)));
        provisioner.rollbackUpdate(moved);
        assertEquals(List.of(set, "default"), List.of(current(vpc), current(other)));

        moved = updated(association, pair(set, vpc), pair(set, other));
        provisioner.completeUpdate(moved);
        assertEquals(List.of("default", set), List.of(current(vpc), current(other)));
    }

    @Test
    void anAssociationUnderAnotherLogicalIdKeepsItsSet() {
        String set = provisioned(OPTIONS, OLD).getPhysicalId();
        StackResource former = provisioned(ASSOCIATION, pair(set, vpc));
        StackResource renamed = provisioned(ASSOCIATION, pair(set, vpc));
        renamed.setLogicalId("Renamed");
        StackResource another = provisioned(ASSOCIATION, pair("default", vpc));
        another.setLogicalId("Another");

        assertTrue(provisioner.isDeclaredElsewhere(former, REGION, List.of(former, renamed)));
        assertFalse(provisioner.isDeclaredElsewhere(former, REGION, List.of(former, another)));
    }

    /** Somebody gave the VPC another set since, which the stack does not take away. */
    @Test
    void aDeletedAssociationLeavesAnotherSetOnTheVpc() {
        StackResource association = provisioned(ASSOCIATION, pair(provisioned(OPTIONS, OLD).getPhysicalId(), vpc));
        String other = provisioned(OPTIONS, OLD).getPhysicalId();
        ec2.associateDhcpOptions(REGION, other, vpc);

        provisioner.delete(association, REGION);

        assertEquals(other, current(vpc));
    }

    @Test
    void aRollbackLeavesASetThatSomebodyGaveTheVpcWhileTheUpdateRan() {
        String before = pair(provisioned(OPTIONS, OLD).getPhysicalId(), vpc);
        StackResource moved = updated(provisioned(ASSOCIATION, before), before,
                pair(provisioned(OPTIONS, OLD).getPhysicalId(), vpc));
        String other = provisioned(OPTIONS, OLD).getPhysicalId();
        ec2.associateDhcpOptions(REGION, other, vpc);

        provisioner.rollbackUpdate(moved);

        assertEquals(other, current(vpc));
    }

    @Test
    void anAssociationWithDefaultLeavesTheVpcWithoutASet() {
        assertEquals("default|" + vpc, provisioned(ASSOCIATION, pair("default", vpc)).getPhysicalId());

        assertEquals("default", current(vpc));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            AWS::EC2::VPCDHCPOptionsAssociation | {"VpcId":"vpc-1"} | InvalidRequest | \
            Model validation failed (#: required key [DhcpOptionsId] not found)
            AWS::EC2::VPCDHCPOptionsAssociation | {"DhcpOptionsId":"default"} | InvalidRequest | \
            Model validation failed (#: required key [VpcId] not found)
            AWS::EC2::DHCPOptions | {"DhcpOptionsId":"dopt-1","DomainName":"one.example"} | InvalidRequest | \
            DhcpOptionsId is a ReadOnly property which cannot be specified in the template
            AWS::EC2::DHCPOptions | {} | MissingParameter | DhcpConfiguration is required
            AWS::EC2::DHCPOptions | {"NtpServers":["here"]} | InvalidParameterValue | \
            Invalid value for DHCP option ntp-servers
            """)
    void aTemplateEc2DoesNotTakeMakesNothing(String type, String properties, String code, String message) {
        int before = sets();

        AwsRefusals.assertRefused(code, message, () -> provisioned(type, properties));

        assertEquals(before, sets());
    }

    /** A stack from before the types had a provisioner names no set and no association. */
    @Test
    void stubsGetASetAndAnAssociationThatARollbackTakesAway() {
        int before = sets();

        StackResource set = updated(stub(OPTIONS, "Options"), OLD, OLD);
        StackResource association = updated(stub(ASSOCIATION, "Pair"), pair("default", vpc),
                pair(set.getPhysicalId(), vpc));
        assertEquals(set.getPhysicalId(), current(vpc));

        provisioner.rollbackUpdate(association);
        provisioner.rollbackUpdate(set);

        assertEquals(List.of("Pair-0123abcd", "Options-0123abcd"),
                List.of(association.getPhysicalId(), set.getPhysicalId()));
        assertEquals("default", current(vpc));
        assertEquals(before, sets());
        provisioner.delete(association, REGION);
        provisioner.delete(set, REGION);
        assertEquals("default", current(vpc));
    }

    private DhcpOptions options(String id) {
        return ec2.describeDhcpOptions(REGION, List.of(id), List.of(), 0, null).items().getFirst();
    }

    private int sets() {
        return ec2.describeDhcpOptions(REGION, List.of(), List.of(), 0, null).items().size();
    }

    private Map<String, String> tags(String id) {
        return new TreeMap<>(Ec2Tags.current(ec2, REGION, id));
    }

    private String current(String vpcId) {
        return ec2.describeVpcs(REGION, List.of(vpcId), Map.of()).getFirst().getDhcpOptionsId();
    }

    private static String pair(String optionsId, String vpcId) {
        return "{\"DhcpOptionsId\":\"%s\",\"VpcId\":\"%s\"}".formatted(optionsId, vpcId);
    }

    private static StackResource stub(String type, String logicalId) {
        StackResource stub = new StackResource();
        stub.setLogicalId(logicalId);
        stub.setResourceType(type);
        stub.setPhysicalId(logicalId + "-0123abcd");
        stub.getAttributes().put("Arn", "arn:aws:stub:::" + logicalId);
        return stub;
    }

    private StackResource provisioned(String type, String properties) {
        StackResource r = new StackResource();
        r.setLogicalId("Dhcp");
        r.setResourceType(type);
        provisioner.provision(r, ProvisionContexts.json(properties), ProvisionContexts.standalone(null, null));
        return r;
    }

    private StackResource updated(StackResource current, String before, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, ProvisionContexts.json(properties),
                ProvisionContexts.standalone(current.getPhysicalId(), ProvisionContexts.json(before)));
    }
}
