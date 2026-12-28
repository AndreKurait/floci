package io.floci.aws.services.ec2.model;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class NatGatewayCopyTest {

    @Test
    void copiedGatewayRetainsItsCreationFingerprints() {
        NatGateway source = new NatGateway();
        source.setClientToken(" Case-sensitive token ");
        source.setCreationAccountId("111122223333");
        source.setCreationAvailabilityZone("us-east-1a");
        source.setCreationParameters(Map.of("SubnetId", List.of("subnet-1"), "Tags", List.of("name", "original")));

        NatGateway copied = new NatGateway(source);

        assertEquals(" Case-sensitive token ", copied.getClientToken());
        assertEquals("111122223333", copied.getCreationAccountId());
        assertEquals("us-east-1a", copied.getCreationAvailabilityZone());
        assertEquals(Map.of("SubnetId", List.of("subnet-1"), "Tags", List.of("name", "original")),
                copied.getCreationParameters());
    }

    @Test
    void changingTheSourceOrCopyCannotChangeTheOthersCreationParameters() {
        NatGateway source = new NatGateway();
        source.setCreationParameters(Map.of("SubnetId", List.of("subnet-1")));
        NatGateway copied = new NatGateway(source);

        source.getCreationParameters().get("SubnetId").set(0, "source-change");
        assertEquals(List.of("subnet-1"), copied.getCreationParameters().get("SubnetId"));

        copied.getCreationParameters().put("copy-only", new ArrayList<>(List.of("value")));
        assertFalse(source.getCreationParameters().containsKey("copy-only"));
        assertEquals(List.of("source-change"), source.getCreationParameters().get("SubnetId"));
    }

    @Test
    void creationParameterSettersDetachTheCallersMutableCollections() {
        List<String> subnets = new ArrayList<>(Arrays.asList("subnet-1", null));
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        parameters.put("SubnetId", subnets);
        NatGateway gateway = new NatGateway();
        gateway.setCreationParameters(parameters);

        subnets.set(0, "external-change");
        parameters.put("Tags", List.of("external-change"));

        assertEquals(Arrays.asList("subnet-1", null), gateway.getCreationParameters().get("SubnetId"));
        assertFalse(gateway.getCreationParameters().containsKey("Tags"));
    }
}
