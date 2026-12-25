package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The properties Floci accepts and does not apply: which ones the list holds, and how a stack's resource that
 * sets one is reported, or refused with {@code floci.services.cloudformation.allow-ignored-properties} off.
 */
class CfnIgnoredPropertiesTest {

    private static final String POOL = "AWS::Cognito::IdentityPool";
    private static final String EIP = "AWS::EC2::EIP";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CloudFormationTemplateEngine templates = mock(CloudFormationTemplateEngine.class);

    @Test
    void theListHoldsThePropertiesFlociIgnoresAndLeavesOutTheOnesItRejects() {
        assertTrue(CfnIgnoredProperties.of(EIP).contains("Domain"));
        assertEquals(Set.of("CognitoEvents", "CognitoStreams", "PushSync"), CfnIgnoredProperties.of(POOL));
        assertTrue(CfnIgnoredProperties.of("AWS::Events::EventBus").isEmpty());
        assertTrue(CfnIgnoredProperties.of("AWS::Fake::Thing").isEmpty());
    }

    @Test
    void aPropertyCountsAsSetWhenItIsPresentAndNotNull() {
        ObjectNode properties = mapper.createObjectNode().put("IdentityPoolName", "pool");
        properties.putObject("CognitoStreams");
        properties.putObject("CognitoEvents");
        properties.putNull("PushSync");

        assertEquals(List.of("CognitoEvents", "CognitoStreams"),
                CfnIgnoredProperties.setIn(POOL, properties));
        assertEquals(List.of(), CfnIgnoredProperties.setIn(POOL, null));
        assertEquals(List.of(), CfnIgnoredProperties.setIn("AWS::Fake::Thing", properties));
    }

    @Test
    void aResourceThatSetsThemIsProvisionedAndItsStatusReasonNamesThem() {
        Recording pool = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("IdentityPoolName", "pool");
        properties.putObject("CognitoStreams");
        properties.putObject("CognitoEvents");

        StackResource resource = dispatcher(pool, config(true)).provision("Pool", POOL, properties, templates,
                "us-east-1", "000000000000", "my-stack");

        assertTrue(pool.provisioned);
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("Floci does not apply these properties of AWS::Cognito::IdentityPool: "
                + "CognitoEvents, CognitoStreams. They were accepted and have no effect.",
                resource.getStatusReason());
    }

    @Test
    void aReasonTheProvisionerGaveComesFirst() {
        ObjectNode properties = mapper.createObjectNode();
        properties.putObject("CognitoEvents");

        StackResource resource = dispatcher(new Recording("Created at once."), config(true)).provision("Pool",
                POOL, properties, templates, "us-east-1", "000000000000", "my-stack");

        assertEquals("Created at once. Floci does not apply this property of AWS::Cognito::IdentityPool: "
                + "CognitoEvents. It was accepted and has no effect.", resource.getStatusReason());
    }

    @Test
    void withTheSettingOffTheResourceFailsBeforeItIsProvisioned() {
        Recording pool = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("IdentityPoolName", "pool");
        properties.putObject("CognitoEvents");

        StackResource resource = dispatcher(pool, config(false)).provision("Pool", POOL, properties, templates,
                "us-east-1", "000000000000", "my-stack");

        assertFalse(pool.provisioned);
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("Floci does not apply this property of AWS::Cognito::IdentityPool: CognitoEvents.",
                resource.getStatusReason());
        assertNull(resource.getPhysicalId());
    }

    @Test
    void withTheSettingOffAResourceThatSetsNoneIsProvisionedAsBefore() {
        Recording pool = new Recording(null);

        StackResource resource = dispatcher(pool, config(false)).provision("Pool", POOL,
                mapper.createObjectNode().put("IdentityPoolName", "pool"), templates, "us-east-1", "000000000000",
                "my-stack");

        assertTrue(pool.provisioned);
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertNull(resource.getStatusReason());
    }

    @Test
    void aValueThatChangesNothingIsNeitherNamedNorRefused() {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone("000000000000", "us-east-1",
                "my-stack", mapper, value -> value);
        ObjectNode properties = mapper.createObjectNode().put("Domain", "vpc");

        StackResource resource = dispatcher(new Recording(null, EIP), config(false)).provision("Address", EIP,
                properties, engine, "us-east-1", "000000000000", "my-stack");

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertNull(resource.getStatusReason());

        properties.put("TransferAddress", "203.0.113.7");
        resource = dispatcher(new Recording(null, EIP), config(true)).provision("Address", EIP, properties, engine,
                "us-east-1", "000000000000", "my-stack");

        assertEquals("Floci does not apply this property of AWS::EC2::EIP: TransferAddress. It was accepted and "
                + "has no effect.", resource.getStatusReason());
    }

    @Test
    void cloudControlCreatesTheResourceWithoutNamingOrRefusingThem() {
        Recording pool = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("IdentityPoolName", "pool");
        properties.putObject("CognitoEvents");

        StackResource resource = dispatcher(pool, config(false)).provisionStandalone(POOL, properties,
                "us-east-1", "000000000000");

        assertTrue(pool.provisioned);
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertNull(resource.getStatusReason());
    }

    private CfnResourceDispatcher dispatcher(CfnResourceProvisioner provisioner, EmulatorConfig config) {
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), config, CfnResourceAccesses.unchecked());
    }

    private static EmulatorConfig config(boolean allowIgnoredProperties) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudformation().allowIgnoredProperties()).thenReturn(allowIgnoredProperties);
        return config;
    }

    /** A provisioner that records whether it ran, and gives the reason it is handed, if any. */
    private static final class Recording implements CfnResourceProvisioner {
        private final String reason;
        private final String type;
        private boolean provisioned;

        private Recording(String reason) {
            this(reason, POOL);
        }

        private Recording(String reason, String type) {
            this.reason = reason;
            this.type = type;
        }

        @Override
        public Set<String> resourceTypes() {
            return Set.of(type);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            provisioned = true;
            resource.setPhysicalId("trail");
            resource.setStatusReason(reason);
        }
    }
}
