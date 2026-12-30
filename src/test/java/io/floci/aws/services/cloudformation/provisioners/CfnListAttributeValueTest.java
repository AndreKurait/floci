package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A provisioner's list attribute, stored comma-joined, reaches a template as an array of strings. */
class CfnListAttributeValueTest {

    private static final String TYPE = "AWS::Example::Thing";

    private static final CfnResourceProvisioner PROVISIONER = new CfnResourceProvisioner() {
        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public Map<String, Set<String>> commaListAttributes() {
            return Map.of(TYPE, Set.of("Members"));
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        }
    };

    @Test
    void aStoredListIsAnArrayOfItsMembers() {
        JsonNode value = PROVISIONER.attributeValue(TYPE, "Members", "a,b,c");

        assertTrue(value.isArray());
        assertEquals(3, value.size());
        assertEquals("b", value.get(1).asString());
    }

    @Test
    void anEmptyStoredListIsAnEmptyArray() {
        assertTrue(PROVISIONER.attributeValue(TYPE, "Members", "").isArray());
        assertEquals(0, PROVISIONER.attributeValue(TYPE, "Members", "").size());
        assertEquals(0, PROVISIONER.attributeValue(TYPE, "Members", null).size());
    }

    @Test
    void anAttributeNotListedStaysAString() {
        JsonNode value = PROVISIONER.attributeValue(TYPE, "Other", "a,b");

        assertTrue(value.isString());
        assertEquals("a,b", value.asString());
    }
}
