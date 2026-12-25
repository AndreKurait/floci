package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::EC2::VPCCidrBlock} in isolation: one mocked EC2 service. */
class Ec2VpcCidrBlockCfnProvisionerTest {
    private static final String TYPE = "AWS::EC2::VPCCidrBlock";
    private static final String REGION = "us-east-1";
    private static final String VPC_ID = "vpc-0123456789abcdef0";
    private static final String IPV4_ASSOCIATION = "vpc-cidr-assoc-0123456789abcdef0";
    private static final String OTHER_ASSOCIATION = "vpc-cidr-assoc-0fedcba987654321f";
    private static final String IPV6_ASSOCIATION = "vpc-cidr-assoc-0aaaaaaaaaaaaaaaa";

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2VpcCidrBlockCfnProvisioner provisioner = new Ec2VpcCidrBlockCfnProvisioner(ec2,
            mock(Ec2IpamService.class));
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Cidr");
        resource.setResourceType(TYPE);
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    private ObjectNode ipv4(String cidr) {
        return mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", cidr);
    }

    private ObjectNode amazonIpv6() {
        return mapper.createObjectNode().put("VpcId", VPC_ID).put("AmazonProvidedIpv6CidrBlock", true);
    }

    private ProvisionContext create() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "stack");
    }

    private ProvisionContext update(String priorId, JsonNode priorProperties) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "stack", priorId,
                event -> { }, priorProperties);
    }

    private static Vpc vpcHolding(String... ipv4Associations) {
        Vpc vpc = new Vpc();
        vpc.setVpcId(VPC_ID);
        for (String association : ipv4Associations) {
            vpc.getCidrBlockAssociationSet().add(new VpcCidrBlockAssociation(association, "10.1.0.0/16"));
        }
        return vpc;
    }

    private void vpcIs(Vpc vpc) {
        when(ec2.describeVpcs(REGION, List.of(VPC_ID), Map.of())).thenReturn(List.of(vpc));
    }

    @Test
    void aSecondaryIpv4BlockIsAssociatedAndItsAssociationIdIsTheRef() {
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "10.1.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation(IPV4_ASSOCIATION, "10.1.0.0/16"));
        StackResource r = resource();

        provisioner.provision(r, ipv4("10.1.0.0/16"), create());

        assertEquals(IPV4_ASSOCIATION, r.getPhysicalId());
        assertEquals(IPV4_ASSOCIATION, r.getAttributes().get("Id"), "GetAtt Id is the association id");
        assertFalse(r.getAttributes().containsKey("IpSource"), "an IPv4 block has no IPv6 source");
        assertFalse(r.getAttributes().containsKey("Ipv6AddressAttribute"));
        verify(ec2, never()).associateAmazonProvidedIpv6CidrBlock(any(), any());
    }

    @Test
    void anAmazonProvidedIpv6BlockIsAssociatedAndPublishesItsSource() {
        when(ec2.associateAmazonProvidedIpv6CidrBlock(REGION, VPC_ID)).thenReturn(
                new VpcIpv6CidrBlockAssociation(IPV6_ASSOCIATION, "2600:1f18:abcd:ef00::/56", null));
        StackResource r = resource();

        provisioner.provision(r, amazonIpv6(), create());

        assertEquals(IPV6_ASSOCIATION, r.getPhysicalId());
        assertEquals(IPV6_ASSOCIATION, r.getAttributes().get("Id"));
        assertEquals("amazon", r.getAttributes().get("IpSource"));
        assertEquals("public", r.getAttributes().get("Ipv6AddressAttribute"));
        verify(ec2, never()).associateVpcCidrBlock(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Ipv4NetmaskLength", "Ipv6IpamPoolId", "Ipv6NetmaskLength", "Ipv6CidrBlock",
            "Ipv6CidrBlockNetworkBorderGroup", "Ipv6Pool"})
    void aPropertyThatDoesNotGoWithTheBlockIsRefusedBeforeAnythingIsAssociated(String property) {
        ObjectNode props = ipv4("10.1.0.0/16").put(property, "24");

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, create()));

        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(property), refused.getMessage());
        verifyNoInteractions(ec2);
    }

    @Test
    void exactlyOneOfTheTwoBlockKindsAndAVpcAreRequired() {
        ObjectNode neither = mapper.createObjectNode().put("VpcId", VPC_ID);
        ObjectNode both = ipv4("10.1.0.0/16").put("AmazonProvidedIpv6CidrBlock", true);
        ObjectNode noVpc = mapper.createObjectNode().put("CidrBlock", "10.1.0.0/16");

        for (ObjectNode props : List.of(neither, both, noVpc)) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource(), props, create()));
            assertEquals("ValidationError", refused.getErrorCode());
        }
        verifyNoInteractions(ec2);
    }

    @Test
    void anUnchangedUpdateKeepsTheAssociationTheVpcStillHolds() {
        vpcIs(vpcHolding(IPV4_ASSOCIATION));
        StackResource r = resource();
        r.setPhysicalId(IPV4_ASSOCIATION);
        ObjectNode props = ipv4("10.1.0.0/16");

        provisioner.provision(r, props, update(IPV4_ASSOCIATION, props.deepCopy()));

        assertEquals(IPV4_ASSOCIATION, r.getPhysicalId());
        verify(ec2, never()).associateVpcCidrBlock(any(), any(), any());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aChangedBlockIsAReplacementAndThePriorAssociationIsOwedToCleanup() {
        vpcIs(vpcHolding(IPV4_ASSOCIATION));
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "10.2.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation(OTHER_ASSOCIATION, "10.2.0.0/16"));
        StackResource r = resource();
        r.setPhysicalId(IPV4_ASSOCIATION);

        provisioner.provision(r, ipv4("10.2.0.0/16"), update(IPV4_ASSOCIATION, ipv4("10.1.0.0/16")));

        assertEquals(OTHER_ASSOCIATION, r.getPhysicalId());
        assertEquals(OTHER_ASSOCIATION, r.getAttributes().get("Id"), "a replacement publishes its own association id");
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(IPV4_ASSOCIATION, provisioner.updateCleanupPhysicalId(r));
        verify(ec2, never()).disassociateVpcCidrBlock(any(), any());

        provisioner.completeUpdate(r);

        verify(ec2).disassociateVpcCidrBlock(REGION, IPV4_ASSOCIATION);
    }

    @Test
    void aRolledBackReplacementRemovesTheNewAssociationAndKeepsThePriorOne() {
        vpcIs(vpcHolding(IPV4_ASSOCIATION));
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "10.2.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation(OTHER_ASSOCIATION, "10.2.0.0/16"));
        StackResource r = resource();
        r.setPhysicalId(IPV4_ASSOCIATION);
        provisioner.provision(r, ipv4("10.2.0.0/16"), update(IPV4_ASSOCIATION, ipv4("10.1.0.0/16")));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2).disassociateVpcCidrBlock(REGION, OTHER_ASSOCIATION);
        verify(ec2, never()).disassociateVpcCidrBlock(REGION, IPV4_ASSOCIATION);
        assertEquals(IPV4_ASSOCIATION, r.getPhysicalId());
    }

    @Test
    void anAssociationRemovedOutOfBandIsMadeAgain() {
        vpcIs(vpcHolding());
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "10.1.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation(OTHER_ASSOCIATION, "10.1.0.0/16"));
        StackResource r = resource();
        r.setPhysicalId(IPV4_ASSOCIATION);
        ObjectNode props = ipv4("10.1.0.0/16");

        provisioner.provision(r, props, update(IPV4_ASSOCIATION, props.deepCopy()));

        assertEquals(OTHER_ASSOCIATION, r.getPhysicalId());
        verify(ec2).associateVpcCidrBlock(REGION, VPC_ID, "10.1.0.0/16");
    }

    @Test
    void theAssociationRefreshesTheBlocksTheVpcResourcePublishes() {
        Vpc vpc = vpcHolding();
        vpc.getCidrBlockAssociationSet().add(new VpcCidrBlockAssociation("vpc-cidr-assoc-primary", "10.0.0.0/16"));
        vpc.getIpv6CidrBlockAssociationSet().add(
                new VpcIpv6CidrBlockAssociation(IPV6_ASSOCIATION, "2600:1f18:abcd:ef00::/56", null));
        vpcIs(vpc);
        when(ec2.associateAmazonProvidedIpv6CidrBlock(REGION, VPC_ID)).thenReturn(vpc.getIpv6CidrBlockAssociationSet().getFirst());
        Map<String, String> published = new HashMap<>();
        published.put("VpcId", VPC_ID);
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(call -> {
            JsonNode node = call.getArgument(0);
            return node != null && node.has("Ref") ? VPC_ID : node == null ? null : JsonNodes.asText(node);
        });
        when(engine.attributesOf("Vpc")).thenReturn(published);
        ObjectNode props = amazonIpv6();
        props.putObject("VpcId").put("Ref", "Vpc");

        provisioner.provision(resource(), props, new ProvisionContext(engine, REGION, "000000000000", "stack"));

        assertEquals("vpc-cidr-assoc-primary", published.get("CidrBlockAssociations"));
        assertEquals("2600:1f18:abcd:ef00::/56", published.get("Ipv6CidrBlocks"));
        assertEquals(VPC_ID, published.get("VpcId"), "the VPC's other attributes are left as they were");
    }

    @Test
    void aVpcOutsideTheStackPublishesNothing() {
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "10.1.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation(IPV4_ASSOCIATION, "10.1.0.0/16"));
        CloudFormationTemplateEngine engine = ProvisionContexts.passthroughEngine();

        provisioner.provision(resource(), ipv4("10.1.0.0/16"),
                new ProvisionContext(engine, REGION, "000000000000", "stack"));

        verify(engine, never()).attributesOf(any());
    }

    @Test
    void deletingDisassociatesAndIgnoresAnAssociationThatIsGone() {
        provisioner.delete(TYPE, IPV4_ASSOCIATION, REGION);
        verify(ec2).disassociateVpcCidrBlock(REGION, IPV4_ASSOCIATION);

        doThrow(new AwsException("InvalidVpcCidrBlockAssociationID.NotFound", "gone", 400))
                .when(ec2).disassociateVpcCidrBlock(REGION, OTHER_ASSOCIATION);
        provisioner.delete(TYPE, OTHER_ASSOCIATION, REGION);
    }
}
