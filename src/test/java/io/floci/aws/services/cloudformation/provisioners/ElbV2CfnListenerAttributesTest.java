package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElbV2CfnListenerAttributesTest {

    private static final String REGION = "us-east-1";
    private static final String LISTENER_ARN =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/net/nlb/abc/def";
    private static final String IDLE = "tcp.idle_timeout.seconds";

    private final ElbV2Service elb = mock(ElbV2Service.class);
    private final ElbV2CfnListenerAttributes attributes = new ElbV2CfnListenerAttributes(elb);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveStringList(any())).thenCallRealMethod();
        if (priorProperties == null) {
            return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
        }
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId,
                event -> { }, priorProperties);
    }

    private JsonNode props(String json) {
        return mapper.readTree(json);
    }

    private static StackResource listener() {
        StackResource r = new StackResource();
        r.setLogicalId("Listener");
        r.setPhysicalId(LISTENER_ARN);
        return r;
    }

    @Test
    void declaredListenerAttributesAreReadAsKeyValuePairs() {
        Map<String, String> declared = ElbV2CfnListenerAttributes.declared(
                props("{\"ListenerAttributes\":[{\"Key\":\"" + IDLE + "\",\"Value\":\"120\"}]}"),
                ctx(null, null).engine());

        assertEquals(Map.of(IDLE, "120"), declared);
    }

    @Test
    void aCreatedListenerGetsItsDeclaredAttributes() {
        StackResource r = listener();

        attributes.apply(r, Map.of(IDLE, "120"), Set.of(), ctx(null, null), true);

        verify(elb).modifyListenerAttributes(REGION, LISTENER_ARN, Map.of(IDLE, "120"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.LISTENER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateRemovesADroppedKeyAndRestoreGivesBackItsPreviousValues() {
        when(elb.describeListenerAttributes(REGION, LISTENER_ARN))
                .thenReturn(Map.of(IDLE, "120", "routing.http.drop_invalid_header_fields.enabled", "true"));
        StackResource r = listener();
        ProvisionContext update = ctx(LISTENER_ARN, props("{\"ListenerAttributes\":[{\"Key\":\"" + IDLE
                + "\",\"Value\":\"120\"},{\"Key\":\"routing.http.drop_invalid_header_fields.enabled\","
                + "\"Value\":\"true\"}]}"));
        Set<String> dropped = Set.of("routing.http.drop_invalid_header_fields.enabled");

        attributes.apply(r, Map.of(IDLE, "200"), dropped, update, false);

        verify(elb).modifyListenerAttributes(REGION, LISTENER_ARN, Map.of(IDLE, "200"));
        verify(elb).restoreListenerAttributes(eq(REGION), eq(LISTENER_ARN), argThat(removed ->
                removed.size() == 1 && removed.containsKey("routing.http.drop_invalid_header_fields.enabled")
                        && removed.get("routing.http.drop_invalid_header_fields.enabled") == null));
        assertTrue(r.getAttributes().containsKey(CfnRollback.LISTENER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));

        attributes.restore(r);

        verify(elb).restoreListenerAttributes(eq(REGION), eq(LISTENER_ARN), argThat(previous ->
                "120".equals(previous.get(IDLE))
                        && "true".equals(previous.get("routing.http.drop_invalid_header_fields.enabled"))));
        assertFalse(r.getAttributes().containsKey(CfnRollback.LISTENER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
    }

    // Catches: a stack that can't change its listener as its template also has an attribute refused since.
    @Test
    void anUpdateSendsNoValueTheListenerHas() {
        when(elb.describeListenerAttributes(REGION, LISTENER_ARN)).thenReturn(Map.of(IDLE, "120", "earlier.key", "x"));
        ProvisionContext update = ctx(LISTENER_ARN, props("{}"));

        attributes.apply(listener(), Map.of(IDLE, "120", "earlier.key", "x"), Set.of(), update, false);
        verify(elb, never()).modifyListenerAttributes(any(), any(), any());

        attributes.apply(listener(), Map.of(IDLE, "200", "earlier.key", "x"), Set.of(), update, false);
        verify(elb).modifyListenerAttributes(REGION, LISTENER_ARN, Map.of(IDLE, "200"));
    }

    @Test
    void droppedKeysAreTheOnesThePreviousTemplateDeclaredAndThisOneDoesNot() {
        ProvisionContext update = ctx(LISTENER_ARN, props("{\"ListenerAttributes\":[{\"Key\":\"" + IDLE
                + "\",\"Value\":\"120\"},{\"Key\":\"other.key\",\"Value\":\"x\"}]}"));

        Set<String> dropped = ElbV2CfnListenerAttributes.dropped(
                props("{\"ListenerAttributes\":[{\"Key\":\"" + IDLE + "\",\"Value\":\"200\"}]}"), update);

        assertEquals(Set.of("other.key"), dropped);
    }
}
