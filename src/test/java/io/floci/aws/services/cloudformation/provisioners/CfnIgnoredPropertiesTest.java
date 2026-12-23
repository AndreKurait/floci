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

    private static final String TRAIL = "AWS::CloudTrail::Trail";
    private static final String EIP = "AWS::EC2::EIP";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void theListHoldsThePropertiesFlociIgnoresAndLeavesOutTheOnesItRejects() {
        assertTrue(CfnIgnoredProperties.of("AWS::S3::Bucket").contains("DefaultStorageClass"));
        assertEquals(Set.of("AggregationConfigurations", "InsightSelectors", "RecursiveLogging"), CfnIgnoredProperties.of(TRAIL));
        assertTrue(CfnIgnoredProperties.of("AWS::Events::EventBus").isEmpty());
        assertTrue(CfnIgnoredProperties.of("AWS::Fake::Thing").isEmpty());
    }

    @Test
    void aPropertyCountsAsSetWhenItIsPresentAndNotNull() {
        ObjectNode properties = mapper.createObjectNode().put("TrailName", "trail");
        properties.putObject("InsightSelectors");
        properties.putObject("AggregationConfigurations");
        properties.putNull("RecursiveLogging");

        assertEquals(List.of("AggregationConfigurations", "InsightSelectors"),
                CfnIgnoredProperties.setIn(TRAIL, properties));
        assertEquals(List.of(), CfnIgnoredProperties.setIn(TRAIL, null));
        assertEquals(List.of(), CfnIgnoredProperties.setIn("AWS::Fake::Thing", properties));
    }

    @Test
    void aResourceThatSetsThemIsProvisionedAndItsStatusReasonNamesThem() {
        Recording trail = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("TrailName", "trail");
        properties.putObject("InsightSelectors");
        properties.putObject("AggregationConfigurations");

        StackResource resource = dispatcher(trail, config(true)).provision("Trail", TRAIL, properties, null,
                "us-east-1", "000000000000", "my-stack");

        assertTrue(trail.provisioned);
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("Floci does not apply these properties of AWS::CloudTrail::Trail: "
                + "AggregationConfigurations, InsightSelectors. They were accepted and have no effect.", resource.getStatusReason());
    }

    @Test
    void aReasonTheProvisionerGaveComesFirst() {
        ObjectNode properties = mapper.createObjectNode();
        properties.putObject("AggregationConfigurations");

        StackResource resource = dispatcher(new Recording("Created at once."), config(true)).provision("Trail", TRAIL,
                properties, null, "us-east-1", "000000000000", "my-stack");

        assertEquals("Created at once. Floci does not apply this property of AWS::CloudTrail::Trail: "
                + "AggregationConfigurations. It was accepted and has no effect.", resource.getStatusReason());
    }

    @Test
    void withTheSettingOffTheResourceFailsBeforeItIsProvisioned() {
        Recording trail = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("TrailName", "trail");
        properties.putObject("AggregationConfigurations");

        StackResource resource = dispatcher(trail, config(false)).provision("Trail", TRAIL, properties, null,
                "us-east-1", "000000000000", "my-stack");

        assertFalse(trail.provisioned);
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("Floci does not apply this property of AWS::CloudTrail::Trail: AggregationConfigurations.",
                resource.getStatusReason());
        assertNull(resource.getPhysicalId());
    }

    @Test
    void withTheSettingOffAResourceThatSetsNoneIsProvisionedAsBefore() {
        Recording trail = new Recording(null);

        StackResource resource = dispatcher(trail, config(false)).provision("Trail", TRAIL,
                mapper.createObjectNode().put("TrailName", "trail"), null, "us-east-1", "000000000000",
                "my-stack");

        assertTrue(trail.provisioned);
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

        properties.put("PublicIpv4Pool", "pool");
        resource = dispatcher(new Recording(null, EIP), config(true)).provision("Address", EIP, properties, engine,
                "us-east-1", "000000000000", "my-stack");

        assertEquals("Floci does not apply this property of AWS::EC2::EIP: PublicIpv4Pool. It was accepted and has "
                + "no effect.", resource.getStatusReason());
    }

    @Test
    void cloudControlCreatesTheResourceWithoutNamingOrRefusingThem() {
        Recording trail = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("TrailName", "trail");
        properties.putObject("AggregationConfigurations");

        StackResource resource = dispatcher(trail, config(false)).provisionStandalone(TRAIL, properties, "us-east-1",
                "000000000000");

        assertTrue(trail.provisioned);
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
            this(reason, TRAIL);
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
