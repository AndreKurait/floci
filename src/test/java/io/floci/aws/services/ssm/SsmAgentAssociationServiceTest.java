package io.floci.aws.services.ssm;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.aws.services.ssm.model.SsmDocument;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SsmAgentAssociationServiceTest {

    private static final String REGION = "us-east-1";
    private static final String NODE = "i-0123456789abcdef0";

    /** A target without a key names no node for the agent, as for State Manager, and hides no other association. */
    @ParameterizedTest
    @NullAndEmptySource
    void anAssociationWhoseTargetHasNoKeyStopsNoAgent(String noKey) {
        SsmDocument document = mock(SsmDocument.class);
        when(document.hasRetainedContent(anyString())).thenReturn(true);
        when(document.getContentForVersion(anyString())).thenReturn("{}");
        SsmService associations = mock(SsmService.class);
        when(associations.readableDocument(eq("inventory"), any(), eq(REGION))).thenReturn(document);
        List<SsmAssociation> stored = List.of(association("without-key", noKey), association("by-id", "InstanceIds"));
        when(associations.listAssociations(REGION)).thenReturn(stored);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("123456789012");
        SsmAgentAssociationService agents = new SsmAgentAssociationService(associations,
                mock(SsmCommandService.class), mock(Ec2Service.class), regionResolver);

        JsonNode listed = agents.list(JsonNodeFactory.instance.objectNode().put("InstanceId", NODE), REGION)
                .path("Associations");

        assertEquals(1, listed.size());
        assertEquals("by-id", listed.path(0).path("AssociationId").asString());
    }

    private static SsmAssociation association(String id, String targetKey) {
        SsmAssociation association = new SsmAssociation();
        association.setAssociationId(id);
        association.setAssociationVersion("1");
        association.setName("inventory");
        association.setTargets(List.of(new SsmAssociation.Target(targetKey, List.of(NODE))));
        return association;
    }
}
